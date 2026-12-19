package dev.questshelf.update

import dev.questshelf.data.PackageNames
import dev.questshelf.util.UnreadableCopies
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One game-data file in `Android/obb/<package>`, as QuestShelf last saw it. */
@Serializable
data class RecordedFile(
    val name: String,
    val size: Long,
    /** Lower-case hex SHA-256 known for this exact file, or null if it is not known. */
    val sha256: String? = null,
    /** The file's last-modified time when it was recorded; 0 if not known. A different time means another file. */
    val modifiedAt: Long = 0,
)

/**
 * What QuestShelf knows about one package's installed files.
 *
 * [versionCode] is the version QuestShelf last installed (0 if it never installed this package,
 * only checked its game data). [placed] are game-data files QuestShelf itself put in
 * `Android/obb/<package>` for an installed version; only these, and expansion files replaced by a
 * newer number, may ever be removed by an update. [checked] are files QuestShelf found already
 * there and hashed, so they are not hashed again. [pending] are files placed for updates that
 * have not finished; they are not the installed version's (see [PendingUpdate]). [installedAt] is
 * when Android says it installed QuestShelf's install of [versionCode] (its `lastUpdateTime`, read
 * after Android accepted the APK); 0 if not known (an older record, or Android did not say). A
 * later install time means the package was installed again since, by something else.
 */
@Serializable
data class InstallRecord(
    val packageName: String,
    val versionCode: Long = 0,
    val placed: List<RecordedFile> = emptyList(),
    val checked: List<RecordedFile> = emptyList(),
    val pending: List<PendingUpdate> = emptyList(),
    val installedAt: Long = 0,
)

/**
 * Game data an update placed in `Android/obb/<package>` before handing its APK to the system
 * (new-named files only), while that update has not finished. When it finishes, the files become
 * [InstallRecord.placed]; when it is abandoned they are removed (`resolveAbandoned`).
 */
@Serializable
data class PendingUpdate(
    /** The catalog entry the files were placed for. */
    val entry: FolderRecord,
    /** That entry's download folder (`Game.safeId`). */
    val folder: String,
    /**
     * The version that was installed when the files were placed. No file of these names was there
     * then, so that version runs without them.
     */
    val installedVersion: Long,
    /** The files as placed: name, size, known checksum and modified time. */
    val files: List<RecordedFile> = emptyList(),
)

@Serializable
private data class InstallRecordFile(val version: Int = 1, val records: List<InstallRecord> = emptyList())

/**
 * Keeps the [InstallRecord]s in one JSON file in the app's private storage. Read on first use; a
 * missing file is an empty list. A damaged file is moved aside (to a new copy
 * `<name>.unreadable`, `-2`, ..., [UnreadableCopies]) and the list starts empty; records with an
 * invalid package name are dropped (the original kept aside as a copy, the list saved without
 * them). A file that exists but cannot be read (a read error, or a damaged file that cannot be moved
 * aside) is never saved over: the list looks empty, every change throws, and the next call reads it
 * again. The same holds for a file with dropped records whose copy cannot be written, except that
 * the records that could be read are there to read. Each problem is reported once through [report]
 * (again only after a read has worked in between). Every change
 * rewrites the file under a temporary name and moves it over the old one.
 *
 * Plain blocking file work: call it from an IO thread.
 */
