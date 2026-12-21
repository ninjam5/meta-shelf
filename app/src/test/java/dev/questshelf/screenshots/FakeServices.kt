package dev.questshelf.screenshots

import android.content.Intent
import dev.questshelf.AppInventory
import dev.questshelf.AppServices
import dev.questshelf.CatalogStore
import dev.questshelf.NoticeBoard
import dev.questshelf.PackageActions
import dev.questshelf.SettingsStore
import dev.questshelf.StorageController
import dev.questshelf.TaskController
import dev.questshelf.UpdateController
import dev.questshelf.update.UpdatesState
import dev.questshelf.archive.ArchiveController
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveResult
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.LedgerEntry
import dev.questshelf.install.LedgerSource
import dev.questshelf.privileged.HelperController
import dev.questshelf.privileged.HelperState
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.GameTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.Collections

/**
 * A fixed picture of the app's state for the screenshot tests.
 *
 * The screens read it exactly as they read [dev.questshelf.AppContainer]. Nothing here
 * downloads, installs or measures anything: actions are only recorded in [calls], and
 * "refresh" keeps the prepared state as it is.
 */
class FakeServices(
    catalog: CatalogState,
    versions: Map<String, Long> = emptyMap(),
    apps: List<InstalledApp> = emptyList(),
    tasks: Map<String, GameTask> = emptyMap(),
    snapshot: StorageSnapshot? = null,
    canInstall: Boolean = true,
    usageAccess: Boolean = false,
    catalogUrl: String = "",
    /** What the system "answers" to an uninstall. The user saying no is the default. */
    private val uninstallResult: (packageName: String) -> InstallResult = { InstallResult.Cancelled },
    /** When set, deleting leftover data fails with this exception. */
    private val deleteLeftoverFailure: Exception? = null,
    /** When set, deleting a download folder fails with this exception (the task manager refused, for example). */
    private val deleteDownloadFailure: Exception? = null,
    archived: List<ArchivedApp> = emptyList(),
    helperState: HelperState = HelperState.NotConnected,
    /** What archiving "does". By default it is refused, so a test sees only what it asked for. */
    private val archiveResult: (packageName: String) -> ArchiveResult = { ArchiveResult.Refused("Not prepared") },
    private val deleteKeptResult: (packageName: String) -> ArchiveResult = { ArchiveResult.Refused("Not prepared") },
    /** Saved icons of archived apps, by package name. */
    private val archivedIcons: Map<String, File> = emptyMap(),
    /** What the Updates page shows. Nothing by default. */
    updates: UpdatesState = UpdatesState(),
    /** Where the installed-apps list comes from, when it was scanned, and why the latest scan failed. */
    ledgerSource: LedgerSource = LedgerSource.Fresh,
    scannedAt: Long? = System.currentTimeMillis() - 5 * 60_000,
    scanError: String? = null,
    /** Whether starting an installed app works. It does by default. */
    private val launchable: (packageName: String) -> Boolean = { true },
    /** The "Playful messages" setting. On, as in a fresh install. */
    playful: Boolean = true,
    /** The first-run welcome was dismissed. True by default, so most pictures show the page as it usually is. */
    welcomeSeen: Boolean = true,
    /** A storage measurement is running. */
    measuring: Boolean = false,
    /** Archive-mode operations running now, by package. */
    archiveProgress: Map<String, ArchiveProgress> = emptyMap(),
) : AppServices {
    /** Recorded actions. Written from the UI thread and from the scope's threads. */
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override val notices = NoticeBoard()

    private val job = Job()
    override val scope = CoroutineScope(job)

    fun close() = job.cancel()

    override val settings = object : SettingsStore {
        override val catalogUrl: StateFlow<String> = MutableStateFlow(catalogUrl)
        override fun setCatalogUrl(value: String) {
            calls += "setCatalogUrl($value)"
        }

        private val playfulState = MutableStateFlow(playful)
        override val playfulMessages: StateFlow<Boolean> = playfulState
        override fun setPlayfulMessages(on: Boolean) {
            calls += "setPlayfulMessages($on)"
            playfulState.value = on
        }

        private val welcomeState = MutableStateFlow(welcomeSeen)
        override val welcomeSeen: StateFlow<Boolean> = welcomeState
        override fun setWelcomeSeen() {
            calls += "setWelcomeSeen"
            welcomeState.value = true
        }

        override val vrpMirrorEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override fun setVrpMirrorEnabled(on: Boolean) {
            calls += "setVrpMirrorEnabled($on)"
        }

        override val vrpMirrorUrl: StateFlow<String> = MutableStateFlow("https://go.srcdl1.xyz/")
        override fun setVrpMirrorUrl(value: String) {
            calls += "setVrpMirrorUrl($value)"
        }

        override val vrpApiKey: StateFlow<String> = MutableStateFlow("test-key")
        override fun setVrpApiKey(value: String) {
            calls += "setVrpApiKey($value)"
        }

        override val vrpArchivePassword: StateFlow<String> = MutableStateFlow("test-password")
        override fun setVrpArchivePassword(value: String) {
            calls += "setVrpArchivePassword($value)"
        }
    }

    override val catalog = object : CatalogStore {
        override val state: StateFlow<CatalogState> = MutableStateFlow(catalog)
        override fun refresh() {
            calls += "catalog.refresh"
        }
    }

    override val installedApps = object : AppInventory {
        override val versions: StateFlow<Map<String, Long>> = MutableStateFlow(versions)
        override val apps: StateFlow<List<InstalledApp>> = MutableStateFlow(apps.sortedBy { it.label.lowercase() })

        /** Every package in [versions] and [apps], as the screens' ledger. */
        override val ledger: StateFlow<InstalledLedger> = MutableStateFlow(
            InstalledLedger(
                entries = (versions.keys + apps.map { it.packageName }).map { pkg ->
                    val app = apps.firstOrNull { it.packageName == pkg }
                    LedgerEntry(
                        packageName = pkg,
                        label = app?.label ?: pkg,
                        versionCode = versions[pkg] ?: app?.versionCode ?: 0,
                        versionName = app?.versionName.orEmpty(),
                        firstSeenAt = 0,
                        versionChangedAt = 0,
                    )
                }.sortedBy { it.label.lowercase() },
                scannedAt = scannedAt,
                source = ledgerSource,
                error = scanError,
            ),
        )

        override fun refresh() {
            calls += "installedApps.refresh"
        }

        override fun launch(packageName: String): Boolean {
            calls += "launch($packageName)"
            return launchable(packageName)
        }
    }

    override val apkInstaller = object : PackageActions {
        override fun canInstall(): Boolean = canInstall
        override fun permissionIntent(): Intent = Intent("dev.questshelf.screenshots.INSTALL_PERMISSION")
        override suspend fun uninstall(packageName: String): InstallResult {
            calls += "uninstall($packageName)"
            return uninstallResult(packageName)
        }
    }

    override val tasks = object : TaskController {
        override val tasks: StateFlow<Map<String, GameTask>> = MutableStateFlow(tasks)
        override fun start(game: Game) {
            calls += "start(${game.id})"
        }
        override fun pause(id: String) {
            calls += "pause($id)"
        }
        override fun cancel(id: String) {
            calls += "cancel($id)"
        }
        override fun dismiss(id: String) {
            calls += "dismiss($id)"
        }
        override suspend fun deleteDownloadFolder(folder: String) {
            calls += "deleteDownloadFolder($folder)"
            deleteDownloadFailure?.let { throw it }
        }
    }

    override val archive = object : ArchiveController {
        override val archived: StateFlow<List<ArchivedApp>> = MutableStateFlow(archived)
        override val busy: StateFlow<Set<String>> = MutableStateFlow(archiveProgress.keys)
        override val progress: StateFlow<Map<String, ArchiveProgress>> = MutableStateFlow(archiveProgress)
        override fun iconFile(packageName: String): File? = archivedIcons[packageName]
        override suspend fun archive(packageName: String): ArchiveResult {
            calls += "archive($packageName)"
            return archiveResult(packageName)
        }
        override suspend fun deleteKeptData(packageName: String): ArchiveResult {
            calls += "deleteKeptData($packageName)"
            return deleteKeptResult(packageName)
        }
    }

    /** No library in a screenshot ships its own covers, so every tile keeps its letter. */
    override val thumbnails: dev.questshelf.data.LocalThumbnails = dev.questshelf.data.NoThumbnails

    override val helper = object : HelperController {
        override val state: StateFlow<HelperState> = MutableStateFlow(helperState)
        override fun connect() {
            calls += "helper.connect"
        }
        override fun disconnect() {
            calls += "helper.disconnect"
        }
    }

    override val updates = object : UpdateController {
        override val state: StateFlow<UpdatesState> = MutableStateFlow(updates)
        override fun checkNow() {
            calls += "updates.checkNow"
        }
    }

    override val storage = object : StorageController {
        override val snapshot: StateFlow<StorageSnapshot?> = MutableStateFlow(snapshot)
        override val measuringNow: StateFlow<Boolean> = MutableStateFlow(measuring)
        override fun hasUsageAccess(): Boolean = usageAccess
        override fun usageAccessIntent(): Intent = Intent("dev.questshelf.screenshots.USAGE_ACCESS")
        override fun refresh() {
            calls += "storage.refresh"
        }
        override suspend fun deleteLeftover(packageName: String) {
            calls += "deleteLeftover($packageName)"
            deleteLeftoverFailure?.let { throw it }
        }
    }
}
