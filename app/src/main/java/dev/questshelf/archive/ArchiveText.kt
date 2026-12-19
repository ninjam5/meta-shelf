package dev.questshelf.archive

import dev.questshelf.data.Game
import dev.questshelf.util.formatBytes
import dev.questshelf.util.formatDate
import java.time.ZoneId

/*
 * How an archived app is described. A record stands in one of three ways ([archiveStanding]):
 * - kept: right after archiving, Android listed the package as uninstalled with its data kept
 *   (`keptConfirmed`), and nothing checked says otherwise;
 * - folder lost: Android listed its data as kept, but its `Android/data` folder was there before
 *   archiving and is gone now ([dataFolderLost]), so saves the game kept there may be lost;
 * - not confirmed: the checks could not be read, or the archive was settled after a crash.
 * Only a kept record may be described as having its saves kept; a folder-lost one states both facts;
 * an unconfirmed one says it was removed and that QuestShelf could not confirm its saves were kept.
 * Every screen and result message uses these functions, which word by the standing, never by
 * `keptConfirmed` alone. The stored record is not changed.
 */

/** How an archive record stands, for its wording and grouping. */
enum class ArchiveStanding { Kept, FolderLost, NotConfirmed }

/** [record]'s standing: see the comment above. */
fun archiveStanding(record: ArchivedApp): ArchiveStanding = when {
    !record.keptConfirmed -> ArchiveStanding.NotConfirmed
    dataFolderLost(record) -> ArchiveStanding.FolderLost
    else -> ArchiveStanding.Kept
}

/**
 * "Archived 19 Dec 2026  ·  freed about 4.1 GB" for a row in the archived list. A record whose saves
 * are not known to be kept says "Removed 19 Dec 2026", like the heading it is listed under.
 */
fun archivedSummary(record: ArchivedApp, zone: ZoneId = ZoneId.systemDefault()): String {
    val what = when (archiveStanding(record)) {
        ArchiveStanding.Kept -> "Archived "
        ArchiveStanding.FolderLost, ArchiveStanding.NotConfirmed -> "Removed "
    }
    return listOfNotNull(
        what + formatDate(record.archivedAt, zone),
        if (record.freedBytes > 0) "freed about ${formatBytes(record.freedBytes)}" else null,
    ).joinToString("  ·  ")
}

/**
 * What the user should know about an archived app beyond its date and size: the checks after
 * archiving that were not positive, and data Android still holds after "Delete kept data".
 * Empty when everything checked out.
 */
fun archivedNotes(record: ArchivedApp): List<String> = buildList {
    if (record.internalDataRemains) {
        add("Its files are deleted, but Android still holds some of its data. Reinstall it and uninstall it normally to clear that.")
        return@buildList
    }
    when (archiveStanding(record)) {
        ArchiveStanding.FolderLost -> add(
            "Android lists its data as kept, but its Android/data folder was gone after archiving (it was there " +
                "before), so saves the game kept there may be lost.",
        )
        ArchiveStanding.NotConfirmed -> {
            add("QuestShelf could not confirm that its saves were kept.")
            if (dataFolderLost(record)) {
                add("Its Android/data folder was gone after archiving, so saves the game kept there may be lost.")
            }
        }
        ArchiveStanding.Kept -> Unit
    }
    if (record.dataFolderBefore != Check.No && record.dataFolder == Check.Unknown) {
        add("QuestShelf could not check its Android/data folder after archiving.")
    }
}

/** One group of the archived list on the Storage page. */
data class ArchivedSection(val title: String, val intro: String, val records: List<ArchivedApp>)

/**
 * The Storage page's archived list: kept records first under "Archived, saves kept", then those
 * whose data folder went, then unconfirmed ones, each under its own heading ([archiveStanding]). A
 * group with no records is left out.
 */
