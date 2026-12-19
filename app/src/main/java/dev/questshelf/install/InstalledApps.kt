package dev.questshelf.install

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import dev.questshelf.AppInventory
import dev.questshelf.Notices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class InstalledApp(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
)

/** What the task manager needs to know about installed versions. [InstalledApps] in the app; a fake in tests. */
interface InstalledVersions {
    /** Version code of every installed package from a successful scan of this run; empty if there is none (not loaded). */
    val versions: StateFlow<Map<String, Long>>

    /** Scans the installed packages now and returns once [versions] holds the result. */
    suspend fun refreshNow()
}

/**
 * Keeps track of what is installed on the headset: scans at start, on every package broadcast and
 * when asked, and keeps a ledger of the user's apps ([ledger], saved by [store]) so the screens can
 * show the last known list at once.
 *
 * Two kinds of list, on purpose:
 * - [ledger] is for display. At start it is the saved list from an earlier run ([LedgerSource.Saved])
 *   until the first scan; a failed scan keeps the last good list ([LedgerSource.ScanFailed]).
 * - [versions] and [apps] are for decisions (deleting, installing, archiving). They hold a scan of
 *   this run only while it is the latest result ([installedForDecisions]); otherwise they are empty,
 *   which every decision already treats as "not loaded yet".
 */
