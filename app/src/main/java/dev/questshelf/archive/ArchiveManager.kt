package dev.questshelf.archive

import dev.questshelf.AppInventory
import dev.questshelf.Notices
import dev.questshelf.data.PackageNames
import dev.questshelf.privileged.HelperState
import dev.questshelf.privileged.PrivilegedShell
import dev.questshelf.privileged.ShellAnswers
import dev.questshelf.privileged.ShellCommand
import dev.questshelf.privileged.ShellCommand.SharedFolder
import dev.questshelf.privileged.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** What Android says about an installed app, read just before archiving it. */
data class AppDetails(
    val label: String,
    val versionCode: Long,
    val versionName: String,
    /** The APK files. */
    val appBytes: Long,
    /** `Android/obb/<package>`. */
    val obbBytes: Long,
)

/** The few things archiving asks Android about apps. `AndroidAppFacts` in the app; a fake in tests. Blocking. */
interface AppFacts {
    /** True if installed for this user, false if not, null if it could not be told. */
    fun isInstalled(packageName: String): Boolean?

    /** Name, version and sizes of an installed app; null if it is not installed. */
    fun details(packageName: String): AppDetails?

    /** Saves the app's icon as a PNG at [target]. False if that was not possible. */
    fun saveIcon(packageName: String, target: File): Boolean
}

/** How an archive or a "delete kept data" ended. [message] is for the user. */
sealed interface ArchiveResult {
    val message: String

    /** Archived and checked: the app is gone, Android lists its data as kept. */
    data class Archived(val record: ArchivedApp, override val message: String) : ArchiveResult

    /**
     * Archived as [Archived], but the check found `Android/data/<package>` there before and gone
     * after ([dataFolderLost]): saves the game kept in that folder may be lost. Never a success.
     */
    data class ArchivedDataFolderGone(val record: ArchivedApp, override val message: String) : ArchiveResult

    /** The app was removed, but whether the data was kept could not be checked. Nothing else was deleted. */
    data class Unverified(override val message: String) : ArchiveResult

    /** The app was removed and the headset did not keep its data. Nothing else was deleted. */
    data class NotKept(override val message: String) : ArchiveResult

    /** Nothing was done (not allowed, or the helper is not connected). */
    data class Refused(override val message: String) : ArchiveResult

    /** Something went wrong; [message] says what state things are in. */
    data class Failed(override val message: String) : ArchiveResult

    /** The kept data is deleted and Android no longer lists the package. */
    data class KeptDataDeleted(override val message: String) : ArchiveResult

    /** The shared-storage files are deleted, but Android still lists the package (it may hold internal data). */
    data class KeptDataPartlyDeleted(override val message: String) : ArchiveResult
}

/** Which archive-mode operation an [ArchiveProgress] is about. */
enum class ArchiveWork {
    /** Archiving: 8 steps (`ArchiveManager.archive`). */
    Archiving,

    /** Deleting what an archived app kept: 4 steps (`ArchiveManager.deleteKeptData`). */
    DeletingKept,
}

/** Where a running archive-mode operation on an app named [label] is: [step] of [of]. Worded by `archiveProgressText`. */
data class ArchiveProgress(val work: ArchiveWork, val label: String, val step: Int, val of: Int)

/** What screens may do with archives. Implemented by [ArchiveManager]. */
interface ArchiveController {
    /** Apps that are archived now (finished archives only), oldest first. */
    val archived: StateFlow<List<ArchivedApp>>

    /** Packages being archived, or having their kept data deleted, right now. */
    val busy: StateFlow<Set<String>>

    /** The step each of [busy] is at, by package. */
    val progress: StateFlow<Map<String, ArchiveProgress>>

    /** The saved icon of an archived app, if there is one. */
    fun iconFile(packageName: String): File?

    /** Archives an installed app: uninstalls it but keeps its data. Never throws for an expected problem. */
    suspend fun archive(packageName: String): ArchiveResult

    /** Deletes what an archived app kept, so its saves are gone for good. */
    suspend fun deleteKeptData(packageName: String): ArchiveResult
}