fun archivedSections(records: List<ArchivedApp>): List<ArchivedSection> {
    val byStanding = records.groupBy { archiveStanding(it) }
    return ArchiveStanding.entries.mapNotNull { standing ->
        val group = byStanding[standing].orEmpty().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        when (standing) {
            ArchiveStanding.Kept -> ArchivedSection(
                title = KEPT_LABEL,
                intro = "These games were removed, but their saves are kept on the headset. Reinstalling the same or " +
                    "a newer version brings them back.",
                records = group,
            )
            ArchiveStanding.FolderLost -> ArchivedSection(
                title = FOLDER_LOST_LABEL,
                intro = "These games were removed. Android lists their data as kept, but their Android/data folder, " +
                    "which was there before archiving, is gone, so saves a game kept in that folder may be lost. " +
                    "Reinstalling the same or a newer version gives back what Android kept.",
                records = group,
            )
            ArchiveStanding.NotConfirmed -> ArchivedSection(
                title = NOT_CONFIRMED_LABEL,
                intro = "These games were removed, but QuestShelf could not confirm that their saves were kept. If " +
                    "they were, reinstalling the same or a newer version gives them back to the game.",
                records = group,
            )
        }
    }
}

/** The short status of an archived title on its Library card. */
fun archivedStatusLabel(record: ArchivedApp): String = when (archiveStanding(record)) {
    ArchiveStanding.Kept -> KEPT_LABEL
    ArchiveStanding.FolderLost -> FOLDER_LOST_LABEL
    ArchiveStanding.NotConfirmed -> NOT_CONFIRMED_LABEL
}

/** The archive fact on a title's detail page. */
fun archivedDetailLine(record: ArchivedApp): String = when (archiveStanding(record)) {
    ArchiveStanding.Kept -> "Archived build ${record.versionCode}, saves kept on the headset"
    ArchiveStanding.FolderLost ->
        "Build ${record.versionCode} was removed. Android lists its data as kept, but its Android/data folder is " +
            "gone, so some saves may be lost"
    ArchiveStanding.NotConfirmed ->
        "Build ${record.versionCode} was removed. QuestShelf could not confirm that its saves were kept"
}

/** Shown for an archived app that is not in the catalog. */
fun notInCatalogText(record: ArchivedApp): String = when (archiveStanding(record)) {
    ArchiveStanding.Kept -> NOT_IN_CATALOG_TEXT
    ArchiveStanding.FolderLost ->
        "Not in your library, so QuestShelf cannot reinstall it. Reinstalling it from wherever it came from gives " +
            "back what Android kept; saves that were in its Android/data folder may be lost."
    ArchiveStanding.NotConfirmed ->
        "Not in your library, so QuestShelf cannot reinstall it. If its saves were kept, reinstalling it from " +
            "wherever it came from gives them back to the game."
}

/** The outcome of an archive that removed [label] but could not be checked. */
fun removedUnconfirmedText(label: String): String =
    "$label was removed, but QuestShelf could not confirm that its saves were kept."

/**
 * True if the archive's own check found `Android/data/<package>` there before archiving and gone
 * after: saves a game kept in that folder may be lost, whatever else was confirmed.
 */
fun dataFolderLost(record: ArchivedApp): Boolean = record.dataFolderBefore == Check.Yes && record.dataFolder == Check.No

/**
 * The outcome of an archive that finished with Android listing [record]'s package as uninstalled
 * with its data kept. It says saves are kept only when nothing checked says otherwise: when its
 * `Android/data` folder was there before and is gone now ([dataFolderLost]), it says what was
 * checked and found instead. [gameFilesLeft]: its game data files could not be deleted.
 */
fun archivedResultText(record: ArchivedApp, gameFilesLeft: Boolean): String {
    val label = record.label
    val outcome = if (dataFolderLost(record)) {
        "$label was removed, and Android lists its data as kept. But its folder Android/data/${record.packageName}, " +
            "which was there before archiving, is not there now, so saves the game kept in that folder may be lost."
    } else {
        "$label is archived. Its saves are kept on the headset."
    }
    val freed = if (record.freedBytes > 0) " About ${formatBytes(record.freedBytes)} freed." else ""
    val files = if (gameFilesLeft) " Its game data files could not be deleted; they are listed under Leftover game data." else ""
    return outcome + freed + files
}

private const val KEPT_LABEL = "Archived, saves kept"
private const val FOLDER_LOST_LABEL = "Removed, some saves may be lost"
private const val NOT_CONFIRMED_LABEL = "Removed, saves not confirmed"

