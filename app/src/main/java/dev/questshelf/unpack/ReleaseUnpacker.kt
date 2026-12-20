package dev.questshelf.unpack

import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

/** What [ReleaseUnpacker.unpack] did: the files it wrote, and the names inside the archive it was told to leave alone. */
data class Unpacked(val written: List<File>, val skipped: List<String>) {
    /** Bytes of the files written, as they are on disk now. */
    val bytes: Long get() = written.sumOf { it.length() }
}

/**
 * An archive that cannot be used, with a message written for a person on a headset. Never the
 * password, and never a library's own wording (rule 9 of `AGENTS.md`, extended to this password by
 * `docs/plan-vrp-catalog.md`).
 */
class ReleaseFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Turns a mirror release's volumes into the files inside them.
 *
 * A release is one `7z` archive (solid, LZMA2, AES, encrypted header) split into volumes, and the APK
 * and the game data only exist once it is unpacked (`docs/research/vrp-catalog.md`). This reads the
 * archive once, from front to back, and hands every entry to [ReleaseUnpacker.unpack]'s `targetOf`:
 * **this class knows nothing about what a release contains.** Which names matter, and where each one
 * goes, belongs to the caller — and so does the check that a target is a place QuestShelf is allowed
 * to write (`util/SafePaths.kt`), because this class is the one creating and replacing files.
 *
 * What is guaranteed here:
 *
 *  * An entry is written to a temporary name next to its target and moved into place in one step, so a
 *    file that was already there survives until the new one is whole (the same rule
 *    `install/ObbInstaller.kt` follows for a downloaded file).
 *  * A file is checked against the CRC the archive recorded for it. A damaged download fails instead of
 *    installing a game that crashes later.
 *  * Two entries that want the same place is a broken release, not a coin toss: the job fails.
 *  * Temporary files are deleted on the way out, whether it ended in success or in failure.
 *  * Nothing is deleted that the archive did not replace.
 *
 * Skipping an entry is not free: in a solid archive its bytes still have to be read past. So
 * `targetOf` answering null saves disk, not time.
 */
class ReleaseUnpacker(
    private val password: String,
    /** Suffix of the temporary name a file is written under before it is moved into place. */
    private val tempSuffix: String = ".tmp",
) {

    /**
     * Unpacks [volumes] (in order — they are one archive) and returns what it wrote.
     *
     * [targetOf] is asked for each entry's name: a [File] to write it to, or null to leave it alone.
     * [onProgress] is told how many bytes have been written out of how many the archive's header says
     * are in it, or `-1` for the total when the header does not say.
     */
    fun unpack(
        volumes: List<File>,
        targetOf: (name: String) -> File?,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Unpacked {
        val written = mutableListOf<File>()
        val skipped = mutableListOf<String>()
        val claimed = mutableSetOf<File>()
        val pendingTemps = mutableListOf<File>()
        var done = 0L
        try {
            VolumeChannel(volumes).use { channel ->
                val archive = openArchive(channel, password)
                archive.use { seven ->
                    val total = seven.entries.sumOf { entry ->
                        if (entry.isDirectory) 0L else entry.size.coerceAtLeast(0L)
                    }.takeIf { it > 0 } ?: -1L
                    var entry = seven.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val target = targetOf(entry.name)
                            if (target == null) {
                                skipped += entry.name
                            } else {
                                if (!claimed.add(target)) {
                                    throw ReleaseFormatException(
                                        "The archive holds two files that belong in the same place (${target.name}).",
                                    )
                                }
                                writeEntry(seven, entry, target, pendingTemps)
                                done += target.length()
                                onProgress(done, total)
                                written += target
                            }
                        }
                        entry = seven.nextEntry
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReleaseFormatException) {
            throw e
        } catch (e: Exception) {
            // The library's own wording is not something to put on a headset screen ("nextHeaderOffset
            // is out of bounds" describes a byte, not a problem the user can act on).
            throw ReleaseFormatException(
                "The archive could not be read to the end. The download may be damaged; try downloading it again.",
                e,
            )
        } finally {
            pendingTemps.forEach { temp -> runCatching { temp.delete() } }
        }
        return Unpacked(written, skipped)
    }

    /**
     * Reads [entry] into a temporary file next to [target], checks it, then moves it into place.
     *
     * The CRC is what turns "the download finished" into "the file is the file": a part that was cut
     * short or mangled on the way fails here, before anything is installed, and the target keeps
     * whatever it already had.
     */
    private fun writeEntry(seven: SevenZFile, entry: SevenZArchiveEntry, target: File, pendingTemps: MutableList<File>) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, target.name + tempSuffix)
        pendingTemps += temp
        val crc = CRC32()
        val buffer = ByteArray(BUFFER)
        try {
            temp.outputStream().use { out ->
                var count = seven.read(buffer)
                while (count > 0) {
                    crc.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                    count = seven.read(buffer)
                }
            }
            // Masked to 32 bits because the record is an unsigned 32-bit value and the accessor
            // hands it back as a signed number: without the mask a CRC above 0x7FFFFFFF never matches.
            if (entry.hasCrc && crc.value != (entry.crc.toLong() and 0xFFFF_FFFFL)) {
                throw ReleaseFormatException(
                    "A file from the archive did not come out right (${target.name}). The download is probably damaged.",
                )
            }
            moveIntoPlace(temp, target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ReleaseFormatException) {
            throw e
        } catch (e: Exception) {
            throw ReleaseFormatException("There was no room to write ${target.name}.", e)
        }
        pendingTemps.remove(temp)
    }

    /** One move, atomically where the file system allows it, so a target is never half a file. */
    private fun moveIntoPlace(temp: File, target: File) {
        val from = temp.toPath()
        val to = target.toPath()
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private companion object {
        const val BUFFER = 64 * 1024
    }
}

/**
 * Opens [channel] as a password-protected `7z`.
 *
 * The message names what the user can act on (the password in Settings, or downloading again), never
 * the library's own wording, and never the password itself. A part that is simply not there is
 * refused earlier, by [VolumeChannel], with its own message, because that is not a password problem. Shared with [ReleaseArchive], which opens the same archive
 * to read its contents before any of it is written out.
 */
internal fun openArchive(channel: SeekableByteChannel, password: String): SevenZFile = try {
    SevenZFile(channel, password.toCharArray())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw ReleaseFormatException(
        "The archive could not be opened: the password does not fit it, or the download is not whole. " +
            "If the mirror has changed its password, set the new one in Settings; otherwise start the download again.",
        e,
    )
}
