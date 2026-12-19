package dev.questshelf.archive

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

/** The answer of one check: yes, no, or could not tell. */
@Serializable
enum class Check { Yes, No, Unknown }

/**
 * One archived app. Android forgets an archived app's name and icon, so this record is the only
 * place they are kept.
 */
@Serializable
data class ArchivedApp(
    val packageName: String,
    val label: String,
    val versionCode: Long,
    val versionName: String = "",
    /** When it was archived, in milliseconds since 1970 (UTC). */
    val archivedAt: Long,
    /** About how much space archiving freed: the app itself plus its Android/obb files. */
    val freedBytes: Long = 0,
    /** True if a copy of the icon was saved next to the records. */
    val hasIcon: Boolean = false,
    /** False while archiving runs; a record left like that means the app stopped half way. */
    val finished: Boolean = false,
    /** Android listed the package as "uninstalled, data kept" right after archiving. */
    val keptConfirmed: Boolean = false,
    /** Whether `Android/data/<package>` was there just before archiving. */
    val dataFolderBefore: Check = Check.Unknown,
    /** Whether `Android/data/<package>` was still there right after archiving. */
    val dataFolder: Check = Check.Unknown,
    /** Whether the large game files in `Android/obb/<package>` were deleted. */
    val obbRemoved: Boolean = false,
    /**
     * Set after "Delete kept data" when Android still listed the package afterwards: the files on
     * shared storage are gone, but Android may still hold the app's internal data.
     */
    val internalDataRemains: Boolean = false,
)

@Serializable
private data class ArchiveFile(val version: Int = 1, val apps: List<ArchivedApp> = emptyList())

/**
 * Keeps the [ArchivedApp] records in one JSON file, [file]. Every change rewrites the file
 * completely under a temporary name and then moves it over the old one, so a crash leaves
 * either the old or the new list, never half of one. A missing file is an empty list. A damaged
 * file is moved aside (to a new copy `<name>.unreadable`, `-2`, ... by
 * [UnreadableCopies], never over an earlier copy) and reported by [load]; the list then starts
 * empty. Records with an invalid package name are dropped, and [load] reports that too (once:
 * the file is copied aside and saved without them). A file that exists but cannot be read (a read
 * error, or a damaged file that cannot be moved aside) is never saved over: a change reads it again
 * first and throws if that still fails. The same holds for a file with dropped records whose copy
 * cannot be written, except that the records that could be read are shown. A change before the
 * first [load] reads the file first too.
 *
 * Plain blocking file work: call it from an IO thread.
 */