class InstalledApps(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: InstalledLedgerStore,
    private val notices: Notices,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Reads the package manager; throws if it cannot. Replaced in tests. */
    private val scanner: () -> ScanResult = { androidScan(context) },
    /** False in tests that drive scans themselves. */
    listenForChanges: Boolean = true,
) : AppInventory, InstalledVersions {
    /**
     * Each scan takes a number when it starts; a scan publishes only if no later-started scan
     * has published already, so an old scan that finishes late cannot bring back a version that
     * was just replaced (an "Update" button flashing back after an update).
     */
    private val scans = AtomicLong(0)
    private var published = 0L

    /** Scans running now; the ledger says "scanning" until the last of them has ended. */
    private val running = AtomicInteger(0)
    private val lock = Any()

    /** The current streak of failed scans was told to the user already (one notice per streak). Guarded by [lock]. */
    private var failureShown = false

    private val _versions = MutableStateFlow<Map<String, Long>>(emptyMap())
    override val versions: StateFlow<Map<String, Long>> = _versions.asStateFlow()

    private val _apps = MutableStateFlow<List<InstalledApp>>(emptyList())

    /** Apps the user installed (system apps and this app left out), sorted by name; from a scan of this run only. */
    override val apps: StateFlow<List<InstalledApp>> = _apps.asStateFlow()

    private val _ledger = MutableStateFlow(InstalledLedger(scanning = true))
    override val ledger: StateFlow<InstalledLedger> = _ledger.asStateFlow()

    init {
        if (listenForChanges) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = refresh()
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        scope.launch(Dispatchers.IO) {
            // The saved list first, so the screens have something to show; then a real scan.
            loadSaved()
            scan()
        }
    }

    private var savedLoaded = false

    private fun loadSaved() = synchronized(lock) { loadSavedLocked() }

    /**
     * Reads the saved ledger once, so a scan compares with it (and keeps its "first seen" dates)
     * even if the scan comes first. Shows it unless a scan has already published. Call with [lock] held.
     */
    private fun loadSavedLocked() {
        if (savedLoaded) return
        savedLoaded = true
        val (entries, scannedAt) = store.load()
        if (published > 0) return
        run {
            _ledger.value = InstalledLedger(
                entries = entries,
                scannedAt = scannedAt,
                source = if (scannedAt == null && entries.isEmpty()) LedgerSource.None else LedgerSource.Saved,
                scanning = true,
            )
        }
    }

    /** Scans again in the background. */
    override fun refresh() {
        scope.launch(Dispatchers.IO) { scan() }
    }

    override suspend fun refreshNow() = withContext(Dispatchers.IO) { scan() }

    private fun scan() {
        val number = scans.incrementAndGet()
        running.incrementAndGet()
        _ledger.update { it.copy(scanning = true) }
        try {
            scanCounted(number)
        } finally {
            if (running.decrementAndGet() == 0) _ledger.update { it.copy(scanning = false) }
        }
    }

    /** One scan, numbered [number]; [running] counts it while it runs. */
    private fun scanCounted(number: Long) {
        val result = try {
            scanner().also { if (it.all.isEmpty()) throw IOException("Android listed no installed packages") }
        } catch (e: Exception) {
            publishFailure(number, e.message ?: e.javaClass.simpleName)
            return
        }
        val now = clock()
        val saveProblem = synchronized(lock) {
            if (number < published) return
            loadSavedLocked()
            published = number
            // A scan worked: the next failure starts a new streak and is told again.
            failureShown = false
            val change = mergeScan(_ledger.value.entries, result.userApps, now)
            // Another scan still running keeps the list marked as being scanned.
            val fresh = InstalledLedger(change.entries, scannedAt = now, source = LedgerSource.Fresh, scanning = running.get() > 1)
            val forDecisions = installedForDecisions(fresh.source, result)
            _versions.value = forDecisions?.all.orEmpty()
            _apps.value = forDecisions?.userApps.orEmpty()
                .map { InstalledApp(it.packageName, it.label, it.versionName, it.versionCode) }
                .sortedBy { it.label.lowercase() }
            // Saved before it is shown, so what is on screen is also what the next start finds.
            val problem = try {
                store.save(change.entries, now)
                null
            } catch (e: IOException) {
                e.message ?: "could not write it"
            }
            _ledger.value = fresh
            problem
        }
        // The list in memory is right; only the copy for the next start is missing.
        if (saveProblem != null) notices.show("Could not save the list of installed apps: $saveProblem")
    }

    /**
     * The scan failed: keep the last good list, mark it not fresh, and stop decisions from using it.
     * The user is told once per streak of failures: again only after a scan has worked in between.
     */
    private fun publishFailure(number: Long, reason: String) {
        val first = synchronized(lock) {
            if (number < published) return
            loadSavedLocked()
            published = number
            _versions.value = emptyMap()
            _apps.value = emptyList()
            _ledger.update { it.copy(source = LedgerSource.ScanFailed, scanning = running.get() > 1, error = reason) }
            (!failureShown).also { failureShown = true }
        }
        if (first) {
            notices.show(
                "Could not read the list of installed apps ($reason). The last known list is shown, and nothing is " +
                    "deleted or installed based on it until a scan works.",
            )
        }
    }

    /** Starts the app. Returns false if it has nothing that can be launched. */
    override fun launch(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    companion object {
        /** Reads every installed package from Android; throws if the package manager fails. */
        fun androidScan(context: Context): ScanResult {
            val pm = context.packageManager
            val packages = pm.getInstalledPackages(0)
            val all = packages.associate { it.packageName to PackageInfoCompat.getLongVersionCode(it) }
            val userApps = packages.mapNotNull { info ->
                val app = info.applicationInfo ?: return@mapNotNull null
                if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0) return@mapNotNull null
                if (info.packageName == context.packageName) return@mapNotNull null
                ScannedApp(
                    packageName = info.packageName,
                    label = app.loadLabel(pm).toString(),
                    versionCode = PackageInfoCompat.getLongVersionCode(info),
                    versionName = info.versionName.orEmpty(),
                    installer = installerOf(pm, info.packageName),
                )
            }
            return ScanResult(all, userApps)
        }

        private fun installerOf(pm: PackageManager, packageName: String): String? = try {
            if (Build.VERSION.SDK_INT >= 30) {
                pm.getInstallSourceInfo(packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                pm.getInstallerPackageName(packageName)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            null
        } catch (e: RuntimeException) {
            // Only a detail for the ledger; the app itself is still listed.
            null
        }
    }
}
