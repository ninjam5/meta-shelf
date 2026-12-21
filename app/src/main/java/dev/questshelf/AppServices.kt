package dev.questshelf

import android.content.Intent
import dev.questshelf.archive.ArchiveController
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.data.LocalThumbnails
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.InstalledLedger
import dev.questshelf.privileged.HelperController
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.GameTask
import dev.questshelf.update.UpdatesState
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

    /** Cover pictures the current library ships itself, by package name (`data/Thumbnails.kt`). */
    val thumbnails: LocalThumbnails

    /** Available updates of installed games, and checking for them. */
    val updates: UpdateController
}

/** Implemented by [dev.questshelf.update.UpdateCenter]. */
interface UpdateController {
    /** Every installed game with a newer version in the catalog, and when updates were last checked. */
    val state: StateFlow<UpdatesState>

    /**
     * Checks for updates now: loads the catalog again and scans the installed apps again (both in
     * the background), so the list compares the newest catalog with what is installed now.
     */
    fun checkNow()
}

/** Implemented by [dev.questshelf.data.Settings]. */
interface SettingsStore {
    /** Address of the catalog JSON. Blank means the built-in demo catalog. */
    val catalogUrl: StateFlow<String>

    fun setCatalogUrl(value: String)

    /** Whether a light, playful second line is shown under some waits and successes. On by default. */
    val playfulMessages: StateFlow<Boolean>

    fun setPlayfulMessages(on: Boolean)

    /** The first-run welcome on the Library page was dismissed. */
    val welcomeSeen: StateFlow<Boolean>

    fun setWelcomeSeen()

    /**
     * The Rookie mirror: the library comes out of the mirror's `meta.7z` instead of a catalog JSON at
     * [catalogUrl]. Off unless turned on. [vrpApiKey] and [vrpArchivePassword] are secrets — never put
     * either one in a notice, a task message or a log.
     */
    val vrpMirrorEnabled: StateFlow<Boolean>

    fun setVrpMirrorEnabled(on: Boolean)

    /** The mirror's root address. Blank means the address the mirror was measured at. */
    val vrpMirrorUrl: StateFlow<String>

    fun setVrpMirrorUrl(value: String)

    /** The `X-API-Key` value. Blank means the key the mirror was measured at. */
    val vrpApiKey: StateFlow<String>

    fun setVrpApiKey(value: String)

    /** The archive password, as a person types it. Blank means the published one. */
    val vrpArchivePassword: StateFlow<String>

    fun setVrpArchivePassword(value: String)
}

/** Implemented by [dev.questshelf.data.CatalogRepository]. */
interface CatalogStore {
    val state: StateFlow<CatalogState>

    fun refresh()
}

/**
 * Implemented by [dev.questshelf.install.InstalledApps].
 *
 * [versions] and [apps] are for decisions that install or delete something: they hold a scan of
 * this run only while it is the latest result, and are empty otherwise ("not loaded"). Screens
 * show [ledger] instead, which may be the list saved by an earlier run.
 */
interface AppInventory {
    /** Version code of every installed package (system ones too), from a scan of this run; empty if none. */
    val versions: StateFlow<Map<String, Long>>

    /** Apps the user installed (system apps and this app left out), sorted by name; from a scan of this run, empty if none. */
    val apps: StateFlow<List<InstalledApp>>

    /** The ledger of the user's apps, for display: saved or freshly scanned, with when it was scanned. */
    val ledger: StateFlow<InstalledLedger>

    /** Scans the installed apps again (in the background). */
    fun refresh()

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

    /**
     * Stops the job but keeps what was fetched so far: Pause during a download, Stop while it waits
     * for or shows the system install prompt (it is then ready to install again).
     */
    fun pause(id: String)

    /** Stops the job and deletes its downloaded files. Screens ask the user first. */
    fun cancel(id: String)

    /** Removes a finished task from the list. */
    fun dismiss(id: String)

    /** Deletes one folder of downloaded files, stopping its task first if there is one. */
    suspend fun deleteDownloadFolder(folder: String)
}

/** Implemented by [dev.questshelf.storage.StorageRepository]. */
interface StorageController {
    val snapshot: StateFlow<StorageSnapshot?>

    /** A measurement is running (the snapshot shown is the previous one, or none yet). */
    val measuringNow: StateFlow<Boolean>

    /** True if the user granted "usage access", which unlocks exact per-app sizes. */
    fun hasUsageAccess(): Boolean

    fun usageAccessIntent(): Intent

    fun refresh()

    suspend fun deleteLeftover(packageName: String)
}
