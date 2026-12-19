package dev.questshelf.install

import dev.questshelf.data.PackageNames
import dev.questshelf.util.UnreadableCopies
import dev.questshelf.util.formatWhen
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZoneId

/** One user-installed app in the ledger of what is on the headset. */
@Serializable
data class LedgerEntry(
    val packageName: String,
    val label: String,
    val versionCode: Long,
    val versionName: String = "",
    /** The app that installed it, as Android reports it; null if Android names none. */
    val installer: String? = null,
    /** When QuestShelf first saw it installed (ms since 1970). */
    val firstSeenAt: Long,
    /** When QuestShelf saw its version code change, or first saw it (ms since 1970). */
    val versionChangedAt: Long,
)

/** One user-installed app as a scan found it. */
data class ScannedApp(
    val packageName: String,
    val label: String,
    val versionCode: Long,
    val versionName: String,
    val installer: String?,
)

/**
 * A successful scan of the package manager: [all] is every installed package (system ones too)
 * with its version code; [userApps] the apps the user installed (system apps and QuestShelf left out).
 */
data class ScanResult(val all: Map<String, Long>, val userApps: List<ScannedApp>)

/** Where the list on screen comes from. */
enum class LedgerSource {
    /** No saved list and no scan yet. */
    None,

    /** The list saved by an earlier run; not scanned again yet. */
    Saved,

    /** The latest scan of this run succeeded. */
    Fresh,

    /** The latest scan failed; the list is the last good one. */
    ScanFailed,
}

/**
 * The ledger as the screens show it. For display only: whether something is installed, for any
 * decision that installs or deletes, comes from [installedForDecisions].
 */
data class InstalledLedger(
    val entries: List<LedgerEntry> = emptyList(),
    /** When the list was last scanned successfully (this run or an earlier one); null if never. */
    val scannedAt: Long? = null,
    val source: LedgerSource = LedgerSource.None,
    /** A scan is running now. */
    val scanning: Boolean = false,
    /** Why the latest scan failed, when [source] is [LedgerSource.ScanFailed]. */
    val error: String? = null,
) {
    /** Version code of each listed app, for display (statuses, the Updates list). */
    val versions: Map<String, Long> get() = entries.associate { it.packageName to it.versionCode }
}

/**
 * The one rule for what decisions may rest on (deleting leftover game data, the updater's "is it
 * installed, which version", removing old game data, archive's checks): only a successful scan of
 * this run that is still the latest result. A saved ledger from an earlier run, a list whose latest
 * scan failed, or no scan at all give null, which every such decision treats as "not loaded yet".
 */
fun installedForDecisions(source: LedgerSource, latestScan: ScanResult?): ScanResult? =
    if (source == LedgerSource.Fresh) latestScan else null

/**
 * Why an action that changes something on a row of the installed-apps list ([action], read
 * mid-sentence: "archive Echo Caverns", "uninstall these apps") cannot be taken now, or null if it
 * can. The rows come from the ledger, which may be the saved list or the last good one; the code
 * that acts only trusts a successful scan of this run ([installedForDecisions]) and would refuse
 * for a reason that has nothing to do with the row. So until there is one, the user is told
 * plainly: the check is still running, or it failed (why, and how to check again).
 */
fun listNotCheckedProblem(ledger: InstalledLedger, action: String): String? = when (ledger.source) {
    LedgerSource.Fresh -> null
    LedgerSource.None, LedgerSource.Saved ->
        "QuestShelf is still checking which apps are installed, so it cannot $action yet. Try again in a moment."
    LedgerSource.ScanFailed ->
        "QuestShelf could not check which apps are installed (${ledger.error ?: "unknown reason"}), so it will not " +
            "$action based on the list shown. Press the refresh button at the top of the Storage page to check " +
            "again, then try once more."
}

/** What a scan changed in the ledger. */
data class LedgerChange(
    val entries: List<LedgerEntry>,
    val added: List<String>,
    val updated: List<String>,
    val removed: List<String>,
)

/**
 * Compares a successful scan with the ledger: new apps are added (first seen [now]), a changed
 * version code is recorded with the time, apps no longer installed are removed (an archived app
 * is gone from here; the archive records keep it). Names and installers are taken from the scan.
 * Sorted by label.
 */
