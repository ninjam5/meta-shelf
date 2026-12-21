package dev.questshelf

import dev.questshelf.data.NoThumbnails
import dev.questshelf.data.ThumbnailCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * The covers a library ships inside its own archive come with names somebody else chose, and they end up
 * as files the image loader will open. What is checked here is the small set of things that must be true
 * about that: only a package name becomes a file, a picture is never half-written, a file that is already
 * right is not written again, and the tiles are told to look again only when something actually arrived.
 */
class ThumbnailCacheTest {

    @JvmField
    @Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File

    @Before
    fun makeFolder() {
        dir = folder.newFolder("covers")
    }

    private fun readerOf(bytes: ByteArray): (ByteArray) -> Int {
        var at = 0
        return { buffer ->
            if (at >= bytes.size) {
                -1
            } else {
                val count = minOf(buffer.size, bytes.size - at)
                bytes.copyInto(buffer, 0, at, at + count)
                at += count
                count
            }
        }
    }

    @Test
    fun aPictureIsWrittenUnderItsPackageNameAndReadBack() {
        val cache = ThumbnailCache(dir)

        assertTrue(cache.write("com.example.one", readerOf("JPEG-BYTES".toByteArray())))

        val file = File(dir, "com.example.one.jpg")
        assertEquals("JPEG-BYTES", file.readText())
        assertEquals(file, cache.fileFor("com.example.one"))
    }

    @Test
    fun aNameThatIsNotAPackageNameNeverBecomesAFile() {
        // The archive's own folder decides the name, and a name from outside is not a path (section 5 of
        // AGENTS.md): `../x` must not climb out of the cache folder, and a name with a space in it is not
        // a package, so nothing about it is written at all.
        val cache = ThumbnailCache(dir)

        assertFalse(cache.write("../escape", readerOf("x".toByteArray())))
        assertFalse(cache.write("not a package", readerOf("x".toByteArray())))
        assertFalse(cache.write("", readerOf("x".toByteArray())))
        assertNull(cache.fileFor("../escape"))
        assertEquals(emptyList<String>(), dir.list()?.toList())
        assertFalse("nothing was written beside the folder either", File(dir.parentFile, "escape.jpg").exists())
    }

    @Test
    fun aPictureThatStopsHalfwayLeavesNothingBehind() {
        // The loader would take a half JPEG for a picture and keep it. A temporary name and one move are
        // what make that impossible, so the failure has to leave neither a final file nor a stray temp.
        val cache = ThumbnailCache(dir)
        val breaksAfterThree = { buffer: ByteArray ->
            if (buffer.isEmpty()) -1 else { buffer[0] = 'x'.code.toByte(); throw IOException("disk full") }
        }

        assertFalse(cache.write("com.example.one", breaksAfterThree))

        assertNull(cache.fileFor("com.example.one"))
        assertEquals("no temporary file is left", emptyList<String>(), dir.list()?.toList())
    }

    @Test
    fun aPictureWithNoBytesIsNotAPicture() {
        val cache = ThumbnailCache(dir)

        assertFalse(cache.write("com.example.one", readerOf(ByteArray(0))))

        assertNull(cache.fileFor("com.example.one"))
        assertEquals(emptyList<String>(), dir.list()?.toList())
    }

    @Test
    fun aFileOfTheSizeTheArchiveStatesIsTreatedAsThatPicture() {
        val cache = ThumbnailCache(dir)
        cache.write("com.example.one", readerOf("JPEG-BYTES".toByteArray()))

        assertTrue("nothing there yet", cache.needsWrite("com.example.two", 4L))
        assertFalse("the same size is the same picture", cache.needsWrite("com.example.one", 10L))
        assertTrue("another size is another picture", cache.needsWrite("com.example.one", 99L))
        assertFalse(
            "an archive that states no size proves nothing, and rewriting 65 MB to find that out is not worth it",
            cache.needsWrite("com.example.one", 0L),
        )
        assertFalse("a name that is not a package needs nothing", cache.needsWrite("not a package", 4L))
    }

    @Test
    fun theTilesAreToldToLookOnlyWhenSomethingArrived() {
        val cache = ThumbnailCache(dir)
        assertEquals(0, cache.version.value)

        cache.finishLoad()
        assertEquals("a load that wrote nothing says nothing", 0, cache.version.value)

        cache.write("com.example.one", readerOf("x".toByteArray()))
        cache.finishLoad()
        assertEquals(1, cache.version.value)

        cache.finishLoad()
        assertEquals("one load, one look", 1, cache.version.value)
    }

    @Test
    fun aLibraryThatShipsNoPicturesSaysSo() {
        assertNull(NoThumbnails.fileFor("com.example.one"))
        assertEquals(0, NoThumbnails.version.value)
    }
}
