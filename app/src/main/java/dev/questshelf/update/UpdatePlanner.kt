package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.util.SafePaths
import java.math.BigInteger

/** A file directly inside `Android/obb/<package>`, as listed from disk. */
data class DiskFile(val name: String, val size: Long, val modifiedAt: Long)

/**
 * What installing [game]'s catalog entry really takes, worked out by [planUpdate].
 *
 * APKs are always downloaded in full (Android cannot install a difference). Game-data files that
 * are already in place are [skipped]; files that might be ([toCheck]) must be hashed first.
 */
data class UpdatePlan(
    val game: Game,
    /** The package is installed now, so this replaces an installed version. */
    val isUpdate: Boolean,
    /** Every APK, plus the game-data files that are not in place. */
    val download: List<RemoteFile>,
    /** Game-data files already in place with the right content. Not downloaded. */
    val skipped: List<RemoteFile>,
    /** Game-data files there with the right size whose checksum is not known yet: hash them, then plan again. */
    val toCheck: List<RemoteFile>,
    /** Game-data downloads with a name not in the folder yet: placed before the APK during an update. */
    val placeBeforeApk: List<RemoteFile>,
    /** Game-data downloads replacing a file of the same name (or every one, for a first install): placed after the APK. */
    val placeAfterApk: List<RemoteFile>,
    /**
     * Names in `Android/obb/<package>` that the new version no longer uses; removed at the very end.
     * Always empty when the installed version was not confirmed by a scan.
     */
    val superfluous: List<String>,
) {
    val apkBytes: Long get() = sizeOrUnknown(game.apks)

    /** Game-data bytes to download; -1 if a size is unknown. */
    val dataDownloadBytes: Long get() = sizeOrUnknown(download - game.apks.toSet())

    /** Everything to download; -1 if a size is unknown. */
    val downloadBytes: Long get() = sizeOrUnknown(download)

    val skippedBytes: Long get() = sizeOrUnknown(skipped)

    /** Bytes that may have to be downloaded as well, if the checked files turn out to differ; -1 if unknown. */
    val toCheckBytes: Long get() = sizeOrUnknown(toCheck)

    /**
     * Free space the whole job needs at its peak, given [alreadyDownloaded] bytes already in the
     * download folder: the rest of the download, a second copy of the APKs while the system
     * installs them, a working copy of the largest game-data file while it is swapped in (the move
     * into `Android/obb` may have to copy), and [STORAGE_RESERVE]. The old game data stays until
     * the new data is in place, so it frees nothing before the end. Files still [toCheck] count as
     * downloads. Null when a size is unknown.
     */
    fun freeSpaceNeeded(alreadyDownloaded: Long): Long? {
        val files = download + toCheck
        if (files.any { it.size <= 0 }) return null
        val data = files - game.apks.toSet()
        val workingCopy = data.maxOfOrNull { it.size } ?: 0L
        val remaining = (files.sumOf { it.size } - alreadyDownloaded).coerceAtLeast(0)
        return remaining + game.apks.sumOf { it.size } + workingCopy + STORAGE_RESERVE
    }

    companion object {
        const val STORAGE_RESERVE = 256L * 1024 * 1024

        private fun sizeOrUnknown(files: List<RemoteFile>): Long =
            if (files.any { it.size <= 0 }) -1L else files.sumOf { it.size }
    }
}

/**
 * Works out what installing [game] needs, given the installed version ([installedVersion], null if
 * not installed), QuestShelf's [record] of the package, and the files now in its `Android/obb`
 * folder ([obbFolder]). Pure.
 *
 * A game-data file is in place only if a file of that name is there with the catalog's size and,
 * when the catalog gives a checksum, that checksum is known to match: the record holds a hash for
 * this exact file (same name, size and modified time). With a checksum and no such hash it must be
 * checked first. Without a checksum, name and size decide; without a size or a checksum it is
 * downloaded again, since a file under a known name may be from any version.
 *
 * Superfluous files (only for an update) are only ever: files the record says QuestShelf placed that
 * the new entry no longer lists (and only if the new entry lists game data at all: an entry without
 * any may simply be incomplete), and expansion files (`main.<n>.<package>.obb`,
 * `patch.<n>.<package>.obb`) for this package when the new entry has the same kind with another
 * number. Nothing the new entry lists is ever chosen. Files placed for an unfinished update
 * ([InstallRecord.pending]) are never "placed" here; their recorded hashes only save hashing again.
 * And none at all unless the job installs the entry's APK ([installsApk]: the pre-install check
 * and Android's signature check then vouch that it is the same game) or QuestShelf itself installed
 * the version that is installed now ([installedByQuestShelf], with [otherInstaller]): an entry with
 * game data and no APK for a game installed some other way could otherwise delete that game's own data.
 *
 * [installsApk] is whether the job hands the entry's APK to Android. The job passes the value it
 * acts on, never one worked out again later; the default ([needsApkStep] now) is for pages that
 * only show a plan. [otherInstaller] is true when Android names an installer for the package that
 * is not QuestShelf ([installedByAnother]); [installedUpdatedAt] is when Android says the package was
 * last installed or updated (null if not known). The job always passes what Android says.
 *
 * [installedVersionConfirmed] is false when [installedVersion] does not come from a successful scan
 * of the installed apps (Android was asked about this one package instead): the order of an update
 * is kept, but nothing is chosen for removal on that information.
 */
