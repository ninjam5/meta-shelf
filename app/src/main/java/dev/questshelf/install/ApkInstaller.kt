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

    companion object {
        val None = object : InstallProgress {}
    }
}

/** What the task manager needs to install an app. [ApkInstaller] in the app; a fake in tests. */
interface AppInstaller {
    /** True once the user has allowed this app under "Install unknown apps". */
    fun canInstall(): Boolean

    /** Installs [apks] (a base APK plus optional splits) as [packageName] and waits for the outcome. */
    suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress = InstallProgress.None): InstallResult
}

/**
 * The text for a failed install, from the system's [status] and its own [detail]. Never advises
 * uninstalling: for an update that would delete the saves. A downgrade arrives as
 * `STATUS_FAILURE_INVALID` with a detail naming `INSTALL_FAILED_VERSION_DOWNGRADE`, and is said as one.
 */
fun installStatusMessage(status: Int, detail: String?): String {
    val downgrade = detail.orEmpty().contains("VERSION_DOWNGRADE", ignoreCase = true)
    val reason = when {
        downgrade -> "Android does not install an older version over a newer one, so nothing was changed"
        status == PackageInstaller.STATUS_FAILURE_BLOCKED -> "The system blocked this install"
        status == PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "Android refused it because it does not fit what is already on the headset for this app (a different " +
                "publisher's signature, or an older version). Nothing was changed"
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

    /** Installs [apks] (a base APK plus optional splits) as [packageName] and waits for the outcome. */
    override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult {
        apks.firstOrNull { !it.isFile }?.let {
            return InstallResult.Failure("${it.name} is missing, download it again")
        }
        val (requestId, result) = InstallStatusReceiver.newRequest(onPrompt = progress::promptShown)
        val sessionId = try {
            withContext(Dispatchers.IO) {
                val active = coroutineContext
                writeSession(packageName, apks, requestId) { done, total ->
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
        return try {
            result.await()
        } catch (e: CancellationException) {
            runCatching { installer.abandonSession(sessionId) }
            InstallStatusReceiver.forget(requestId)
            throw e
        }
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

    /** Copies [apks] into a new session and commits it. [onCopied] gets the bytes copied so far, of all of them. */
    private fun writeSession(packageName: String, apks: List<File>, requestId: Int, onCopied: (Long, Long) -> Unit): Int {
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
                session.commit(InstallStatusReceiver.sender(context, requestId))
                onCopied(total, total)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw e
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