fun mergeScan(ledger: List<LedgerEntry>, scan: List<ScannedApp>, now: Long): LedgerChange {
    val known = ledger.associateBy { it.packageName }
    val added = mutableListOf<String>()
    val updated = mutableListOf<String>()
    val entries = scan.distinctBy { it.packageName }.map { app ->
        val old = known[app.packageName]
        when {
            old == null -> {
                added += app.packageName
                LedgerEntry(app.packageName, app.label, app.versionCode, app.versionName, app.installer, now, now)
            }
            old.versionCode != app.versionCode -> {
                updated += app.packageName
                old.copy(
                    label = app.label,
                    versionCode = app.versionCode,
                    versionName = app.versionName,
                    installer = app.installer,
                    versionChangedAt = now,
                )
            }
            else -> old.copy(label = app.label, versionName = app.versionName, installer = app.installer)
        }
    }
    val present = scan.map { it.packageName }.toSet()
    val removed = ledger.map { it.packageName }.filter { it !in present }
    return LedgerChange(entries.sortedBy { it.label.lowercase() }, added, updated, removed)
}

/**
 * The line on the Storage and Updates pages that says where the list of installed apps comes from
 * and when it was scanned. [isProblem] is true when the latest scan failed.
 */
data class ScanStatus(val text: String, val isProblem: Boolean)

fun scanStatus(ledger: InstalledLedger, now: Long, zone: ZoneId = ZoneId.systemDefault()): ScanStatus {
    val at = ledger.scannedAt?.let { formatWhen(it, now, zone) }
    return when (ledger.source) {
        LedgerSource.None -> ScanStatus("Looking for installed apps…", false)
        LedgerSource.Saved -> ScanStatus(
            if (at != null) "Installed apps: the saved list from $at, scanning again…"
            else "Installed apps: the saved list, scanning again…",
            false,
        )
        LedgerSource.Fresh -> ScanStatus(
            if (ledger.scanning) "Installed apps scanned $at, scanning again…" else "Installed apps scanned $at",
            false,
        )
        LedgerSource.ScanFailed -> ScanStatus(
            "Could not scan the installed apps (${ledger.error ?: "unknown reason"}). Showing the list " +
                (if (at != null) "from $at" else "saved earlier") + "; nothing is deleted or installed based on it.",
            true,
        )
    }
}

/** How often the installed apps are scanned again, and the catalog checked again, while the app is open. */
const val REFRESH_INTERVAL_MS = 3L * 60 * 60 * 1000

/**
 * True if a refresh is due: nothing is running and the last success ([lastSuccessAt], null if
 * never) is more than [REFRESH_INTERVAL_MS] before [now].
 */
fun refreshDue(lastSuccessAt: Long?, now: Long, running: Boolean): Boolean =
    !running && (lastSuccessAt == null || now - lastSuccessAt > REFRESH_INTERVAL_MS)

@Serializable
private data class LedgerFile(val version: Int = 1, val scannedAt: Long? = null, val entries: List<LedgerEntry> = emptyList())

/**
 * Keeps the ledger in one JSON file in the app's private storage. A missing file is an empty
 * ledger. A damaged file is moved aside (a new copy `<name>.unreadable`, `-2`, ...,
 * [UnreadableCopies]); entries with an invalid
 * package name are dropped (the original kept aside as a copy). Either is reported once through
 * [report]. A file that could not be kept as it should be (a read error, a damaged file that could
 * not be moved aside, or dropped entries of which no copy could be written) is moved aside by the
 * next save instead of being replaced; if that fails the save fails and the file stays as it is.
 * A save failure is thrown once per streak (see [save]). Every save rewrites the file under a
 * temporary name and moves it over the old one.
 *
 * Plain blocking file work: call it from an IO thread.
 */