fun planUpdate(
    game: Game,
    installedVersion: Long?,
    record: InstallRecord?,
    obbFolder: List<DiskFile>,
    installedVersionConfirmed: Boolean = true,
    installsApk: Boolean = needsApkStep(game, installedVersion),
    otherInstaller: Boolean = false,
    installedUpdatedAt: Long? = null,
): UpdatePlan {
    val isUpdate = installedVersion != null
    val disk = obbFolder.associateBy { it.name.lowercase() }
    val known = (record?.placed.orEmpty() + record?.checked.orEmpty() + record?.pending.orEmpty().flatMap { it.files })
        .groupBy { it.name.lowercase() }

    val skipped = mutableListOf<RemoteFile>()
    val toCheck = mutableListOf<RemoteFile>()
    val before = mutableListOf<RemoteFile>()
    val after = mutableListOf<RemoteFile>()
    for (obb in game.obbs) {
        val onDisk = disk[obb.fileName.lowercase()]
        when (inPlace(obb, onDisk, known[obb.fileName.lowercase()].orEmpty())) {
            InPlace.Yes -> skipped += obb
            InPlace.Check -> toCheck += obb
            InPlace.No -> if (isUpdate && onDisk == null) before += obb else after += obb
        }
    }

    return UpdatePlan(
        game = game,
        isUpdate = isUpdate,
        download = game.apks + before + after,
        skipped = skipped,
        toCheck = toCheck,
        placeBeforeApk = before,
        placeAfterApk = after,
        superfluous = if (
            isUpdate && installedVersionConfirmed &&
            (installsApk || installedByQuestShelf(record, installedVersion, otherInstaller, installedUpdatedAt))
        ) {
            superfluous(game, record, obbFolder)
        } else {
            emptyList()
        },
    )
}

/**
 * True if installing [game] hands its APK to Android: it has one, and that exact catalog version
 * is not the one installed ([installedVersion], null if not installed). Without a catalog version
 * code it cannot be told, so the APK is installed. The one rule for "the app step is needed".
 */
fun needsApkStep(game: Game, installedVersion: Long?): Boolean =
    game.apks.isNotEmpty() && !(game.versionCode > 0 && installedVersion == game.versionCode)

/**
 * True if Android names an installer of record for the package ([installer]) and it is not
 * QuestShelf ([ownPackage]): the copy installed now came from somewhere else, whatever QuestShelf's
 * record says. No installer named, or one that could not be read (null or blank), is not counted
 * as another: what a headset reports here has not been checked on a device, so it does not refuse.
 */
fun installedByAnother(installer: String?, ownPackage: String): Boolean =
    !installer.isNullOrBlank() && installer != ownPackage

/**
 * True if QuestShelf itself installed the version of the package that is installed now
 * ([installedVersion]): its [record] says it installed that version, Android does not name another
 * installer for it ([otherInstaller], see [installedByAnother]), and Android does not say it was
 * installed again after QuestShelf's install ([installedUpdatedAt], Android's last install or
 * update time, later than [InstallRecord.installedAt]). A reinstall of the same version from
 * elsewhere (a store names itself; adb or SideQuest name no installer but change the time) leaves
 * the record behind. A time not known on either side leaves the other checks to decide. Only then
 * is game data it placed known to belong to the installed game.
 */
fun installedByQuestShelf(record: InstallRecord?, installedVersion: Long?, otherInstaller: Boolean, installedUpdatedAt: Long?): Boolean {
    if (otherInstaller || installedVersion == null || record == null) return false
    if (record.versionCode <= 0 || record.versionCode != installedVersion) return false
    val installedAgain = record.installedAt > 0 && installedUpdatedAt != null && installedUpdatedAt > record.installedAt
    return !installedAgain
}

/**
 * The one rule for game data that goes onto the headset without an APK: why a job for [game] may
 * not place, replace or remove anything in `Android/obb/<package>`, or null if it may.
 *
 * A job that hands the entry's APK to Android ([installsApk]: the value the job acts on) is checked
 * by the pre-install check and by Android's signature check, so its data may go in. A job that does
 * not (the entry has no APK, or the APK step is skipped because that exact version is installed)
 * has nothing that checks the data belongs to the game on the headset, so its data goes only into
 * a game QuestShelf installed itself ([installedByQuestShelf]); otherwise it could replace or
 * delete another game's own files. An entry without game data has nothing to put there. Used by
 * the job and by the Updates list, so the two cannot disagree. Never suggests uninstalling.
 */
