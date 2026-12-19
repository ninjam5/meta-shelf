package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One catalog file a download folder was started for. */
@Serializable
data class FolderFile(
    val name: String,
    val url: String,
    val size: Long,
    /** Lower-case hex, or null when the catalog gives none. */
    val sha256: String? = null,
)

/**
 * Exactly which catalog entry a game's download folder holds files for. Written into the folder
 * (as [DownloadFolderRecord.FILE_NAME]) before anything is downloaded into it, so a finished file
 * or a `.part` left from another version is never taken for this one.
 */
@Serializable
data class FolderRecord(
    val packageName: String,
    val versionCode: Long,
    /** Sorted by name, so the order the catalog lists files in does not matter. */
    val apks: List<FolderFile>,
    val obbs: List<FolderFile>,
)

/** The rule that decides whether a download folder still belongs to a catalog entry. Pure. */
object DownloadFolderRecord {
    /**
     * The record's file name inside the folder. Starts with a dot, which no catalog file name can
     * ([RemoteFile.fileName] strips leading dots), so it can never clash with a download.
     */
    const val FILE_NAME = ".questshelf-download.json"

    /** Where the record is written before it is moved over [FILE_NAME]. */
    const val TEMP_NAME = "$FILE_NAME.tmp"

    private val JSON = Json { ignoreUnknownKeys = true }

    /** The record a folder holding [game]'s files must carry. */
    fun recordFor(game: Game): FolderRecord = FolderRecord(
        packageName = game.packageName,
        versionCode = game.versionCode,
        apks = files(game.apks),
        obbs = files(game.obbs),
    )

    private fun files(list: List<RemoteFile>): List<FolderFile> =
        list.map { FolderFile(it.fileName, it.url, it.size, normalizeSha256(it.sha256)) }
            .sortedBy { it.name.lowercase() }

    /** True if [record] describes exactly [game]'s current entry. A missing record never matches. */
    fun matches(record: FolderRecord?, game: Game): Boolean = record != null && record == recordFor(game)

    /**
     * True if the folder's contents must be thrown away before anything is downloaded into it or
     * offered for install: it holds something ([otherEntries], every name in it except the record
     * and its temporary file) and its record is missing, unreadable, or for another entry.
     */
    fun isStale(record: FolderRecord?, game: Game, otherEntries: Collection<String>): Boolean =
        otherEntries.any { it != FILE_NAME && it != TEMP_NAME } && !matches(record, game)

    fun encode(record: FolderRecord): String = JSON.encodeToString(FolderRecord.serializer(), record)

    /** The record in [text], or null if it cannot be read (then it matches nothing). */
    fun decode(text: String): FolderRecord? = try {
        JSON.decodeFromString(FolderRecord.serializer(), text)
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}

/** A catalog checksum in one comparable form: trimmed lower-case hex, or null when not given. */
fun normalizeSha256(value: String?): String? = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
