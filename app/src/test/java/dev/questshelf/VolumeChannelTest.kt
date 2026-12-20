package dev.questshelf

import dev.questshelf.unpack.VolumeChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException

/**
 * The pieces of a split release read as one stream. The boundary between two parts is where the
 * mistakes live: a byte read from the wrong side of it looks like a damaged archive much later.
 */
class VolumeChannelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun parts(vararg sizes: Int) = sizes.map { size ->
        temp.newFile().apply { writeText(letters(size)) }
    }

    private fun letters(size: Int) = ('a'..'z').joinToString("").repeat(size / 26 + 1).take(size)

    @Test
    fun `the size is every part together`() {
        val channel = VolumeChannel(parts(10, 20, 5))
        assertEquals(35L, channel.size())
        channel.close()
    }

    @Test
    fun `reading crosses from one part into the next without losing or repeating a byte`() {
        val channel = VolumeChannel(parts(10, 20, 5))
        val buffer = ByteBuffer.allocate(35)
        var read = channel.read(buffer)
        while (read >= 0 && buffer.hasRemaining()) read = channel.read(buffer)
        assertEquals(
            letters(10) + letters(20) + letters(5),
            String(buffer.array(), 0, buffer.position()),
        )
        assertEquals(35L, channel.position())
        channel.close()
    }

    @Test
    fun `reading in small steps crosses the same boundaries`() {
        val channel = VolumeChannel(parts(10, 20, 5))
        val out = StringBuilder()
        val buffer = ByteBuffer.allocate(7)
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read <= 0) break
            out.append(String(buffer.array(), 0, read))
        }
        assertEquals(letters(10) + letters(20) + letters(5), out.toString())
        channel.close()
    }

    @Test
    fun `a seek lands in the part that holds that place`() {
        val channel = VolumeChannel(parts(10, 20, 5))
        channel.position(9L)
        val buffer = ByteBuffer.allocate(4)
        channel.read(buffer)
        assertEquals(letters(10).substring(9) + letters(20).substring(0, 3), String(buffer.array(), 0, 4))
        channel.position(34L)
        assertEquals(34L, channel.position())
        channel.close()
    }

    @Test
    fun `reading at the end says there is nothing more, not zero bytes to wait for`() {
        val channel = VolumeChannel(parts(4, 4))
        channel.position(8L)
        assertEquals(-1, channel.read(ByteBuffer.allocate(4)))
        channel.close()
    }

    @Test
    fun `an empty list of parts is no archive`() {
        val failure = runCatching { VolumeChannel(emptyList()) }.exceptionOrNull()
        assertTrue("was: $failure", failure is IOException)
    }

    @Test
    fun `a negative place has no meaning`() {
        val channel = VolumeChannel(parts(4))
        assertTrue(
            runCatching { channel.position(-1L) }.exceptionOrNull() is IOException,
        )
        channel.close()
    }

    @Test
    fun `this reader does not write, so it cannot shrink anything`() {
        val channel = VolumeChannel(parts(4))
        assertTrue(
            runCatching { channel.truncate(1L) }.exceptionOrNull() is NonWritableChannelException,
        )
        channel.close()
    }

    @Test
    fun `after closing, reading is refused and closing again does nothing`() {
        val channel = VolumeChannel(parts(4, 4))
        channel.close()
        assertFalse(channel.isOpen)
        assertTrue(runCatching { channel.read(ByteBuffer.allocate(1)) }.exceptionOrNull() is ClosedChannelException)
        channel.close()
        assertFalse(channel.isOpen)
    }

    @Test
    fun `a part that is not there is a failure to open, not a silently shorter stream`() {
        val real = parts(8)
        val missing = java.io.File(temp.root, "not-written-at-all")
        // Better to refuse at once than to hand back a stream with a hole in it: a release with a
        // missing part would otherwise reach the 7z reader and be reported as a damaged archive.
        val failure = runCatching { VolumeChannel(listOf(real.first(), missing)) }.exceptionOrNull()
        assertTrue("was: $failure", failure is IOException)
        val message = failure!!.message.orEmpty()
        assertTrue("names the part that is missing: $message", message.contains("not-written-at-all"))
        assertTrue("does not blame the password for a short download: $message", !message.contains("password"))
    }
}
