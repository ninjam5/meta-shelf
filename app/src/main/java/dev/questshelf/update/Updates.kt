package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.util.formatBytes
import dev.questshelf.util.formatWhen
import java.time.ZoneId

/**
 * The one rule for "an update is available": the package is installed, the catalog gives a version
 * code (0 means it does not, and cannot be compared), and the installed version is lower. Used by
 * the Updates page, its badge, the Library's Updates filter and the Update buttons.
 */
fun updateAvailable(catalogVersion: Long, installedVersion: Long?): Boolean =
    installedVersion != null && catalogVersion > 0 && installedVersion < catalogVersion

/**
 * The catalog games that are updates of something installed ([installed]: version code by
 * package). An archived game is not installed (Android does not list it), so it is restored,
 * never listed here. When the catalog has several entries for one package, only the newest
 * counts. Sorted by title.
 */
fun availableUpdates(games: List<Game>, installed: Map<String, Long>): List<Game> =
    games
        .filter { updateAvailable(it.versionCode, installed[it.packageName]) }
        .groupBy { it.packageName }
        .map { (_, entries) -> entries.maxBy { it.versionCode } }
        .sortedBy { it.title.lowercase() }

/** What "Update all" starts ([start]) and what it leaves out because it is known to fail ([blocked]). */
data class UpdateAllChoice(val start: List<Game>, val blocked: List<Game>)

/**
 * What "Update all" does with [items]: updates already running ([isBusy]) are left alone; those
 * already refused for exactly this catalog entry ([isBlocked]: the downloaded file cannot go over
 * the installed copy, so a retry fails the same way) are left out; the rest are started.
 */
fun updateAllChoice(items: List<AvailableUpdate>, isBusy: (Game) -> Boolean, isBlocked: (Game) -> Boolean): UpdateAllChoice {
    val (blocked, start) = items.map { it.game }.filterNot(isBusy).partition(isBlocked)
    return UpdateAllChoice(start = start, blocked = blocked)
}

/** What the user is told after "Update all" left [blocked] out; null when nothing was. Never suggests uninstalling. */
fun updateAllLeftOutText(blocked: List<Game>): String? {
    if (blocked.isEmpty()) return null
    val names = blocked.joinToString(", ") { it.title }
    return if (blocked.size == 1) {
        "1 update was left out: $names. It was already refused for this version, so it would only fail again. Its " +
            "row says why; press Check again there to try it anyway."
    } else {
        "${blocked.size} updates were left out: $names. They were already refused for these versions, so they would " +
            "only fail again. Each row says why; press Check again there to try one anyway."
    }
}

/** "Last checked ..." for the Updates page. */
fun lastCheckedText(lastCheckedAt: Long?, now: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    if (lastCheckedAt == null) "Not checked yet" else "Last checked ${formatWhen(lastCheckedAt, now, zone)}"

/** One installed game with a newer version in the catalog, and what updating it takes. */
data class AvailableUpdate(
    val game: Game,
    val installedVersionCode: Long,
    /** The installed copy's version name; blank if not known. */
    val installedVersionName: String,
    /** Worked out from what is on the headset now; files still to check are checked when the update starts. */
    val plan: UpdatePlan,
    /** The installed copy was installed by something other than QuestShelf (another app, or a PC). */
    val installedByAnotherApp: Boolean,
)

/** A newer catalog entry for an installed game that is not offered as an update, and why ([reason], ready to show). */
data class NotOfferedUpdate(val game: Game, val reason: String)

/** What the Updates page shows. */
data class UpdatesState(
    val items: List<AvailableUpdate> = emptyList(),
    /** A check (catalog load) is running. */
    val checking: Boolean = false,
    /** When the last successful check finished; null if never. */
    val lastCheckedAt: Long? = null,
    /** Why the last check failed, if it did. */
    val error: String? = null,
    /** Newer entries that are not offered (game data without an app file, for a game QuestShelf did not install). */
    val notOffered: List<NotOfferedUpdate> = emptyList(),
)

/** "Installed 1.0 (build 10)  ->  1.1 (build 11)", with whatever version names are known. */
fun versionLine(update: AvailableUpdate): String {
    fun version(name: String, code: Long) = if (name.isBlank()) "build $code" else "$name (build $code)"
    return "Installed ${version(update.installedVersionName, update.installedVersionCode)}  →  " +
        "New ${version(update.game.versionName, update.game.versionCode)}"
}

/**
 * The lines that say what an update downloads and what it skips, with sizes. The app file is
 * always downloaded in full; game data already in place is skipped. An update without an app file
 * (game data only) does not mention one.
 */
fun updateSizeLines(plan: UpdatePlan): List<String> {
    fun size(bytes: Long) = if (bytes >= 0) formatBytes(bytes) else "size not given"
    fun names(files: List<dev.questshelf.data.RemoteFile>) = files.joinToString(", ") { it.fileName }
    val lines = mutableListOf<String>()
    val dataDownloads = plan.download - plan.game.apks.toSet()
    lines += when {
        plan.game.apks.isNotEmpty() -> buildString {
            append("Downloads ${size(plan.downloadBytes)}: the app (${size(plan.apkBytes)}, always in full)")
            if (dataDownloads.isNotEmpty()) append(" and game data ${names(dataDownloads)} (${size(plan.dataDownloadBytes)})")
        }
        dataDownloads.isNotEmpty() -> "Downloads ${size(plan.dataDownloadBytes)}: game data ${names(dataDownloads)} (this update has no app file)"
        plan.toCheck.isNotEmpty() -> "Downloads nothing up front: this update has no app file"
        else -> "Downloads nothing: this update has no app file, and its game data is already on the headset"
    }
    if (plan.skipped.isNotEmpty()) {
        lines += "Skips ${size(plan.skippedBytes)} of unchanged game data: ${names(plan.skipped)}"
    }
    if (plan.toCheck.isNotEmpty()) {
        lines += "Checks ${names(plan.toCheck)} (${size(plan.toCheckBytes)}) on the headset first, and downloads it " +
            "only if it changed"
    }
    if (plan.superfluous.isNotEmpty()) {
        lines += "Removes old game data the new version no longer uses: ${plan.superfluous.joinToString(", ")}"
    }
    plan.freeSpaceNeeded(0)?.let { lines += "Needs about ${formatBytes(it)} of free space while it updates" }
    return lines
}

/**
 * The note for a game another app (or a PC) installed. Only an update that includes the app file
 * gets the publisher check; one with only game data is not offered for such a game at all
 * ([gameDataRefusal]).
 */
const val INSTALLED_ELSEWHERE_NOTE =
    "Installed by another app or from a PC. An update that includes the app file only works if that file has the " +
        "same publisher signature as the installed copy: QuestShelf checks it after the download, and Android checks " +
        "it again when it installs."

/** The short statement at the top of the Updates page of what an update does. Says what Android normally does; promises nothing. */
const val UPDATES_EXPLANATION =
    "An update downloads the app file in full; game data that has not changed is skipped. It is installed over the " +
        "game, which is how Android normally keeps a game's saves; QuestShelf does not make a copy of them. " +
        "Updating closes the game if it is running. If the new file is from a different publisher or is an older " +
        "version, Android refuses it and the installed game stays as it is."