/**
 * Archive mode: remove a game but keep its saves, like the Nintendo Switch's archive. It uses
 * Android's "uninstall but keep data" (`pm uninstall -k`), run through the archive helper
 * ([shell]). Reinstalling the same package later re-attaches the data, so restoring is just the
 * normal download-and-install; there is no privileged step.
 *
 * Every step decides whether the next one runs; see [archive]. Records are kept in [store].
 */
class ArchiveManager(
    private val scope: CoroutineScope,
    private val shell: PrivilegedShell,
    private val store: ArchiveStore,
    private val inventory: AppInventory,
    private val facts: AppFacts,
    private val notices: Notices,
    /** QuestShelf's own package, which is never archived. */
    private val ownPackage: String,
    /** The Android user QuestShelf runs as; commands act for this user only. */
    private val userId: Int,
    /** Reloads the installed-app list and the storage figures. */
    private val refresh: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ArchiveController {

    override val archived: StateFlow<List<ArchivedApp>> = store.records
        .map { list -> list.filter { it.finished } }
        .stateIn(scope, SharingStarted.Eagerly, store.records.value.filter { it.finished })

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    override val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    private val _progress = MutableStateFlow<Map<String, ArchiveProgress>>(emptyMap())
    override val progress: StateFlow<Map<String, ArchiveProgress>> = _progress.asStateFlow()

    /** Shows that the operation on [packageName] is at [step]. Only a report: it decides nothing. */
    private fun report(packageName: String, work: ArchiveWork, label: String, step: Int) {
        val of = if (work == ArchiveWork.Archiving) ARCHIVE_STEPS else DELETE_KEPT_STEPS
        _progress.update { it + (packageName to ArchiveProgress(work, label, step, of)) }
    }

    /** One archive operation at a time, and no record clean-up while one runs. */
    private val mutex = Mutex()

    override fun iconFile(packageName: String): File? =
        store.find(packageName)?.takeIf { it.hasIcon }?.let { store.iconFile(it.packageName) }?.takeIf { it.isFile }

    /**
     * Loads the records, settles any archive that stopped half way, then keeps watching for
     * archived apps that get installed again. Runs for as long as [scope] lives.
     */
    suspend fun start() {
        withContext(io) { store.load() }?.let(notices::show)
        reconcile()
        inventory.versions.collect { versions -> forgetReinstalled(versions) }
    }

    /**
     * After a restart: a record that was never finished means archiving stopped half way.
     * If the app is still installed it never happened (the record goes); if it is not, it did
     * (the record stays, marked as not checked). A finished record whose app is installed again
     * goes as well. Records whose state cannot be told are left for next time.
     */
    suspend fun reconcile() = mutex.withLock {
        for (record in store.records.value) {
            val installed = withContext(io) { facts.isInstalled(record.packageName) } ?: continue
            saving("Could not update the list of archived games") {
                withContext(io) {
                    when {
                        installed -> store.remove(record.packageName)
                        !record.finished -> store.put(record.copy(finished = true, keptConfirmed = false))
                        else -> Unit
                    }
                }
            }
        }
    }

    /**
     * A record of a reinstalled app could not be dropped, and the user was told; no drop has worked
     * since. Each scan tries again, but the same failure is told only once per streak (held under [mutex]).
     */
    private var forgetFailureTold = false

    /**
     * Removes the record of every archived app that [versions] shows as installed again. While the
     * list cannot be saved, every scan fails the same way: that is told once, and again only after a
     * drop has worked in between.
     */
    private suspend fun forgetReinstalled(versions: Map<String, Long>) {
        if (versions.isEmpty()) return
        mutex.withLock {
            for (record in store.records.value) {
                if (!record.finished || record.packageName !in versions) continue
                // The list can be a moment old; ask Android directly before dropping a record.
                if (withContext(io) { facts.isInstalled(record.packageName) } != true) continue
                try {
                    withContext(io) { store.remove(record.packageName) }
                    forgetFailureTold = false
                } catch (e: IOException) {
                    if (!forgetFailureTold) {
                        forgetFailureTold = true
                        notices.show("Could not update the list of archived games: ${e.message ?: "the file could not be written"}")
                    }
                }
            }
        }
    }

    /**
     * Archives [packageName]. In order, each step deciding whether the next runs:
     * 1. only an app in the user-installed list (never a system app, never QuestShelf);
     * 2. only with the helper connected;
     * 3. read its name, version and sizes, and save a copy of its icon (optional);
     * 4. save the record as unfinished before touching the app;
     * 5. `pm uninstall -k`; anything but a clear success drops the record;
     * 6. check that Android no longer lists it as installed but does list it with data kept,
     *    and whether `Android/data/<package>` is still there;
     * 7. only then delete `Android/obb/<package>` (it can be downloaded again);
     * 8. finish the record and refresh the lists.
     */
    override suspend fun archive(packageName: String): ArchiveResult = whileBusy(packageName) {
        val shownAs = inventory.apps.value.firstOrNull { it.packageName == packageName }?.label ?: packageName
        report(packageName, ArchiveWork.Archiving, shownAs, 1)
        mutex.withLock { archiveLocked(packageName) }
    }

    private suspend fun archiveLocked(packageName: String): ArchiveResult {
        // 1. Only apps the user installed.
        val listed = inventory.apps.value.firstOrNull { it.packageName == packageName }
        if (!PackageNames.isValid(packageName) || packageName == ownPackage || listed == null) {
            return ArchiveResult.Refused("QuestShelf can only archive games and apps that you installed.")
        }
        val name = listed.label

        // 2. The helper must be connected.
        report(packageName, ArchiveWork.Archiving, name, 2)
        if (shell.state.value != HelperState.Connected) return ArchiveResult.Refused(NEEDS_HELPER)

        // 3. What Android knows now; after the uninstall it forgets the name and icon.
        report(packageName, ArchiveWork.Archiving, name, 3)
        val details = withContext(io) { facts.details(packageName) }
            ?: return ArchiveResult.Refused("$name is not installed any more, so there is nothing to archive.")
        val iconTarget = store.iconFile(packageName)
        val iconSaved = iconTarget != null && withContext(io) {
            try {
                iconTarget.parentFile?.mkdirs()
                facts.saveIcon(packageName, iconTarget)
            } catch (e: CancellationException) {
                // A cancelled archive stops here; nothing has been touched yet.
                throw e
            } catch (e: Exception) {
                // The icon is only a picture for the list; archiving goes ahead without it.
                false
            }
        }
        val label = details.label.ifBlank { name }
        val dataPath = ShellCommand.path(SharedFolder.Data, packageName)
        val dataFolderBefore = try {
            checkOf(ShellAnswers.folderExists(shell.run(ShellCommand.folderExists(SharedFolder.Data, packageName)), dataPath))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ArchiveResult.Failed("Could not archive $label: ${e.message ?: "the helper did not answer"}. Nothing was changed.")
        }
        var record = ArchivedApp(
            packageName = packageName,
            label = label,
            versionCode = details.versionCode,
            versionName = details.versionName,
            archivedAt = clock(),
            freedBytes = details.appBytes,
            hasIcon = iconSaved,
            finished = false,
            dataFolderBefore = dataFolderBefore,
        )

        // 4. Leave a trace before touching the app.
        report(packageName, ArchiveWork.Archiving, label, 4)
        try {
            withContext(io) { store.put(record) }
        } catch (e: IOException) {
            return ArchiveResult.Failed("Could not archive $label: the list of archived games could not be saved (${e.message}). Nothing was changed.")
        }

        try {
            // 5. Uninstall, keeping the data.
            report(packageName, ArchiveWork.Archiving, label, 5)
            val uninstall = shell.run(ShellCommand.uninstallKeepingData(packageName, userId))
            if (!ShellAnswers.succeeded(uninstall)) {
                dropRecord(packageName)
                return ArchiveResult.Failed("Android did not archive $label: ${outputOf(uninstall)}. Nothing was changed.")
            }

            // 6. Check what Android did.
            report(packageName, ArchiveWork.Archiving, label, 6)
            val installed = ShellAnswers.listsPackage(shell.run(ShellCommand.listPackages(packageName, userId, false)), packageName)
            val kept = ShellAnswers.listsPackage(shell.run(ShellCommand.listPackages(packageName, userId, true)), packageName)
            val dataFolder = checkOf(
                ShellAnswers.folderExists(shell.run(ShellCommand.folderExists(SharedFolder.Data, packageName)), dataPath),
            )
            when {
                installed == true -> {
                    dropRecord(packageName)
                    refresh()
                    return ArchiveResult.Failed("Android reported $label as archived, but it is still installed. Nothing else was changed.")
                }
                kept == false -> {
                    dropRecord(packageName)
                    refresh()
                    return ArchiveResult.NotKept(
                        "$label was uninstalled, but the headset did not keep its data, so its saves on the headset are " +
                            "gone. QuestShelf did not delete anything else.",
                    )
                }
                installed == null || kept == null -> {
                    record = record.copy(finished = true, keptConfirmed = false, dataFolder = dataFolder)
                    saving("Could not save the archive record of $label") { withContext(io) { store.put(record) } }
                    refresh()
                    return ArchiveResult.Unverified("${removedUnconfirmedText(label)} Its game files were left in place.")
                }
            }

            // 7. Only now delete the large game files; they can be downloaded again.
            report(packageName, ArchiveWork.Archiving, label, 7)
            val obbRemoved = try {
                shell.run(ShellCommand.removeFolder(SharedFolder.Obb, packageName)).exitCode == 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not fatal: the files stay and the Storage page lists them as leftover game data.
                false
            }

            // 8. Finish.
            report(packageName, ArchiveWork.Archiving, label, 8)
            record = record.copy(
                finished = true,
                keptConfirmed = true,
                dataFolder = dataFolder,
                obbRemoved = obbRemoved,
                freedBytes = details.appBytes + if (obbRemoved) details.obbBytes else 0L,
            )
            saving("Could not save the archive record of $label") { withContext(io) { store.put(record) } }
            refresh()
            // What is reported follows what was checked (rule 10); the steps above are the same either way.
            val message = archivedResultText(record, gameFilesLeft = !obbRemoved && details.obbBytes != 0L)
            return if (dataFolderLost(record)) {
                ArchiveResult.ArchivedDataFolderGone(record, message)
            } else {
                ArchiveResult.Archived(record, message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The connection broke (or a file could not be written) part way: settle by what Android says now.
            val now = settle(record)
            refresh()
            return ArchiveResult.Failed("Archiving $label stopped part way (${e.message ?: "unknown problem"}). $now")
        }
    }

    /** After an archive stopped part way: what is true now, and the record made to match it. */
    private suspend fun settle(record: ArchivedApp): String {
        val label = record.label
        return when (withContext(io) { facts.isInstalled(record.packageName) }) {
            true -> {
                dropRecord(record.packageName)
                "$label is still installed; nothing was archived."
            }
            false -> {
                saving("Could not save the archive record of $label") {
                    withContext(io) { store.put(record.copy(finished = true, keptConfirmed = false)) }
                }
                removedUnconfirmedText(label)
            }
            null -> "QuestShelf could not tell whether $label is still installed; it checks again at the next start."
        }
    }

    /**
     * Deletes what archived [packageName] kept: full uninstall, then its `Android/obb` and
     * `Android/data` folders, then a check whether Android still lists it. If it does not, the
     * record goes; if it does, the record stays and says that Android still holds internal data.
     */
    override suspend fun deleteKeptData(packageName: String): ArchiveResult = whileBusy(packageName) {
        mutex.withLock { deleteKeptDataLocked(packageName) }
    }

    private suspend fun deleteKeptDataLocked(packageName: String): ArchiveResult {
        val record = store.find(packageName)?.takeIf { it.finished }
            ?: return ArchiveResult.Refused("This app is not archived, so there is no kept data to delete.")
        val label = record.label
        if (shell.state.value != HelperState.Connected) return ArchiveResult.Refused(NEEDS_HELPER)
        report(packageName, ArchiveWork.DeletingKept, label, 1)
        // A full uninstall of an app that is installed again would delete it and its saves.
        when (withContext(io) { facts.isInstalled(packageName) }) {
            false -> Unit
            true -> {
                saving("Could not update the list of archived games") { withContext(io) { store.remove(packageName) } }
                return ArchiveResult.Refused("$label is installed again, so there is no kept data to delete. Nothing was deleted.")
            }
            null -> return ArchiveResult.Refused("QuestShelf could not check whether $label is installed, so nothing was deleted. Try again.")
        }
        try {
            // The outcome of this one is not trusted on its own; the listing below says what happened.
            report(packageName, ArchiveWork.DeletingKept, label, 2)
            shell.run(ShellCommand.uninstallFully(packageName, userId))
            report(packageName, ArchiveWork.DeletingKept, label, 3)
            val obb = shell.run(ShellCommand.removeFolder(SharedFolder.Obb, packageName))
            val data = shell.run(ShellCommand.removeFolder(SharedFolder.Data, packageName))
            val failed = listOf(obb, data).firstOrNull { it.exitCode != 0 }
            if (failed != null) {
                refresh()
                return ArchiveResult.Failed("Some of the kept files of $label could not be deleted: ${outputOf(failed)}. Try again.")
            }
            report(packageName, ArchiveWork.DeletingKept, label, 4)
            val stillListed = ShellAnswers.listsPackage(shell.run(ShellCommand.listPackages(packageName, userId, true)), packageName)
            refresh()
            return when (stillListed) {
                false -> {
                    saving("Could not update the list of archived games") { withContext(io) { store.remove(packageName) } }
                    ArchiveResult.KeptDataDeleted("The kept data of $label is deleted.")
                }
                true -> {
                    saving("Could not save the archive record of $label") {
                        withContext(io) { store.put(record.copy(internalDataRemains = true, obbRemoved = true, dataFolder = Check.No)) }
                    }
                    ArchiveResult.KeptDataPartlyDeleted(
                        "The files of $label on shared storage are deleted, but Android still holds some of its data. " +
                            "To clear that too, reinstall $label and then uninstall it normally.",
                    )
                }
                null -> ArchiveResult.Failed(
                    "The files of $label on shared storage are deleted, but QuestShelf could not check whether Android " +
                        "still holds some of its data. Try again.",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            refresh()
            return ArchiveResult.Failed("Could not finish deleting the kept data of $label (${e.message ?: "unknown problem"}). Try again.")
        }
    }

    private suspend fun dropRecord(packageName: String) {
        saving("Could not update the list of archived games") { withContext(io) { store.remove(packageName) } }
    }

    /** Runs a record write; if it fails the user is told, and the caller carries on. */
    private suspend fun saving(failure: String, write: suspend () -> Unit) {
        try {
            write()
        } catch (e: IOException) {
            notices.show("$failure: ${e.message ?: "the file could not be written"}")
        }
    }

    private suspend fun <T> whileBusy(packageName: String, block: suspend () -> T): T {
        _busy.update { it + packageName }
        try {
            return block()
        } finally {
            _busy.update { it - packageName }
            _progress.update { it - packageName }
        }
    }

    private fun checkOf(answer: Boolean?): Check = when (answer) {
        true -> Check.Yes
        false -> Check.No
        null -> Check.Unknown
    }

    private fun outputOf(result: ShellResult): String =
        result.output.trim().lineSequence().firstOrNull { it.isNotBlank() }?.take(MAX_OUTPUT)
            ?: "it gave no reason (exit status ${result.exitCode})"

    companion object {
        const val NEEDS_HELPER =
            "Archiving needs the archive helper, and it is not connected. Set it up on the Settings page."
        private const val MAX_OUTPUT = 200
        const val ARCHIVE_STEPS = 8
        const val DELETE_KEPT_STEPS = 4
    }
}
