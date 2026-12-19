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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed interface InstallResult {
    data object Success : InstallResult
    data object Cancelled : InstallResult
    /**
     * [message] is ready to show. [isConflict] is true when the system refused the install
     * because it does not match what it already holds for the package (another signing key, or
     * an older version); [detail] is then the system's own explanation, if it gave one.
     */
    data class Failure(val message: String, val isConflict: Boolean = false, val detail: String? = null) : InstallResult
}

/**
 * Installs and removes apps through Android's PackageInstaller.
 *
 * A normal app cannot install silently: the system shows its own confirmation, and the
 * result comes back through [InstallStatusReceiver].
 */
class ApkInstaller(private val context: Context) : PackageActions {

    private val installer: PackageInstaller get() = context.packageManager.packageInstaller

    /** True once the user has allowed this app under "Install unknown apps". */
    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen where the user allows this app to install apps. */
    override fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Installs [apks] (a base APK plus optional splits) as [packageName] and waits for the outcome. */
    suspend fun install(packageName: String, apks: List<File>): InstallResult {
        apks.firstOrNull { !it.isFile }?.let {
            return InstallResult.Failure("${it.name} is missing, download it again")
        }
        val (requestId, result) = InstallStatusReceiver.newRequest()
        val sessionId = try {
            withContext(Dispatchers.IO) { writeSession(packageName, apks, requestId) }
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

    private fun writeSession(packageName: String, apks: List<File>, requestId: Int): Int {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(apks.sumOf { it.length() })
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
                apks.forEachIndexed { index, apk ->
                    session.openWrite("$index.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out, 1 shl 16) }
                        session.fsync(out)
                    }
                }
                session.commit(InstallStatusReceiver.sender(context, requestId))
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
                if (!shown) complete(requestId, InstallResult.Failure("Could not open the system confirmation"))
            }
            PackageInstaller.STATUS_SUCCESS -> complete(requestId, InstallResult.Success)
            PackageInstaller.STATUS_FAILURE_ABORTED -> complete(requestId, InstallResult.Cancelled)
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                complete(
                    requestId,
                    InstallResult.Failure(
                        message = describe(status, detail),
                        isConflict = status == PackageInstaller.STATUS_FAILURE_CONFLICT,
                        detail = detail,
                    ),
                )
            }
        }
    }

    private fun describe(status: Int, detail: String?): String {
        val reason = when (status) {
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "The system blocked this install"
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                "It conflicts with the version already installed (different signature or a downgrade). Uninstall that one first"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This APK is not compatible with the headset"
            PackageInstaller.STATUS_FAILURE_INVALID -> "The APK is damaged or does not match the catalog entry"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage to install"
            else -> "The install failed"
        }
        return if (detail.isNullOrBlank()) reason else "$reason ($detail)"
    }

    companion object {
        private const val ACTION_STATUS = "dev.questshelf.INSTALL_STATUS"
        private const val EXTRA_REQUEST_ID = "requestId"

        private val nextId = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, CompletableDeferred<InstallResult>>()

        fun newRequest(): Pair<Int, CompletableDeferred<InstallResult>> {
            val id = nextId.getAndIncrement()
            val result = CompletableDeferred<InstallResult>()
            pending[id] = result
            return id to result
        }

        fun forget(requestId: Int) {
            pending.remove(requestId)
        }

        private fun complete(requestId: Int, result: InstallResult) {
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