class InstallRecordStore(
    private val file: File,
    private val report: (String) -> Unit,
    /** Reads the whole file; throws an [IOException] if it cannot. Replaced in tests. */
    private val read: (File) -> String = { it.readText() },
) {
    private val _records = MutableStateFlow<Map<String, InstallRecord>>(emptyMap())

    /** Every record by package name. Empty until the file was first read (any call below reads it). */
    val records: StateFlow<Map<String, InstallRecord>> = _records.asStateFlow()

    /**
     * Whether [_records] holds what is in [file] and the file may be saved over. False before the
     * first read, while the file exists but could not be read (or was damaged and could not be set
     * aside), and while it holds left-out records of which no copy could be kept: then nothing is
     * saved, because a save would replace what is in it for good.
     */
    private var loaded = false

    /** A failed read was told to the user already; told again only after a read has worked in between. */
    private var failureReported = false

    /**
     * Counts every write of a record and every time the list is taken from the file, so
     * [forgetUninstalled] can tell whether a record was written after it looked at it. Compared by
     * count, not by content or object: a record written again with the same content is still a new
     * write (and the [records] flow keeps the old map when the new one is equal).
     */
    private var changes = 0L

    /** The [changes] count when the list was last taken from the file. */
    private var readAt = 0L

    /** The [changes] count of each package's last write since then; a package not in here dates from [readAt]. */
    private val writtenAt = HashMap<String, Long>()

    private fun stampOf(packageName: String): Long = writtenAt[packageName] ?: readAt

    private fun markWritten(packageName: String) {
        writtenAt[packageName] = ++changes
    }

    /** Replaces the list with what the file holds (or an empty one); every earlier look is out of date. */
    private fun takeFromFile(records: Map<String, InstallRecord>) {
        _records.value = records
        readAt = ++changes
        writtenAt.clear()
    }

    @Synchronized
    fun all(): Map<String, InstallRecord> {
        ensureLoaded()
        return _records.value
    }

    @Synchronized
    fun find(packageName: String): InstallRecord? {
        ensureLoaded()
        return _records.value[packageName]
    }

    /**
     * Replaces the record of [record]'s package and saves. Throws if it cannot be saved (the list in
     * memory is unchanged then), including while the file on disk cannot be read.
     */
    @Synchronized
    @Throws(IOException::class)
    fun put(record: InstallRecord) {
        ensureWritable()
        if (!PackageNames.isValid(record.packageName)) throw IOException("\"${record.packageName}\" is not a package name")
        save(_records.value + (record.packageName to record))
        markWritten(record.packageName)
    }

    /** Changes the record of [packageName] (an empty one if there is none) and saves. */
    @Synchronized
    @Throws(IOException::class)
    fun update(packageName: String, change: (InstallRecord) -> InstallRecord) {
        ensureWritable()
        put(change(_records.value[packageName] ?: InstallRecord(packageName)))
    }

    @Synchronized
    @Throws(IOException::class)
    fun remove(packageName: String) {
        ensureWritable()
        if (packageName !in _records.value) return
        save(_records.value - packageName)
        markWritten(packageName)
    }

    /**
     * Drops the records of installs whose package is gone: not in [installed] (skipped while that
     * list is empty, which means not loaded yet) and [isInstalled] confirms it (null, "cannot
     * tell", keeps the record). Records of packages QuestShelf never installed ([InstallRecord.versionCode]
     * 0, only checked files) stay: they describe files, not an install.
     *
     * Android is asked without holding the store, because that can be slow and a job may save a
     * record meanwhile (a reinstall placing game data). So a record is forgotten only if it is still
     * the very record that was looked at when Android was asked: nothing was written for its package
     * since, and the list was not read from the file again. One written after the question, even with
     * the same content, is kept and looked at again next time.
     */
    @Throws(IOException::class)
    fun forgetUninstalled(installed: Map<String, Long>, isInstalled: (String) -> Boolean?) {
        if (installed.isEmpty()) return
        val looked = synchronized(this) {
            all().values
                .filter { it.versionCode > 0 && it.packageName !in installed }
                .map { it.packageName to stampOf(it.packageName) }
        }
        val gone = looked.filter { (packageName, _) -> isInstalled(packageName) == false }
        for ((packageName, stamp) in gone) removeIfUnchanged(packageName, stamp)
    }

    /** Removes the record of [packageName] only if nothing was written for it since [stamp] was taken. */
    @Synchronized
    private fun removeIfUnchanged(packageName: String, stamp: Long) {
        ensureWritable()
        if (packageName !in _records.value || stampOf(packageName) != stamp) return
        save(_records.value - packageName)
        markWritten(packageName)
    }

    /**
     * Reads the file unless that was done. A read that fails is tried again at the next call, so a
     * passing problem does not hide the records for the rest of the run; it is reported once.
     */
    private fun ensureLoaded() {
        if (loaded) return
        val message = load()
        if (loaded) {
            failureReported = false
            message?.let(report)
        } else if (!failureReported) {
            failureReported = true
            message?.let(report)
        }
    }

    /**
     * Reads the file if needed; throws if it still cannot be read, or still holds left-out records
     * that could not be kept aside, so it is never saved over.
     */
    private fun ensureWritable() {
        ensureLoaded()
        if (!loaded) throw IOException(NOT_CHANGED)
    }

    /**
     * Reads the file and sets [loaded] if [_records] now matches it and it may be saved over.
     * Returns a message for the user if something could not be read.
     */
    private fun load(): String? {
        if (!file.exists()) {
            takeFromFile(emptyMap())
            loaded = true
            return null
        }
        return try {
            val text = read(file)
            val parsed = JSON.decodeFromString(InstallRecordFile.serializer(), text)
            // Package names become folder names in Android/obb; a file changed on disk must not smuggle a path in.
            val valid = parsed.records.filter { PackageNames.isValid(it.packageName) }
            takeFromFile(valid.associateBy { it.packageName })
            val dropped = parsed.records.size - valid.size
            if (dropped == 0) {
                loaded = true
                null
            } else {
                reportDropped(text)
            }
        } catch (e: IOException) {
            // Not a damaged file: it may be whole and readable next time. It is left as it is.
            READ_FAILED
        } catch (e: SerializationException) {
            setAside()
        } catch (e: IllegalArgumentException) {
            setAside()
        }
    }

    /** Moves a damaged file aside; the list then starts empty. If it cannot be moved, it is left alone and not saved over. */
    private fun setAside(): String = try {
        val aside = UnreadableCopies.moveAside(file)
        takeFromFile(emptyMap())
        loaded = true
        "$UNREADABLE A copy was kept as ${aside.name}."
    } catch (e: IOException) {
        // The file stays where it is and nothing is saved over it; the next start reads it again and says so again.
        READ_FAILED
    }

    /**
     * Some records were left out (their package name fails validation). The file may be saved over
     * only once its original ([original]) is kept aside as a copy; then [loaded] is set and the list
     * is saved without them, so the next start has nothing to say. If no copy can be written (every
     * copy name taken, no space, a write error), [loaded] stays false: the records that could be read
     * are there to read, but every change throws and the file is left exactly as it is. The next look
     * reads it again and tries the copy again; the user is told once until that works.
     */
    private fun reportDropped(original: String): String {
        val aside = try {
            UnreadableCopies.writeCopy(file, original)
        } catch (e: IOException) {
            return "$DROPPED $NO_COPY"
        }
        loaded = true
        try {
            save(_records.value)
        } catch (e: IOException) {
            // The copy is kept and the list in memory is right; the file still holds the left-out
            // records, so the next start keeps another copy and says so again.
        }
        return "$DROPPED A copy of the list was kept as ${aside.name}."
    }

    private fun save(next: Map<String, InstallRecord>) {
        val dir = file.parentFile
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) {
            throw IOException("could not create the folder for QuestShelf's list of installed game files")
        }
        val temp = File(dir, file.name + ".tmp")
        temp.writeText(JSON.encodeToString(InstallRecordFile.serializer(), InstallRecordFile(records = next.values.toList())))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        _records.value = next
    }

    private companion object {
        val JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
        const val UNREADABLE =
            "QuestShelf's list of installed game files could not be read, so it starts empty. The next update " +
                "of each game may check its game data again before skipping it."
        const val READ_FAILED =
            "QuestShelf's list of installed game files could not be read. It was left as it is and is read again " +
                "when it is next needed; until then updates may check game data again, and nothing is saved in it."
        const val NOT_CHANGED = "the file could not be read, so it was left unchanged"
        const val DROPPED = "Some entries in QuestShelf's list of installed game files could not be read and were left out."
        const val NO_COPY =
            "No copy of the list could be kept, so it was left as it is and nothing is saved in it until a copy " +
                "can be kept. QuestShelf tries again each time it needs the list."
    }
}