class InstalledLedgerStore(
    private val file: File,
    private val report: (String) -> Unit,
    /** Reads the whole file; throws an [IOException] if it cannot. Replaced in tests. */
    private val read: (File) -> String = { it.readText() },
) {

    /**
     * The file on disk could not be read at [load] (a read error, a damaged file that could not be
     * moved aside, or dropped entries of which no copy could be written). The next [save] then moves
     * it aside first instead of replacing it: the scan that follows rebuilds the list, but what the
     * old file held (first-seen dates) is not destroyed.
     */
    private var keepBeforeSaving = false

    /** The saved entries and when they were scanned. */
    @Synchronized
    fun load(): Pair<List<LedgerEntry>, Long?> {
        keepBeforeSaving = false
        if (!file.exists()) return emptyList<LedgerEntry>() to null
        return try {
            val text = read(file)
            val parsed = JSON.decodeFromString(LedgerFile.serializer(), text)
            val valid = parsed.entries.filter { PackageNames.isValid(it.packageName) }.distinctBy { it.packageName }
            if (valid.size != parsed.entries.size) reportDropped(text, valid, parsed.scannedAt)
            valid to parsed.scannedAt
        } catch (e: IOException) {
            // Not a damaged file: it may be whole. The next save moves it aside as a copy first, or does not replace it.
            keepBeforeSaving = true
            report(READ_FAILED)
            emptyList<LedgerEntry>() to null
        } catch (e: SerializationException) {
            setAside()
            emptyList<LedgerEntry>() to null
        } catch (e: IllegalArgumentException) {
            setAside()
            emptyList<LedgerEntry>() to null
        }
    }

    /**
     * A save failed and that failure was thrown to the caller, who told the user; no save has
     * worked since. Every scan saves, so without this a lasting problem (a file that cannot be kept
     * aside, a full disk) would be told again at every scan.
     */
    private var failureThrown = false

    /**
     * Saves the list. Fails if it cannot, or if a file that could not be read (or held entries that
     * were left out and could not be copied) cannot be kept aside first; such a file is never
     * replaced. The first failure of a streak is thrown, so the caller tells the user. A failure
     * that repeats before a save has worked again saves nothing and returns without throwing: the
     * user was told already, and the list in memory stays right; only the copy for the next start is
     * missing, as the first message said. After a save works, the next failure is thrown again.
     */
    @Synchronized
    @Throws(IOException::class)
    fun save(entries: List<LedgerEntry>, scannedAt: Long?) {
        try {
            write(entries, scannedAt)
        } catch (e: IOException) {
            if (failureThrown) return
            failureThrown = true
            throw e
        }
        failureThrown = false
    }

    private fun write(entries: List<LedgerEntry>, scannedAt: Long?) {
        if (keepBeforeSaving && file.exists()) {
            try {
                UnreadableCopies.moveAside(file)
            } catch (e: IOException) {
                throw IOException("the saved list could not be read or kept aside, so it was not replaced")
            }
        }
        keepBeforeSaving = false
        val dir = file.parentFile
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) throw IOException("could not create the folder for the list of installed apps")
        val temp = File(dir, file.name + ".tmp")
        temp.writeText(JSON.encodeToString(LedgerFile.serializer(), LedgerFile(scannedAt = scannedAt, entries = entries)))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun setAside() {
        val aside = try {
            UnreadableCopies.moveAside(file)
        } catch (e: IOException) {
            // The file stays where it is and the next save tries again to keep it aside before replacing it.
            keepBeforeSaving = true
            null
        }
        report(if (aside != null) "$UNREADABLE A copy was kept as ${aside.name}." else UNREADABLE)
    }

    /**
     * Some entries were left out (their package name fails validation). The file may be replaced
     * only once its original ([original]) is kept aside as a copy. If no copy can be written (every
     * copy name taken, no space, a write error), the next [save] first tries to move the file aside
     * and, if that fails too, does not replace it.
     */
    private fun reportDropped(original: String, valid: List<LedgerEntry>, scannedAt: Long?) {
        val what = "Some entries in the saved list of installed apps could not be read and were left out."
        val aside = try {
            UnreadableCopies.writeCopy(file, original)
        } catch (e: IOException) {
            keepBeforeSaving = true
            report("$what $NO_COPY")
            return
        }
        try {
            write(valid, scannedAt)
        } catch (e: IOException) {
            // The copy is kept; the file still holds the left-out entries and the next scan saves over it.
        }
        report("$what A copy of the list was kept as ${aside.name}.")
    }

    private companion object {
        val JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
        const val UNREADABLE =
            "The saved list of installed apps could not be read. It is rebuilt by scanning the headset."
        const val READ_FAILED =
            "The saved list of installed apps could not be read. It is rebuilt by scanning the headset; the file " +
                "that could not be read is moved aside as a copy first, and is not replaced if that cannot be done."
        const val NO_COPY =
            "No copy of the list could be kept, so it is not replaced until it can be moved aside first; the list " +
                "is rebuilt by scanning the headset."
    }
}
