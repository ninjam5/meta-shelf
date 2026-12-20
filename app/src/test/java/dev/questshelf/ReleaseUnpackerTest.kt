package dev.questshelf

import dev.questshelf.unpack.ReleaseFormatException
import dev.questshelf.unpack.ReleaseUnpacker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A release unpacked the way it arrives: four volumes of one solid, AES, encrypted-header archive,
 * built with the mirror operator's own 7-Zip (`docs/plan-vrp-catalog.md`). The fixture is the real
 * shape on purpose — the mistakes this guards are split, password and CRC, and none of them show up
 * in a single uncompressed archive.
 *
 * Where a file goes is the caller's choice, so these tests pass a sink and check both halves: what
 * came out, and what was left inside.
 */
class ReleaseUnpackerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val password = "S3cretTest"
    private lateinit var volumes: List<File>
    private lateinit var out: File

    @Before
    fun copyFixture() {
        val source = File("src/test/resources/vrp/release")
        val parts = source.listFiles()?.filter { it.name.startsWith("rel.7z.") }?.sortedBy { it.name }.orEmpty()
        assertTrue("the fixture should be split, was: ${parts.map { it.name }}", parts.size >= 2)
        val dir = temp.newFolder("release")
        volumes = parts.map { part -> File(dir, part.name).also { part.copyTo(it, overwrite = true) } }
        out = temp.newFolder("out")
    }

    /** The mapping a job would use: the APK here, game data there, everything else left alone. */
    private fun sink(apkTo: File, obbRoot: File): (String) -> File? = { name ->
        val path = name.replace('\\', '/')
        when {
            path.endsWith("BeatGame.apk") -> apkTo
            path.contains("Android/obb/") -> File(obbRoot, path.substringAfter("Android/obb/"))
            else -> null
        }
    }

    @Test
    fun `the files a caller wants come out, whole, and the rest stays inside`() {
        val apk = File(out, "app/BeatGame.apk")
        val obbRoot = File(out, "obb")
        val result = ReleaseUnpacker(password).unpack(volumes, sink(apk, obbRoot))

        assertTrue("the APK was not written where it was asked for", apk.isFile)
        assertEquals(220_000L, apk.length())
        val obb = File(obbRoot, "com.example.beat/main.1.com.example.beat.obb")
        assertTrue("game data was not written to its folder", obb.isFile)
        assertEquals(150_000L, obb.length())
        assertEquals(
            "what was left inside is named, not silently dropped",
            listOf("cover.jpg", "save.json"),
            result.skipped.map { it.substringAfterLast('/') }.sorted(),
        )
    }

    @Test
    fun `nothing is left under a temporary name`() {
        ReleaseUnpacker(password).unpack(volumes, sink(File(out, "BeatGame.apk"), File(out, "obb")))
        val leftovers = out.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()
        assertEquals("temporary files: $leftovers", emptyList<File>(), leftovers)
    }

    @Test
    fun `a wrong password is a message a person can act on, without the password in it`() {
        val failure = runCatching {
            ReleaseUnpacker("wrong-word").unpack(volumes, sink(File(out, "a.apk"), File(out, "obb")))
        }.exceptionOrNull()
        assertTrue("was: $failure", failure is ReleaseFormatException)
        val message = failure!!.message.orEmpty()
        assertTrue("says what to do: $message", message.contains("password"))
        assertFalse("never repeats the password: $message", message.contains("wrong-word"))
    }

    @Test
    fun `a release whose last volume is cut short fails instead of reporting a shorter game`() {
        val last = volumes.last()
        val kept = last.readBytes().copyOf((last.length() - 400).toInt())
        last.writeBytes(kept)
        val failure = runCatching {
            ReleaseUnpacker(password).unpack(volumes, sink(File(out, "a.apk"), File(out, "obb")))
        }.exceptionOrNull()
        assertTrue("was: $failure", failure is ReleaseFormatException)
    }

    @Test
    fun `two files that want the same place is a broken release, not a coin toss`() {
        val only = File(out, "one.bin")
        val failure = runCatching {
            ReleaseUnpacker(password).unpack(volumes, targetOf = { _ -> only })
        }.exceptionOrNull()
        assertTrue("was: $failure", failure is ReleaseFormatException)
        assertTrue(failure!!.message!!.contains("same place"))
    }

    @Test
    fun `progress is the bytes out of the whole archive, and ends at what was written`() {
        var lastDone = -1L
        var lastTotal = -1L
        val apk = File(out, "BeatGame.apk")
        val result = ReleaseUnpacker(password).unpack(volumes, sink(apk, File(out, "obb"))) { done, total ->
            lastDone = done
            lastTotal = total
        }
        assertTrue("a total was known: $lastTotal", lastTotal > 0)
        assertEquals("the skipped files count in the total, so it is not reached", result.bytes, lastDone)
        assertTrue("the archive holds more than the two wanted files", lastTotal > lastDone)
    }

    @Test
    fun `an entry the caller refuses is never written, even by a name that looks wanted`() {
        val result = ReleaseUnpacker(password).unpack(volumes, targetOf = { null })
        assertEquals("nothing was written", emptyList<File>(), result.written)
        assertEquals("every file in the archive is named", 4, result.skipped.size)
        assertEquals(emptyList<File>(), out.walkTopDown().filter { it.isFile }.toList())
    }
}