class ArchiveStore(
    private val file: File,
    /** Reads the whole file; throws an [IOException] if it cannot. Replaced in tests. */
    private val read: (File) -> String = { it.readText() },
) {

    private val _records = MutableStateFlow<List<ArchivedApp>>(emptyList())

    /** Every record, finished or not, in the order they were added. */
    val records: StateFlow<List<ArchivedApp>> = _records.asStateFlow()

    /** Folder for saved icons, next to the records. */
    val iconDir: File get() = File(file.parentFile, "icons")

    /**
     * Whether [_records] holds what is in [file] and the file may be saved over. False before the
     * first [load], while the file exists but could not be read (or was damaged and could not be set
     * aside), and while it holds left-out records of which no copy could be kept: then nothing is
     * saved, because a save would replace archived games' records, the only place their names and
     * icons are kept, for good.
     */
    private var loaded = false

    /** Reads the file. Returns a message for the user if it could not be read, else null. */
    @Synchronized
    fun load(): String? {
        if (!file.exists()) {
            _records.value = emptyList()
            loaded = true
            return null
        }
        return try {
            val text = read(file)
            val parsed = JSON.decodeFromString(ArchiveFile.serializer(), text)
            // The names go into helper commands; a file changed on disk must not smuggle anything in.
            val valid = parsed.apps.filter { PackageNames.isValid(it.packageName) }
            _records.value = valid.distinctBy { it.packageName }
            val dropped = parsed.apps.size - valid.size
            if (dropped == 0) {
                loaded = true
                null
            } else {
                reportDropped(dropped, text)
            }
        } catch (e: IOException) {
            // Not a damaged file: it may be whole and readable next time, so it is left as it is. A list
            // read earlier in this run is still what the file holds (only this store writes it) and stays.
            if (!loaded) _records.value = emptyList()
            READ_FAILED
        } catch (e: SerializationException) {
            setAside()
        } catch (e: IllegalArgumentException) {
            setAside()
        }
    }

    private fun setAside(): String {
        _records.value = emptyList()
        val aside = try {
            UnreadableCopies.moveAside(file)
        } catch (e: IOException) {
            // The file stays where it is and nothing is saved over it; the next start reads it again and says so again.
            loaded = false
            return READ_FAILED
        }
        loaded = true
        return "$UNREADABLE A copy was kept as ${aside.name}."
    }

    /**
     * Before a change: reads the file if that has not worked yet. Throws if it still cannot be read,
     * so it is never saved over, and also when this read had something to say (the message is the
     * exception's, so it reaches the user; the next change then goes ahead).
     */
    private fun ensureWritable() {
        if (loaded) return
        val problem = load()
        if (!loaded) throw IOException(NOT_CHANGED)
        if (problem != null) throw IOException(problem)
    }

    /**
     * Some records had a package name that fails validation and were left out, so those games
     * would vanish from the archived list without a word. The file may be saved over only once its
     * original ([original]) is kept aside like an unreadable one; then [loaded] is set and the list is
     * saved without them, so the user is told once, not at every start. If no copy can be written
     * (every copy name taken, no space, a write error), [loaded] stays false: the records that could
     * be read are shown, but every change reads the file again first and throws while the copy still
     * cannot be made, so the file is left exactly as it is.
     */
    private fun reportDropped(count: Int, original: String): String {
        val what = if (count == 1) {
            "One archived game could not be read from the list of archived games, so it is not shown."
        } else {
            "$count archived games could not be read from the list of archived games, so they are not shown."
        }
        val aside = try {
            UnreadableCopies.writeCopy(file, original)
        } catch (e: IOException) {
            loaded = false
            return "$what $NO_COPY"
        }
        loaded = true
        try {
            save(_records.value)
        } catch (e: IOException) {
            // The copy is kept and the list in memory is right; the file still holds the bad records,
            // so the next start keeps another copy and says so again.
        }
        return "$what A copy of the list was kept as ${aside.name}."
    }

    fun find(packageName: String): ArchivedApp? = _records.value.firstOrNull { it.packageName == packageName }

    /** Adds [record], or replaces the one with the same package name, and saves. Throws if it cannot be saved. */
    @Synchronized
    @Throws(IOException::class)
    fun put(record: ArchivedApp) {
        ensureWritable()
        val list = _records.value
        val index = list.indexOfFirst { it.packageName == record.packageName }
        val next = if (index < 0) list + record else list.toMutableList().also { it[index] = record }
        save(next)
    }

    /** Removes the record of [packageName] (and its saved icon) and saves. */
    @Synchronized
    @Throws(IOException::class)
    fun remove(packageName: String) {
        ensureWritable()
        val list = _records.value
        if (list.none { it.packageName == packageName }) return
        save(list.filterNot { it.packageName == packageName })
        // The icon is only a picture; a copy left behind is harmless and is replaced next time.
        runCatching { iconFile(packageName)?.delete() }
    }

    /** Where the icon of [packageName] is (or would be) saved; null for a name that is not a plain file name. */
    fun iconFile(packageName: String): File? =
        if (PackageNames.isValid(packageName)) File(iconDir, "$packageName.png") else null

    private fun save(next: List<ArchivedApp>) {
        val dir = file.parentFile
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) {
            throw IOException("could not create the folder for the list of archived games")
        }
        val temp = File(dir, file.name + ".tmp")
        temp.writeText(JSON.encodeToString(ArchiveFile.serializer(), ArchiveFile(apps = next)))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        _records.value = next
    }

    private companion object {
        val JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
        const val UNREADABLE = "The list of archived games could not be read, so it starts empty."
        const val READ_FAILED =
            "The list of archived games could not be read, so archived games are not shown for now. The file was " +
                "left as it is, nothing is saved over it, and QuestShelf reads it again at the next start."
        const val NOT_CHANGED = "the list of archived games could not be read, so it was left unchanged"
        const val NO_COPY =
            "No copy of the list could be kept, so the file was left as it is. Until a copy can be kept, no game " +
                "can be archived and no change to the list is saved; QuestShelf tries again each time."
    }
}
