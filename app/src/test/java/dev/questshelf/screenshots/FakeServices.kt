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
import dev.questshelf.archive.ArchiveController
import dev.questshelf.archive.ArchiveResult
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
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
    archived: List<ArchivedApp> = emptyList(),
    helperState: HelperState = HelperState.NotConnected,
    /** What archiving "does". By default it is refused, so a test sees only what it asked for. */
    private val archiveResult: (packageName: String) -> ArchiveResult = { ArchiveResult.Refused("Not prepared") },
    private val deleteKeptResult: (packageName: String) -> ArchiveResult = { ArchiveResult.Refused("Not prepared") },
    /** Saved icons of archived apps, by package name. */
    private val archivedIcons: Map<String, File> = emptyMap(),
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
        override fun launch(packageName: String): Boolean {
            calls += "launch($packageName)"
            return true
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
        }
    }

    override val archive = object : ArchiveController {
        override val archived: StateFlow<List<ArchivedApp>> = MutableStateFlow(archived)
        override val busy: StateFlow<Set<String>> = MutableStateFlow(emptySet())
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

    override val helper = object : HelperController {
        override val state: StateFlow<HelperState> = MutableStateFlow(helperState)
        override fun connect() {
            calls += "helper.connect"
        }
        override fun disconnect() {
            calls += "helper.disconnect"
        }
    }

    override val storage = object : StorageController {
        override val snapshot: StateFlow<StorageSnapshot?> = MutableStateFlow(snapshot)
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
