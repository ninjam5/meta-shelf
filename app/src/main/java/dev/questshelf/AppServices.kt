package dev.questshelf

import android.content.Intent
import dev.questshelf.archive.ArchiveController
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.privileged.HelperController
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.GameTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * Everything the screens read or call. The screens get it through `LocalContainer`.
 *
 * [AppContainer] is the only implementation in the app. The screenshot tests provide
 * prepared state through these same interfaces, so the screens can be rendered without
 * a headset. When a screen needs something new from the app, add it here.
 */
interface AppServices {
    val scope: CoroutineScope
    val settings: SettingsStore
    val catalog: CatalogStore
    val installedApps: AppInventory
    val apkInstaller: PackageActions
    val tasks: TaskController
    val storage: StorageController

    /** Archive mode: archived apps, archiving and deleting kept data. */
    val archive: ArchiveController

    /**
     * The archive helper's connection (state, connect, disconnect). Deliberately not the shell
     * itself: no screen can run a command.
     */
    val helper: HelperController

    /** Short messages for the user (failed uninstalls, deletes that did not happen, ...). */
    val notices: Notices
}

/** Implemented by [dev.questshelf.data.Settings]. */
interface SettingsStore {
    /** Address of the catalog JSON. Blank means the built-in demo catalog. */
    val catalogUrl: StateFlow<String>

    fun setCatalogUrl(value: String)
}

/** Implemented by [dev.questshelf.data.CatalogRepository]. */
interface CatalogStore {
    val state: StateFlow<CatalogState>

    fun refresh()
}

/** Implemented by [dev.questshelf.install.InstalledApps]. */
interface AppInventory {
    /** Version code of every installed package, by package name. */
    val versions: StateFlow<Map<String, Long>>

    /** Apps the user installed (system apps and this app left out), sorted by name. */
    val apps: StateFlow<List<InstalledApp>>

    /** Starts the app. Returns false if it has nothing that can be launched. */
    fun launch(packageName: String): Boolean
}

/** Implemented by [dev.questshelf.install.ApkInstaller]. */
interface PackageActions {
    /** True once the user has allowed this app under "Install unknown apps". */
    fun canInstall(): Boolean

    /** Opens the system screen where the user allows this app to install apps. */
    fun permissionIntent(): Intent

    suspend fun uninstall(packageName: String): InstallResult
}

/** Implemented by [dev.questshelf.tasks.GameTaskManager]. */
interface TaskController {
    val tasks: StateFlow<Map<String, GameTask>>

    /** Starts, resumes or retries the job for [game]. */
    fun start(game: Game)

    /** Stops a download but keeps what was fetched so far. */
    fun pause(id: String)

    /** Stops the job and deletes its downloaded files. */
    fun cancel(id: String)

    /** Removes a finished task from the list. */
    fun dismiss(id: String)

    /** Deletes one folder of downloaded files, stopping its task first if there is one. */
    suspend fun deleteDownloadFolder(folder: String)
}

/** Implemented by [dev.questshelf.storage.StorageRepository]. */
interface StorageController {
    val snapshot: StateFlow<StorageSnapshot?>

    /** True if the user granted "usage access", which unlocks exact per-app sizes. */
    fun hasUsageAccess(): Boolean

    fun usageAccessIntent(): Intent

    fun refresh()

    suspend fun deleteLeftover(packageName: String)
}