fun gameDataRefusal(
    game: Game,
    installedVersion: Long?,
    installsApk: Boolean,
    record: InstallRecord?,
    otherInstaller: Boolean,
    installedUpdatedAt: Long?,
): String? {
    if (installsApk || game.obbs.isEmpty() || installedByQuestShelf(record, installedVersion, otherInstaller, installedUpdatedAt)) return null
    return if (game.apks.isEmpty() || installedVersion == null) {
        dataOnlyRefusedText(game.title, installedVersion != null)
    } else {
        sameVersionDataRefusedText(game.title, installedVersion)
    }
}

/**
 * The reason [gameDataRefusal] gives for an entry with game data and no app file; its first
 * sentence says the whole of it (a notice may quote only that). [installed]: the game is on the
 * headset. Says only what is known: QuestShelf has no record that it installed the copy there now
 * (it may have, if its record could not be saved, or the game may have been installed again from
 * elsewhere since), never that it did not install it.
 */
fun dataOnlyRefusedText(title: String, installed: Boolean): String =
    "The library entry for $title has game data but no app file, and " +
        (if (installed) "QuestShelf has no record that it installed the $title that is on the headset now" else "$title is not installed") +
        ", so nothing was changed. QuestShelf puts game data without an app file only into a game it has a record of " +
        "installing itself: nothing else can check that the data belongs to the game on the headset, and it could " +
        "replace that game's own files. An entry that includes the app file can install or update it." +
        if (installed) " The installed game and its saves are untouched." else ""

/**
 * The reason [gameDataRefusal] gives when the entry's app file is the build already installed
 * ([installedVersion]), which QuestShelf has no record of installing, so the app is not installed
 * again and its game data has nothing to check it by. The first sentence says the whole of it.
 */
fun sameVersionDataRefusedText(title: String, installedVersion: Long): String =
    "$title build $installedVersion is already installed, and QuestShelf has no record that it installed that build, " +
        "so nothing was changed. The library entry's app file is that same build, so it is not installed again, and " +
        "QuestShelf puts game data without installing the app only into a game it has a record of installing itself: " +
        "nothing else can check that the data belongs to the game on the headset, and it could replace that game's " +
        "own files. The installed game and its saves are untouched."

private enum class InPlace { Yes, No, Check }

private fun inPlace(obb: RemoteFile, onDisk: DiskFile?, known: List<RecordedFile>): InPlace {
    if (onDisk == null) return InPlace.No
    if (obb.size > 0 && onDisk.size != obb.size) return InPlace.No
    val wanted = normalizeSha256(obb.sha256)
        // No checksum: name and size are all there is to go by, and without a size not even that.
        ?: return if (obb.size > 0) InPlace.Yes else InPlace.No
    val hash = known.firstOrNull {
        it.sha256 != null && it.size == onDisk.size && (it.modifiedAt == 0L || it.modifiedAt == onDisk.modifiedAt)
    }?.sha256 ?: return InPlace.Check
    return if (normalizeSha256(hash) == wanted) InPlace.Yes else InPlace.No
}

private fun superfluous(game: Game, record: InstallRecord?, obbFolder: List<DiskFile>): List<String> {
    val listed = game.obbs.map { it.fileName.lowercase() }.toSet()
    val placed = if (game.obbs.isEmpty()) emptySet() else record?.placed.orEmpty().map { it.name.lowercase() }.toSet()
    val newExpansions = game.obbs.mapNotNull { ExpansionName.parse(it.fileName, game.packageName) }
    return obbFolder
        .map { it.name }
        .filter { name ->
            val key = name.lowercase()
            if (key in listed || !SafePaths.isSingleSegment(name)) return@filter false
            if (key in placed) return@filter true
            val old = ExpansionName.parse(name, game.packageName) ?: return@filter false
            newExpansions.any { it.kind == old.kind && it.number != old.number }
        }
        .distinct()
        .sorted()
}

/** Android's expansion-file name, `main.<number>.<package>.obb` or `patch.<number>.<package>.obb`, exactly. */
internal data class ExpansionName(val kind: String, val number: BigInteger) {
    companion object {
        private val PATTERN = Regex("^(main|patch)\\.([0-9]{1,18})\\.(.+)\\.obb$")

        /** The kind and number of [name] if it is an expansion file of [packageName]; null for anything else. */
        fun parse(name: String, packageName: String): ExpansionName? {
            val match = PATTERN.matchEntire(name) ?: return null
            if (match.groupValues[3] != packageName) return null
            return ExpansionName(match.groupValues[1], BigInteger(match.groupValues[2]))
        }
    }
}
