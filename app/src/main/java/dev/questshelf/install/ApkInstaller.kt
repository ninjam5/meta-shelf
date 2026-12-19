package dev.questshelf.install

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.IntentCompat
import dev.questshelf.PackageActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

sealed interface InstallResult {
    data object Success : InstallResult
    data object Cancelled : InstallResult
    /**
     * [message] is ready to show. [isConflict] is true when the system refused the install
     * because it does not match what it already holds for the package (Android reports a
     * different signing key this way). [isInvalid] is true for `STATUS_FAILURE_INVALID`, which is
     * also how Android reports an older version (a downgrade). [detail] is the system's own
     * explanation, if it gave one.
     */
    data class Failure(
        val message: String,
        val isConflict: Boolean = false,
        val detail: String? = null,
        val isInvalid: Boolean = false,
    ) : InstallResult
}

/** What an install reports while it runs, so the task can say what is happening. */
interface InstallProgress {
    /** [doneBytes] of [totalBytes] of the APKs are copied into Android's installer. Equal once all are handed over. */
    fun copied(doneBytes: Long, totalBytes: Long) {}

    /** Android showed its install prompt: the user has to answer it now. */
    fun promptShown() {}

    /**
     * Asked once, just before the APK is committed to Android. False means a stop came first: the
     * session is dropped uncommitted and the install ends as [InstallResult.Cancelled]. Once this
     * returned true the install is Android's: QuestShelf can no longer call it back on its own.
     */
    fun mayCommit(): Boolean = true

    /**
     * The APK is committed. From now on only Android's answer ends the install; [abandon] asks
     * Android to drop the session, which it may ignore (the prompt can then still be confirmed),
     * so the answer must still be awaited.
     */
    fun committed(abandon: () -> Unit) {}

    companion object {
        val None = object : InstallProgress {}
    }
}

/** What the task manager needs to install an app. [ApkInstaller] in the app; a fake in tests. */
interface AppInstaller {
    /** True once the user has allowed this app under "Install unknown apps". */
    fun canInstall(): Boolean

    /**
     * Installs [apks] (a base APK plus optional splits) as [packageName] and waits for the outcome.
     * Cancelling it stops it only until the APK is committed ([InstallProgress.mayCommit]); after
     * that the caller must not cancel it but ask Android to drop it ([InstallProgress.committed])
     * and wait for the answer.
     */
    suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress = InstallProgress.None): InstallResult

    /**
     * True if Android still holds an install of [packageName] that QuestShelf committed and that has
     * no answer yet (for example a system prompt still open after QuestShelf was closed and started
     * again): it may still go in. False if there is none; null if it cannot be told.
     */
    fun hasOpenInstall(packageName: String): Boolean?
}

/**
 * The text for a failed install, from the system's [status] and its own [detail]. Never advises
 * uninstalling: for an update that would delete the saves. A downgrade arrives as
 * `STATUS_FAILURE_INVALID` with a detail naming `INSTALL_FAILED_VERSION_DOWNGRADE`, and is said as one.
 */
fun installStatusMessage(status: Int, detail: String?): String {
    val downgrade = detail.orEmpty().contains("VERSION_DOWNGRADE", ignoreCase = true)
    // Not "nothing was changed": game data for an update may already be in place next to the old.
    val reason = when {
        downgrade -> "Android does not install an older version over a newer one, so the installed app was not changed"
        status == PackageInstaller.STATUS_FAILURE_BLOCKED -> "The system blocked this install"
        status == PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "Android refused it because it does not fit what is already on the headset for this app (a different " +
                "publisher's signature, or an older version). The installed app was not changed"
        status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This APK is not compatible with the headset"
        status == PackageInstaller.STATUS_FAILURE_INVALID -> "The APK is damaged or does not match the catalog entry"
        status == PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage to install"
        else -> "The install failed"
    }
    return if (detail.isNullOrBlank()) reason else "$reason ($detail)"
}

/**
 * Installs and removes apps through Android's PackageInstaller.
 *
 * A normal app cannot install silently: the system shows its own confirmation, and the
 * result comes back through [InstallStatusReceiver].
 */
class ApkInstaller(private val context: Context) : PackageActions, AppInstaller {

    private val installer: PackageInstaller get() = context.packageManager.packageInstaller