/** What the archived list can offer for bringing an app back. */
sealed interface RestoreOption {
    /** The catalog has this package at the same or a newer version (or does not say): install it. */
    data class Available(val game: Game) : RestoreOption

    /** The catalog only has an older version, which Android would refuse. */
    data class CatalogOlder(val game: Game, val catalogVersion: Long, val archivedVersion: Long) : RestoreOption

    /** Not in the catalog: QuestShelf cannot reinstall it. */
    data object NotInCatalog : RestoreOption
}

/** How [record] can be restored from [games] (the current catalog). */
fun restoreOption(record: ArchivedApp, games: List<Game>): RestoreOption {
    val candidates = games.filter { it.packageName == record.packageName }
    if (candidates.isEmpty()) return RestoreOption.NotInCatalog
    // A catalog may list the same package more than once; the newest version is the one to offer.
    val best = candidates.maxBy { it.versionCode }
    return if (best.versionCode in 1 until record.versionCode) {
        RestoreOption.CatalogOlder(best, best.versionCode, record.versionCode)
    } else {
        RestoreOption.Available(best)
    }
}

/**
 * Why [record] cannot be restored from the catalog: it only has [catalogVersion], older than the
 * archived build. A kept record speaks of its saves; a folder-lost one of what Android kept; an
 * unconfirmed one only of saves that may have been kept ([archiveStanding]).
 */
fun olderCatalogText(record: ArchivedApp, catalogVersion: Long): String = when (archiveStanding(record)) {
    ArchiveStanding.Kept ->
        "Your library has build $catalogVersion, older than the archived build ${record.versionCode}. Android only " +
            "brings saves back with the same or a newer version, so it cannot be restored from here yet."
    ArchiveStanding.FolderLost ->
        "Your library has build $catalogVersion, older than the archived build ${record.versionCode}. Android gives " +
            "back what it kept only with the same or a newer version, so it cannot be restored from here yet."
    ArchiveStanding.NotConfirmed ->
        "Your library has build $catalogVersion, older than the removed build ${record.versionCode}. If its saves " +
            "were kept, Android only gives them back with the same or a newer version, so it cannot be restored " +
            "from here yet."
}

/** Shown for an archived app that is not in the catalog and whose saves were confirmed kept. */
const val NOT_IN_CATALOG_TEXT =
    "Not in your library, so QuestShelf cannot reinstall it. Reinstalling it from wherever it came from brings the saves back."

/**
 * What a running archive or "Delete kept data" is doing, for the Storage page and the activity
 * indicator: "Archiving Echo Caverns: checking what Android kept (step 6 of 8)". Plain on purpose
 * (rule 10): it names each step, and promises nothing about saves.
 */
fun archiveProgressText(progress: ArchiveProgress): String {
    val what = when (progress.work) {
        ArchiveWork.Archiving -> when (progress.step) {
            1 -> "checking that it can be archived"
            2 -> "checking the helper connection"
            3 -> "reading its details"
            4 -> "noting it down before changing anything"
            5 -> "removing the app and asking Android to keep its data"
            6 -> "checking what Android kept"
            7 -> "deleting its large game files"
            else -> "writing down the result"
        }
        ArchiveWork.DeletingKept -> when (progress.step) {
            1 -> "checking that it is not installed again"
            2 -> "asking Android to remove it fully"
            3 -> "deleting its files on shared storage"
            else -> "checking what Android still holds"
        }
    }
    val doing = if (progress.work == ArchiveWork.Archiving) "Archiving" else "Deleting the kept data of"
    return "$doing ${progress.label}: $what (step ${progress.step} of ${progress.of})"
}

/**
 * How much of a running archive or "Delete kept data" is done, 0 to 1, for its bar: the steps
 * before the current one. "Step 1 of 8" has started, not finished, so its bar is empty.
 */
fun archiveProgressFraction(progress: ArchiveProgress): Float =
    if (progress.of > 0) ((progress.step - 1).toFloat() / progress.of).coerceIn(0f, 1f) else 0f
