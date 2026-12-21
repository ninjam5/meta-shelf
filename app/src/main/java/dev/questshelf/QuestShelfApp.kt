package dev.questshelf

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Process
import dev.questshelf.archive.AndroidAppFacts
import dev.questshelf.archive.ArchiveManager
import dev.questshelf.archive.ArchiveStore
import dev.questshelf.data.CatalogRepository
import dev.questshelf.data.ThumbnailCache
import dev.questshelf.data.Settings
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.AndroidPackageFacts
import dev.questshelf.install.ApkInstaller
import dev.questshelf.install.InstalledApps
import dev.questshelf.install.InstalledLedgerStore
import dev.questshelf.install.refreshDue
import kotlinx.coroutines.delay
import dev.questshelf.install.ObbInstaller
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.UpdateCenter
import java.io.IOException
import dev.questshelf.privileged.AdbKeyStore
import dev.questshelf.privileged.AdbShellHelper
import dev.questshelf.privileged.DadbLinkOpener
import dev.questshelf.privileged.HelperController
import dev.questshelf.storage.StorageRepository
import dev.questshelf.tasks.GameTaskManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class QuestShelfApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

/**
 * Tracks whether one of our screens is visible. System prompts can only be shown then.
 * [onEnter] runs (on the main thread) each time a screen becomes visible after none was.
 */
class AppForeground(app: Application, private val onEnter: () -> Unit = {}) : Application.ActivityLifecycleCallbacks {
    @Volatile
    private var started = 0

    val isForeground: Boolean get() = started > 0

    init {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        started++
        if (started == 1) onEnter()
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** The app's long-lived objects, created once and shared by every screen. */
class AppContainer(app: Application) : AppServices {
    override val notices = NoticeBoard()

    /**
     * Background work of the whole app. Work started from the UI reports its own failures
     * (`launchReporting`); the handler is the last line of defence, so a failure nobody caught
     * becomes a message instead of a crash.
     */
    override val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> notices.show(problemText("Something went wrong", e)) },
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Coming back on screen may scan and check again; what it uses is built below and only used once a screen starts.
    private val foreground = AppForeground(app, onEnter = { onAppVisible() })

    override val settings = Settings(app)

    /**
     * The cover pictures a library ships inside its own archive (the mirror's), in the cache because
     * every one can be fetched again; screens look them up by package name (`data/Thumbnails.kt`).
     */
    override val thumbnails = ThumbnailCache(File(app.cacheDir, "thumbnails"))
    override val catalog = CatalogRepository(app, settings, http, scope, thumbnails = thumbnails)

    /** Loads the saved ledger of installed apps, then scans (see InstalledApps). */
    override val installedApps = InstalledApps(
        context = app,
        scope = scope,
        store = InstalledLedgerStore(File(app.filesDir, "installed/ledger.json"), report = notices::show),
        notices = notices,
    )
    override val apkInstaller = ApkInstaller(app)
    val obbInstaller = ObbInstaller()

    /** What QuestShelf installed and checked, per package; read on first use. */
    private val installRecords = InstallRecordStore(File(app.filesDir, "updates/installed.json"), report = notices::show)

    private val packageFacts = AndroidPackageFacts(app)

    /** The helper's key lives in the app's private files; it never leaves the headset. */
    private val helperKeys = AdbKeyStore(File(app.filesDir, "helper"))

    /** The archive helper itself. Kept private: screens only get [helper], which cannot run commands. */
    private val privilegedShell = AdbShellHelper(scope, DadbLinkOpener(helperKeys))

    override val helper: HelperController = object : HelperController by privilegedShell {}

    override val archive: ArchiveManager = ArchiveManager(
        scope = scope,
        shell = privilegedShell,
        store = ArchiveStore(File(app.filesDir, "archive/archived.json")),
        inventory = installedApps,
        facts = AndroidAppFacts(app, obbInstaller),
        notices = notices,
        ownPackage = app.packageName,
        // Android numbers users by uid / 100000 (UserHandle.PER_USER_RANGE).
        userId = Process.myUid() / 100_000,
        refresh = {
            installedApps.refresh()
            storage.refresh()
        },
    )

    override val tasks = GameTaskManager(
        context = app,
        scope = scope,
        downloader = FileDownloader(http),
        apkInstaller = apkInstaller,
        obbInstaller = obbInstaller,
        installedApps = installedApps,
        isAppInForeground = { foreground.isForeground },
        headersFor = { url -> catalog.source.headersFor(url) },
        volumesOf = { file -> catalog.source.volumesOf(file) },
        releasePassword = { game -> catalog.source.releasePasswordOf(game) },
        notices = notices,
        installRecords = installRecords,
        packageFacts = packageFacts,
        archivedVersion = { packageName -> archive.archived.value.firstOrNull { it.packageName == packageName }?.versionCode },
    )

    override val storage: StorageRepository =
        StorageRepository(app, scope, installedApps, obbInstaller, downloadRoot = { tasks.downloadRoot }, gameJobs = tasks)

    override val updates = UpdateCenter(
        scope = scope,
        catalog = catalog,
        inventory = installedApps,
        records = installRecords,
        obbInstaller = obbInstaller,
        packageFacts = packageFacts,
        ownPackage = app.packageName,
    )

    init {
        catalog.refresh()
        scope.launch {
            catalog.state.collect { state -> state.catalog?.let { tasks.restore(it.games) } }
        }
        // A package that is gone takes QuestShelf's record of what it installed with it.
        scope.launch(Dispatchers.IO) {
            installedApps.versions.collect { versions ->
                try {
                    installRecords.forgetUninstalled(versions) { packageName -> packageFacts.isInstalled(packageName) }
                } catch (e: IOException) {
                    notices.show(problemText("Could not update QuestShelf's list of installed game files", e))
                }
            }
        }
        scope.launch { archive.start() }
        // While a screen is visible, scan and check again whenever the last success is older than
        // REFRESH_INTERVAL_MS. Nothing runs while the app is in the background.
        scope.launch {
            while (true) {
                delay(REFRESH_TICK_MS)
                if (foreground.isForeground) refreshIfDue()
            }
        }
        // One quiet try with a key the headset may already trust. The user did not ask for it, so
        // a failure is not shown as one (AdbShellHelper.connectQuietly decides what it shows).
        scope.launch(Dispatchers.IO) {
            if (helperKeys.hasKey()) privilegedShell.connectQuietly()
        }
    }

    /** A screen became visible: tell about downloads that wait for Install, and refresh what is due. */
    private fun onAppVisible() {
        tasks.onAppVisible()
        refreshIfDue()
    }

    /** Scans the installed apps and loads the catalog again, each only if its last success is old (`refreshDue`). */
    private fun refreshIfDue() {
        val ledger = installedApps.ledger.value
        if (refreshDue(ledger.scannedAt, System.currentTimeMillis(), ledger.scanning)) installedApps.refresh()
        updates.refreshIfDue()
    }

    private companion object {
        /** How often a visible app looks whether a refresh is due. */
        const val REFRESH_TICK_MS = 10L * 60 * 1000
    }
}