    /** True once the user has allowed this app under "Install unknown apps". */
    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen where the user allows this app to install apps. */
    override fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /**
     * Installs [apks] (a base APK plus optional splits) as [packageName] and waits for the outcome.
     * Copying into the session stops at the next block when the caller is cancelled. Once the
     * session is committed, Android has the install: a stop is passed on as a request to abandon
     * the session ([InstallProgress.committed]), and the answer that follows (installed, refused,
     * or dropped) is what this returns.
     */
    override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult {
        apks.firstOrNull { !it.isFile }?.let {
            return InstallResult.Failure("${it.name} is missing, download it again")
        }
        val (requestId, result) = InstallStatusReceiver.newRequest(packageName, onPrompt = progress::promptShown)
        val sessionId = try {
            withContext(Dispatchers.IO) {
                val active = coroutineContext
                writeSession(packageName, apks, requestId, progress::mayCommit) { done, total ->
                    // Stop between blocks when the job is stopped, so a large APK does not hold it up.
                    active.ensureActive()
                    progress.copied(done, total)
                }
            }
        } catch (e: CancellationException) {
            InstallStatusReceiver.forget(requestId)
            throw e
        } catch (e: Exception) {
            InstallStatusReceiver.forget(requestId)
            return InstallResult.Failure(e.message ?: "Could not hand the APK to the system")
        }
        if (sessionId == null) {
            // A stop came before the commit: the session was dropped and nothing reached Android.
            InstallStatusReceiver.forget(requestId)
            return InstallResult.Cancelled
        }
        // Abandoning is only a request: Android may ignore it once the session is committed.
        progress.committed { runCatching { installer.abandonSession(sessionId) } }
        return try {
            result.await()
        } catch (e: CancellationException) {
            // The task manager never cancels a committed install; only the end of the whole app's
            // scope does. Ask Android to drop it, as nobody will hear its answer.
            runCatching { installer.abandonSession(sessionId) }
            InstallStatusReceiver.forget(requestId)
            throw e
        }
    }

    override fun hasOpenInstall(packageName: String): Boolean? = try {
        // A committed session stays in this list until Android has finished it.
        installer.mySessions.any { it.appPackageName == packageName && it.isCommitted }
    } catch (e: RuntimeException) {
        // The package manager failed: cannot tell.
        null
    }

    override suspend fun uninstall(packageName: String): InstallResult {
        val (requestId, result) = InstallStatusReceiver.newUninstallRequest(packageName)
        try {
            installer.uninstall(packageName, InstallStatusReceiver.sender(context, requestId))
        } catch (e: Exception) {
            InstallStatusReceiver.forget(requestId)
            return InstallResult.Failure(e.message ?: "Could not start the uninstall")
        }
        return try {
            result.await()
        } catch (e: CancellationException) {
            InstallStatusReceiver.forget(requestId)
            throw e
        }
    }

    /**
     * Copies [apks] into a new session and commits it, if [mayCommit] still allows it then. Returns
     * the committed session, or null if [mayCommit] said no (the session is dropped). [onCopied] gets
     * the bytes copied so far, of all of them, and may throw to stop; it is never called after the
     * commit, and a committed session is never abandoned here.
     */
    private fun writeSession(
        packageName: String,
        apks: List<File>,
        requestId: Int,
        mayCommit: () -> Boolean,
        onCopied: (Long, Long) -> Unit,
    ): Int? {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        val total = apks.sumOf { it.length() }
        params.setSize(total)
        if (Build.VERSION.SDK_INT >= 31) {
            // Updates of apps we installed ourselves may skip the prompt. First installs never do.
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)
        }

        val sessionId = installer.createSession(params)
        // Before the commit: from then on only answers carrying this session id are this request's.
        InstallStatusReceiver.bindSession(requestId, sessionId)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                var copied = 0L
                onCopied(0, total)
                apks.forEachIndexed { index, apk ->
                    session.openWrite("$index.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { input ->
                            val buffer = ByteArray(1 shl 20)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                copied += read
                                onCopied(copied, total)
                            }
                        }
                        session.fsync(out)
                    }
                }
                onCopied(total, total)
                if (mayCommit()) {
                    session.commit(InstallStatusReceiver.sender(context, requestId))
                    committed = true
                }
            }
        } catch (e: Exception) {
            // After the commit the session is Android's (only closing our handle failed): keep it.
            if (committed) return sessionId
            runCatching { installer.abandonSession(sessionId) }
            throw e
        }
        if (!committed) {
            runCatching { installer.abandonSession(sessionId) }
            return null
        }
        return sessionId
    }
}

/**
 * Receives install and uninstall results from the system and hands them to the waiting caller.
 *
 * An answer is handed to the request it was addressed to only if nothing in it says it is another
 * request's. An answer that carries a session id ([PackageInstaller.EXTRA_SESSION_ID]) belongs only
 * to the install request bound to that session ([bindSession]); a session committed by an earlier
 * run of QuestShelf (never abandoned, its prompt may still be open) reports to the PendingIntent it
 * was given, and a new run can reuse that request id. An answer that carries no session id (an
 * uninstall's, or an install's from a system that leaves it out: not checked on a headset) is taken
 * when the package it names, if any, is the request's; request ids start at a random point, which
 * keeps such answers of an earlier run away. Otherwise no job would ever hear its answer, and could
 * neither finish nor be stopped. An answer no live request owns is never turned into a job's
 * outcome; Android's package broadcast makes the installed-apps list scan again when such an
 * install goes in.
 */
class InstallStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, NO_SESSION)
        val packageName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        val owner = ownerOf(requestId, sessionId, packageName)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The system wants the user to confirm: show its dialog (also for a session of an
                // earlier run, as before: only Android's answer ends it).
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                val shown = confirm != null && runCatching {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
                if (owner == null) return
                if (shown) owner.onPrompt() else complete(requestId, owner, InstallResult.Failure("Could not open the system confirmation"))
            }
            PackageInstaller.STATUS_SUCCESS -> owner?.let { complete(requestId, it, InstallResult.Success) }
            PackageInstaller.STATUS_FAILURE_ABORTED -> owner?.let { complete(requestId, it, InstallResult.Cancelled) }
            else -> {
                if (owner == null) return
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                complete(
                    requestId,
                    owner,
                    InstallResult.Failure(
                        message = installStatusMessage(status, detail),
                        isConflict = status == PackageInstaller.STATUS_FAILURE_CONFLICT,
                        detail = detail,
                        isInvalid = status == PackageInstaller.STATUS_FAILURE_INVALID,
                    ),
                )
            }
        }
    }

    /**
     * One caller waiting for Android's answer about [packageName]. An install ([uninstall] false)
     * gets its [sessionId] once the session exists ([bindSession]), before it is committed.
     */
    private class Request(
        val result: CompletableDeferred<InstallResult>,
        val onPrompt: () -> Unit,
        val packageName: String,
        val uninstall: Boolean,
    ) {
        @Volatile
        var sessionId: Int = NO_SESSION
    }

    companion object {
        private const val ACTION_STATUS = "dev.questshelf.INSTALL_STATUS"
        private const val EXTRA_REQUEST_ID = "requestId"

        /** What `getIntExtra` gives when the answer carries no session id (Android's ids are positive). */
        private const val NO_SESSION = -1

        /** Starts at a random point, so a new run of QuestShelf rarely reuses an id an earlier run gave Android. */
        private val nextId = AtomicInteger(Random.nextInt(1, 1 shl 30))
        private val pending = ConcurrentHashMap<Int, Request>()

        /**
         * A new install request for [packageName]; [onPrompt] runs when the system shows its install
         * prompt for it. Bind its session before committing.
         */
        fun newRequest(packageName: String, onPrompt: () -> Unit = {}): Pair<Int, CompletableDeferred<InstallResult>> =
            add(Request(CompletableDeferred(), onPrompt, packageName, uninstall = false))

        /** A new uninstall request for [packageName]. */
        fun newUninstallRequest(packageName: String): Pair<Int, CompletableDeferred<InstallResult>> =
            add(Request(CompletableDeferred(), {}, packageName, uninstall = true))

        private fun add(request: Request): Pair<Int, CompletableDeferred<InstallResult>> {
            val id = nextId.getAndIncrement()
            pending[id] = request
            return id to request.result
        }

        /** The install request [requestId] is for session [sessionId]: of answers that carry a session id, only those with this one are its. Call before committing. */
        fun bindSession(requestId: Int, sessionId: Int) {
            pending[requestId]?.sessionId = sessionId
        }

        fun forget(requestId: Int) {
            pending.remove(requestId)
        }

        /**
         * The live request [requestId] if the answer may be its, else null: with a session id
         * ([sessionId]), only the install request bound to exactly that session; without one, the
         * request whose package is the one the answer names ([packageName]), or any if it names none.
         */
        private fun ownerOf(requestId: Int, sessionId: Int, packageName: String?): Request? {
            val request = pending[requestId] ?: return null
            return when {
                sessionId != NO_SESSION -> request.takeIf { !it.uninstall && it.sessionId == sessionId }
                else -> request.takeIf { packageName == null || packageName == it.packageName }
            }
        }

        private fun complete(requestId: Int, request: Request, result: InstallResult) {
            if (pending.remove(requestId, request)) request.result.complete(result)
        }

        /** Where the system should report the outcome of request [requestId]. */
        fun sender(context: Context, requestId: Int): IntentSender {
            val intent = Intent(context, InstallStatusReceiver::class.java)
                .setAction(ACTION_STATUS)
                .putExtra(EXTRA_REQUEST_ID, requestId)
            // The system adds the result extras, so the PendingIntent has to be mutable.
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent
                .getBroadcast(context, requestId, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
                .intentSender
        }
    }
}
