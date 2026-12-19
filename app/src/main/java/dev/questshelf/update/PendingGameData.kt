package dev.questshelf.update

import dev.questshelf.util.SafePaths

/** What is known now about whether a package is installed, and at which version. */
sealed interface InstalledNow {
    /** Could not be told. */
    data object Unknown : InstalledNow

    data object NotInstalled : InstalledNow

    data class Version(val code: Long) : InstalledNow

    /** The installed version code, or null when not installed or not known. */
    val versionCode: Long? get() = (this as? Version)?.code
}

/**
 * What to do with the game data of abandoned unfinished updates ([PendingUpdate]), worked out by
 * [resolveAbandoned]. Pure; the task manager deletes [delete] (through `ObbInstaller.deleteFile`)
 * and then saves [applyTo] of the current record.
 */
data class PendingOutcome(
    /** File names to delete from `Android/obb/<package>`. */
    val delete: List<String>,
    /** Abandoned entries resolved now (deleted, adopted or let go); their pending entries are removed. */
    val resolved: List<PendingUpdate>,
    /** Files adopted as [InstallRecord.placed]: the package was installed or updated since they were placed. */
    val promoted: List<RecordedFile>,
    /** Abandoned entries kept as they are, because it could not be told safely what to do. */
    val kept: List<PendingUpdate>,
) {
    /**
     * [current] after this outcome, given the names in [delete] that could not be deleted: those
     * stay pending under their entry, so a later attempt can remove them.
     */
    fun applyTo(current: InstallRecord, notDeleted: Collection<String>): InstallRecord {
        val failed = notDeleted.map { it.lowercase() }.toSet()
        val stillPending = resolved.mapNotNull { item ->
            val left = item.files.filter { it.name.lowercase() in failed && it.name.lowercase() in deleteKeys }
            if (left.isEmpty()) null else item.copy(files = left)
        }
        val resolvedKeys = resolved.map { it.entry to it.folder }.toSet()
        val promotedNames = promoted.map { it.name.lowercase() }.toSet()
        return current.copy(
            placed = current.placed.filterNot { it.name.lowercase() in promotedNames } + promoted,
            pending = current.pending.filterNot { (it.entry to it.folder) in resolvedKeys } + stillPending,
        )
    }

    private val deleteKeys: Set<String> get() = delete.map { it.lowercase() }.toSet()

    val isEmpty: Boolean get() = resolved.isEmpty() && kept.isEmpty()
}

/**
 * Decides what happens to the game data of the pending updates in [record] that [abandoned]
 * selects (the user deleted the download or cancelled, or the catalog entry changed).
 *
 * The installed game's own data is never touched. A file is deleted only if all of these hold:
 * - the update never went in: the package is not installed at all, or the installed version is
 *   known from a successful scan of this run ([freshScan]), is still the one that was installed
 *   when the file was placed ([PendingUpdate.installedVersion]), and Android says it was last
 *   installed or updated ([installedUpdatedAt]) before the update's files were written (the
 *   earliest recorded modified time of the entry's files, which is no later than when they were
 *   placed). A version code alone cannot tell: an APK of the same version code may have gone in;
 * - the file is on disk with exactly the size and modified time recorded when it was placed (so it
 *   is that file, not one written since by the game or anything else);
 * - its name is a single plain file name and is not among the files the record says belong to the
 *   installed version ([InstallRecord.placed], [InstallRecord.checked]) or to another pending update.
 *
 * Otherwise:
 * - installed version not known ([InstalledNow.Unknown]), known only from asking Android about the
 *   one package ([freshScan] false), or the same version with no time from Android
 *   ([installedUpdatedAt] null) or no recorded time for the files: nothing is decided, the entry
 *   is [PendingOutcome.kept];
 * - the installed version changed since the files were placed, or the same version was installed
 *   or updated after they were written (the update went in after all, or something else was
 *   installed): nothing is deleted; files still as placed are adopted as [InstallRecord.placed],
 *   like any game data QuestShelf placed for an installed version;
 * - a file that is gone, changed, or has a name listed above: no longer tracked, left as it is.
 */
fun resolveAbandoned(
    record: InstallRecord,
    abandoned: (PendingUpdate) -> Boolean,
    installed: InstalledNow,
    freshScan: Boolean,
    disk: List<DiskFile>,
    installedUpdatedAt: Long?,
): PendingOutcome {
    val chosen = record.pending.filter(abandoned)
    val onDisk = disk.associateBy { it.name.lowercase() }
    fun asPlaced(file: RecordedFile): Boolean {
        val found = onDisk[file.name.lowercase()] ?: return false
        return file.modifiedAt != 0L && found.size == file.size && found.modifiedAt == file.modifiedAt
    }
    // Names the record ties to the installed version, or to updates that are not abandoned.
    val protectedNames = (record.placed + record.checked + record.pending.filterNot(abandoned).flatMap { it.files })
        .map { it.name.lowercase() }
        .toSet()

    val delete = mutableListOf<String>()
    val promoted = mutableListOf<RecordedFile>()
    val resolved = mutableListOf<PendingUpdate>()
    val kept = mutableListOf<PendingUpdate>()
    for (item in chosen) {
        val sameVersion = installed is InstalledNow.Version && installed.code == item.installedVersion
        // No later than the moment the files were placed (a move keeps the time they were written).
        val writtenAt = item.files.map { it.modifiedAt }.filter { it > 0 }.minOrNull()
        val installedSince = sameVersion && installedUpdatedAt != null && writtenAt != null && installedUpdatedAt >= writtenAt
        val wentIn = (installed is InstalledNow.Version && !sameVersion) || installedSince
        when {
            installed == InstalledNow.Unknown -> kept += item
            wentIn -> {
                promoted += item.files.filter { asPlaced(it) && it.name.lowercase() !in protectedNames }
                resolved += item
            }
            !freshScan -> kept += item
            // Same version, and Android did not say when it was installed: cannot tell. (Files with no
            // recorded time are never deleted anyway, below.)
            sameVersion && installedUpdatedAt == null && writtenAt != null -> kept += item
            else -> {
                val removable = item.files.filter {
                    SafePaths.isSingleSegment(it.name) && it.name.lowercase() !in protectedNames && asPlaced(it)
                }
                delete += removable.map { it.name }
                resolved += item
            }
        }
    }
    return PendingOutcome(
        delete = delete.distinctBy { it.lowercase() },
        resolved = resolved,
        promoted = promoted.distinctBy { it.name.lowercase() },
        kept = kept,
    )
}
