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
 * have not finished; they are not the installed version's (see [PendingUpdate]).
 */
@Serializable
data class InstallRecord(
    val packageName: String,
    val versionCode: Long = 0,
    val placed: List<RecordedFile> = emptyList(),
    val checked: List<RecordedFile> = emptyList(),
    val pending: List<PendingUpdate> = emptyList(),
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
 * missing file is an empty list. A file that cannot be read is moved aside (to a new copy
 * `<name>.unreadable`, `-2`, ..., [UnreadableCopies]) and the list starts empty; records with an
 * invalid package name are dropped (the original kept aside, the list saved without them). Either
 * is reported once through [report]. Every change
 * rewrites the file under a temporary name and moves it over the old one.
 *
 * Plain blocking file work: call it from an IO thread.
 */
class InstallRecordStore(
    private val file: File,
    private val report: (String) -> Unit,
) {
    private val _records = MutableStateFlow<Map<String, InstallRecord>>(emptyMap())

    /** Every record by package name. Empty until the file was first read (any call below reads it). */
    val records: StateFlow<Map<String, InstallRecord>> = _records.asStateFlow()

    private var loaded = false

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

    /** Replaces the record of [record]'s package and saves. Throws if it cannot be saved (the list in memory is unchanged then). */
    @Synchronized
    @Throws(IOException::class)
    fun put(record: InstallRecord) {
        ensureLoaded()
        if (!PackageNames.isValid(record.packageName)) throw IOException("\"${record.packageName}\" is not a package name")
        save(_records.value + (record.packageName to record))
    }

    /** Changes the record of [packageName] (an empty one if there is none) and saves. */
    @Synchronized
    @Throws(IOException::class)
    fun update(packageName: String, change: (InstallRecord) -> InstallRecord) {
        ensureLoaded()
        put(change(_records.value[packageName] ?: InstallRecord(packageName)))
    }

    @Synchronized
    @Throws(IOException::class)
    fun remove(packageName: String) {
        ensureLoaded()
        if (packageName !in _records.value) return
        save(_records.value - packageName)
    }

    /**
     * Drops the records of installs whose package is gone: not in [installed] (skipped while that
     * list is empty, which means not loaded yet) and [isInstalled] confirms it (null, "cannot
     * tell", keeps the record). Records of packages QuestShelf never installed ([InstallRecord.versionCode]
     * 0, only checked files) stay: they describe files, not an install.
     */
    @Throws(IOException::class)
    fun forgetUninstalled(installed: Map<String, Long>, isInstalled: (String) -> Boolean?) {
        if (installed.isEmpty()) return
        val gone = all().values
            .filter { it.versionCode > 0 && it.packageName !in installed }
            .map { it.packageName }
            .filter { isInstalled(it) == false }
        for (packageName in gone) remove(packageName)
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        load()?.let(report)
    }

    /** Reads the file. Returns a message for the user if something could not be read. */
    private fun load(): String? {
        if (!file.exists()) return null
        return try {
            val text = file.readText()
            val parsed = JSON.decodeFromString(InstallRecordFile.serializer(), text)
            // Package names become folder names in Android/obb; a file changed on disk must not smuggle a path in.
            val valid = parsed.records.filter { PackageNames.isValid(it.packageName) }
            _records.value = valid.associateBy { it.packageName }
            val dropped = parsed.records.size - valid.size
            if (dropped == 0) null else reportDropped(text)
        } catch (e: IOException) {
            UNREADABLE
        } catch (e: SerializationException) {
            setAside()
        } catch (e: IllegalArgumentException) {
            setAside()
        }
    }

    private fun setAside(): String = try {
        val aside = UnreadableCopies.moveAside(file)
        "$UNREADABLE A copy was kept as ${aside.name}."
    } catch (e: IOException) {
        // The file stays where it is; the next start reads it again and says so again.
        UNREADABLE
    }

    private fun reportDropped(original: String): String {
        val what = "Some entries in QuestShelf's list of installed game files could not be read and were left out."
        val aside = try {
            UnreadableCopies.writeCopy(file, original).also { save(_records.value) }
        } catch (e: IOException) {
            // Nothing is lost: the original file stays as it is, and the message comes again next time.
            return what
        }
        return "$what A copy of the list was kept as ${aside.name}."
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
    }
}
