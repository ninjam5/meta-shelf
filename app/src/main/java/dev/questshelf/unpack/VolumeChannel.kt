package dev.questshelf.unpack

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel

/**
 * Several files, read as one stream.
 *
 * A mirror release is one `7z` archive cut into `<name>.7z.001`, `.002`, … . The archive's own header
 * sits at the end and points at everything inside, so the pieces are only ever meaningful as a single
 * stream with one position: 7z's reader asks for a [SeekableByteChannel], and this is one that spans
 * the parts. Read on its own, volume one is not an archive — it does not even know its own length
 * (seen while measuring: `IOException: nextHeaderOffset is out of bounds`, `docs/plan-vrp-catalog.md`).
 *
 * Read-only, and every part is opened at once: there are a handful of them, and the reader jumps back
 * to the header at the end after reading the front.
 */
class VolumeChannel(parts: List<File>) : SeekableByteChannel {

    private val channels: List<FileChannel>
    /** Where each part begins in the whole stream, so a position can be turned into part + offset. */
    private val starts: LongArray
    private val total: Long
    private var position: Long = 0
    private var closed = false

    init {
        if (parts.isEmpty()) throw IOException("There is no archive to read: not one file was given.")
        // A part that is not there is a different problem from a part that will not open, and it needs
        // naming: "the password does not fit" would send the user to Settings for a short download.
        val missing = parts.filterNot { it.isFile }
        if (missing.isNotEmpty()) {
            throw ReleaseFormatException(
                "A part of the archive is missing (${missing.size} of ${parts.size}: ${missing.first().name}). " +
                    "Start the download again.",
            )
        }
        starts = LongArray(parts.size)
        var sum = 0L
        parts.forEachIndexed { index, file ->
            starts[index] = sum
            sum += file.length()
        }
        total = sum
        val opened = ArrayList<FileChannel>(parts.size)
        try {
            parts.forEach { file -> opened.add(RandomAccessFile(file, "r").channel) }
        } catch (e: Exception) {
            // Parts that did open are closed before this failure travels on: a half-open set would
            // keep files locked for no reason, and on Android a locked file cannot be deleted.
            opened.forEach { channel -> runCatching { channel.close() } }
            throw IOException("The archive parts could not be opened.", e)
        }
        channels = opened
    }

    override fun read(destination: ByteBuffer): Int {
        if (closed) throw ClosedChannelException()
        if (position >= total) return -1
        var index = partAt(position)
        var offset = position - starts[index]
        var done = 0
        while (destination.hasRemaining() && index < channels.size) {
            val part = channels[index]
            val leftInPart = part.size() - offset
            if (leftInPart <= 0L) {
                index++
                offset = 0
                continue
            }
            val got = part.read(destination, offset)
            if (got <= 0) {
                index++
                offset = 0
                continue
            }
            done += got
            offset += got
        }
        position += done
        return if (done == 0) -1 else done
    }

    /** The index of the part holding [at]: the last part that starts at or before it. */
    private fun partAt(at: Long): Int {
        var low = 0
        var high = starts.size - 1
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (starts[middle] <= at) low = middle else high = middle - 1
        }
        return low
    }

    override fun size(): Long = total

    override fun position(): Long = position

    override fun position(newPosition: Long): SeekableByteChannel {
        if (closed) throw ClosedChannelException()
        if (newPosition < 0) throw IOException("A position in the archive cannot be negative ($newPosition).")
        position = newPosition
        return this
    }

    /** There is nothing to write: this channel is a reader. */
    override fun write(source: ByteBuffer): Int = throw NonWritableChannelException()

    /** There is nothing to truncate: this channel is a reader. */
    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    override fun isOpen(): Boolean = !closed

    override fun close() {
        if (closed) return
        closed = true
        // Closing is the last thing there is to do with a part: a failure here cannot change what
        // was read, and there is nobody to tell.
        channels.forEach { channel -> runCatching { channel.close() } }
    }
}
