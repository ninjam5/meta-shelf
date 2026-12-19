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
        val (requestId, result) = InstallStatusReceiver.newRequest(onPrompt = progress::promptShown)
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
        val (requestId, result) = InstallStatusReceiver.newRequest()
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

/** Receives install and uninstall results from the system and hands them to the waiting caller. */
class InstallStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The system wants the user to confirm: show its dialog.
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                val shown = confirm != null && runCatching {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
                if (shown) prompts[requestId]?.invoke() else complete(requestId, InstallResult.Failure("Could not open the system confirmation"))
            }
            PackageInstaller.STATUS_SUCCESS -> complete(requestId, InstallResult.Success)
            PackageInstaller.STATUS_FAILURE_ABORTED -> complete(requestId, InstallResult.Cancelled)
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                complete(
                    requestId,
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

    companion object {
        private const val ACTION_STATUS = "dev.questshelf.INSTALL_STATUS"
        private const val EXTRA_REQUEST_ID = "requestId"

        private val nextId = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, CompletableDeferred<InstallResult>>()

        /** Told when the system prompt of a request was shown. */
        private val prompts = ConcurrentHashMap<Int, () -> Unit>()

        /** A new request; [onPrompt] runs when the system shows its install prompt for it. */
        fun newRequest(onPrompt: () -> Unit = {}): Pair<Int, CompletableDeferred<InstallResult>> {
            val id = nextId.getAndIncrement()
            val result = CompletableDeferred<InstallResult>()
            pending[id] = result
            prompts[id] = onPrompt
            return id to result
        }

        fun forget(requestId: Int) {
            pending.remove(requestId)
            prompts.remove(requestId)
        }

        private fun complete(requestId: Int, result: InstallResult) {
            prompts.remove(requestId)
            pending.remove(requestId)?.complete(result)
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
