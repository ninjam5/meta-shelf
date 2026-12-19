package dev.questshelf

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Process
import dev.questshelf.archive.AndroidAppFacts
import dev.questshelf.archive.ArchiveManager
import dev.questshelf.archive.ArchiveStore
import dev.questshelf.data.CatalogRepository
import dev.questshelf.data.Settings
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.ApkInstaller
import dev.questshelf.install.InstalledApps
import dev.questshelf.install.ObbInstaller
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

/** Tracks whether one of our screens is visible. System prompts can only be shown then. */
class AppForeground(app: Application) : Application.ActivityLifecycleCallbacks {
    @Volatile
    private var started = 0

    val isForeground: Boolean get() = started > 0

    init {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        started++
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

    private val foreground = AppForeground(app)

    override val settings = Settings(app)
    override val catalog = CatalogRepository(app, settings, http, scope)
    override val installedApps = InstalledApps(app, scope)
    override val apkInstaller = ApkInstaller(app)
    val obbInstaller = ObbInstaller()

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
        notices = notices,
        isArchived = { packageName -> archive.archived.value.any { it.packageName == packageName } },
    )

    override val storage: StorageRepository = StorageRepository(app, scope, installedApps, obbInstaller, downloadRoot = { tasks.downloadRoot })

    init {
        catalog.refresh()
        scope.launch {
            catalog.state.collect { state -> state.catalog?.let { tasks.restore(it.games) } }
        }
        scope.launch { archive.start() }
        // One quiet try with a key the headset may already trust. The user did not ask for it, so
        // a failure is not shown as one (AdbShellHelper.connectQuietly decides what it shows).
        scope.launch(Dispatchers.IO) {
            if (helperKeys.hasKey()) privilegedShell.connectQuietly()
        }
    }
}
