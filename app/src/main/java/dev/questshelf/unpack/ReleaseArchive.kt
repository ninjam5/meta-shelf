package dev.questshelf.unpack

import dev.questshelf.data.PackageNames
import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * What a release's archive says it is, read from the archive's own table of contents.
 *
 * This is the answer a job needs *before* it writes anything: [Planned] names the app and the game
 * data and says how much room they will take; [Refused] is a release QuestShelf will not unpack, with
 * the reason for the user. The distinction matters to the job: a refusal is this release's shape
 * (trying it again gives the same answer), whereas an archive that will not open — wrong password,
 * missing part, damaged download — is a [ReleaseFormatException], which says what went wrong and lets
 * the job be tried again.
 */
sealed interface ReleaseContents {

    /**
     * A release that can be unpacked. [layout] is the decision about its entries
     * ([ReleaseLayout.Planned.apk] and [ReleaseLayout.Planned.obb] are the archive's own entry names);
     * [sizes] is what the archive's header says each entry unpacks to, and [outputBytes] is the total
     * for the files it plans to write — the number the free-space check needs, measured rather than
     * guessed from a multiplier.
     */
    data class Planned(val layout: ReleaseLayout.Planned, val sizes: Map<String, Long>, val outputBytes: Long) : ReleaseContents

    /** A release QuestShelf will not unpack. Nothing has been read out or written. */
    data class Refused(val reason: String) : ReleaseContents
}

/**
 * Reads a mirror release's contents without unpacking it.
 *
 * The cost is not symmetric, and this class exists to keep that honest. A `7z` keeps its table of
 * contents in its header, at the end of the archive, so names and uncompressed sizes come from one
 * read at the end of the last volume — not from the gigabytes in between. An `install.txt` is
 * different: its bytes sit inside the solid block, so reaching one costs reading what comes before
 * it. That is why [read] opens the archive once for the header and only opens it again when the
 * header says there is a sheet at all, and why a sheet bigger than [MAX_SHEET_BYTES] is turned down
 * rather than sampled: half a list of commands is worse than none, because it would be acted on as if
 * it were whole.
 *
 * What it does not do: write anything, or decide where a file goes. It reads, and answers.
 */
class ReleaseArchive(private val password: String) {

    /**
     * What the release in [volumes] (all its parts, in order) holds, read for [packageName].
     *
     * Throws [ReleaseFormatException] when the archive cannot be opened or read — which is not the same
     * as a release that is refused.
     */
    fun read(volumes: List<File>, packageName: String): ReleaseContents {
        if (!PackageNames.isValid(packageName)) {
            return ReleaseContents.Refused("The catalog's package name for this release cannot be used.")
        }
        val listed = header(volumes)
        if (listed.isEmpty()) return ReleaseContents.Refused("The archive holds no files.")
        val names = listed.map { it.name }
        val sheet = installListName(names)
        val oversized = sheet?.let { wanted -> listed.firstOrNull { it.name == wanted }?.size?.takeIf { it > MAX_SHEET_BYTES } }
        if (oversized != null) {
            return ReleaseContents.Refused(
                "This release's install list (install.txt) is bigger than QuestShelf reads " +
                    "(${MAX_SHEET_BYTES / 1024 / 1024} MB), so it cannot tell what the release does. Nothing was changed.",
            )
        }
        val instructions = sheet?.let { wanted -> readSheet(volumes, wanted) }
        return when (val layout = releaseLayout(names, packageName, instructions)) {
            is ReleaseLayout.Refused -> ReleaseContents.Refused(layout.reason)
            is ReleaseLayout.Planned -> {
                val sizes = listed.associate { it.name to it.size.coerceAtLeast(0L) }
                val written = listOfNotNull(layout.apk) + layout.obb.keys
                ReleaseContents.Planned(layout, sizes, written.sumOf { sizes[it] ?: 0L })
            }
        }
    }

    /** Every file the archive holds, with the size its header gives, read without unpacking any of it. */
    private fun header(volumes: List<File>): List<Entry> = open(volumes) { seven ->
        seven.entries.filter { !it.isDirectory }.map { Entry(it.name, it.size) }
    }

    /**
     * The text of the entry [name], or null when the archive does not hold it after all.
     *
     * Reaching an entry in a solid archive means reading past what comes before it, which is why this
     * is only ever called for a header that named a sheet.
     */
    private fun readSheet(volumes: List<File>, name: String): String? = open(volumes) { seven ->
        val buffer = ByteArray(BUFFER)
        var entry = seven.nextEntry
        while (entry != null) {
            if (entry.name == name) {
                val text = ByteArrayOutputStream()
                var count = seven.read(buffer)
                while (count > 0) {
                    text.write(buffer, 0, count)
                    count = seven.read(buffer)
                }
                // The mirror's own files carry a byte-order mark; it is not part of the text.
                return@open String(text.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
            }
            entry = seven.nextEntry
        }
        null
    }

    /** Opens the [volumes] as one archive and runs [block] on it, turning a library failure into a [ReleaseFormatException]. */
    private inline fun <R> open(volumes: List<File>, block: (SevenZFile) -> R): R = try {
        VolumeChannel(volumes).use { channel -> openArchive(channel, password).use(block) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ReleaseFormatException) {
        throw e
    } catch (e: Exception) {
        throw ReleaseFormatException(
            "The archive could not be read. The download may be damaged; try downloading it again.",
            e,
        )
    }

    /** One entry of the header: its name as the archive holds it, and what it unpacks to. */
    private data class Entry(val name: String, val size: Long)

    private companion object {
        const val BUFFER = 8 * 1024

        /**
         * The largest install list QuestShelf reads. A real one is a dozen short lines; one this big
         * is not a sheet a person wrote, and reading part of it would mean acting on half a list.
         */
        const val MAX_SHEET_BYTES = 1_000_000L
    }
}
