package dev.questshelf

import dev.questshelf.unpack.ReleaseArchive
import dev.questshelf.unpack.ReleaseContents
import dev.questshelf.unpack.ReleaseFormatException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Reading what a release holds, out of the archive's own table of contents, before any of it is
 * written.
 *
 * The two fixtures are real: split, solid, AES, encrypted header, built with the mirror operator's
 * own 7-Zip. One of them carries an `install.txt` and is arranged so that the sheet sits *after* the
 * game data in the solid block, because that is the shape that costs something to read and the shape
 * a stub of a test would miss. The archives written by these tests are plain and single-part, which is
 * fine for the questions they ask (what a sheet does to the decision) and stated so the next reader
 * does not take them for the mirror's shape.
 */
class ReleaseArchiveTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val password = "S3cretTest"

    /** The release whose install list is the last thing in the solid block. */
    private fun sheetVolumes(): List<File> = volumesIn("release-sheet", "sheet.7z.")

    /** The release that brings its own save data in Android/data. */
    private fun dataVolumes(): List<File> = volumesIn("release", "rel.7z.")

    private fun volumesIn(folder: String, prefix: String): List<File> {
        val source = File("src/test/resources/vrp/$folder")
        val parts = source.listFiles()?.filter { it.name.startsWith(prefix) }?.sortedBy { it.name }.orEmpty()
        assertTrue("$folder should hold a split archive, found: ${parts.map { it.name }}", parts.size >= 2)
        val dir = temp.newFolder(folder)
        return parts.map { part -> File(dir, part.name).also { part.copyTo(it, overwrite = true) } }
    }

    /** An archive written for one test: [entries] are name to bytes, in order, uncompressed. */
    private fun archive(entries: Map<String, ByteArray>, archiveName: String = "built.7z"): File {
        val file = File(temp.newFolder(archiveName.replace('.', '_')), archiveName)
        SevenZOutputFile(file).use { out ->
            entries.forEach { (entryName, bytes) ->
                val entry = SevenZArchiveEntry().apply { name = entryName }
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        return file
    }

    private fun bytes(size: Int) = ByteArray(size) { (it % 251).toByte() }

    /** Says what was looked for and where, which a bare `contains` assertion does not. */
    private fun assertContains(text: String, needle: String) =
        assertTrue("expected to find \"$needle\" in: $text", text.contains(needle))

    @Test
    fun `a real split release with an install list is planned by its own entry names`() {
        val contents = ReleaseArchive(password).read(sheetVolumes(), "com.example.big")

        val planned = contents as? ReleaseContents.Planned
        assertTrue("should be planned, was: $contents", planned != null)
        planned ?: return
        assertEquals("BigGame/Big.apk", planned.layout.apk)
        assertEquals(
            mapOf("BigGame/Android/obb/com.example.big/main.1.com.example.big.obb" to "main.1.com.example.big.obb"),
            planned.layout.obb,
        )
        assertEquals(370_000L, planned.outputBytes)
        assertEquals(220_000L, planned.sizes["BigGame/Big.apk"])
    }

    @Test
    fun `a release that brings save data is refused before anything is read out of it`() {
        val contents = ReleaseArchive(password).read(dataVolumes(), "com.example.beat")

        val refused = contents as? ReleaseContents.Refused
        assertTrue("save data should be refused, was: $contents", refused != null)
        assertContains(refused!!.reason, "Android/data")
        assertContains(refused.reason, "Nothing was changed")
    }

    @Test
    fun `a wrong password fails the job rather than refusing the release, and never repeats the password`() {
        val failure = runCatching { ReleaseArchive("not-the-password").read(sheetVolumes(), "com.example.big") }
            .exceptionOrNull()

        assertTrue("expected a failure, was: $failure", failure is ReleaseFormatException)
        assertContains(failure!!.message!!, "password")
        assertFalse("the password must not appear in a message", failure.message!!.contains("not-the-password"))
    }

    @Test
    fun `a release whose bytes are not all there fails, instead of reading as an empty or other archive`() {
        val parts = sheetVolumes()
        val shifted = parts.filterIndexed { index, _ -> index != 1 }

        val failure = runCatching { ReleaseArchive(password).read(shifted, "com.example.big") }.exceptionOrNull()

        assertTrue("a short archive must not read as a valid one, was: $failure", failure is ReleaseFormatException)
        assertContains(failure!!.message!!.lowercase(), "download")
    }

    @Test
    fun `a part that is not on the disk at all is named as missing, not as a password problem`() {
        val parts = sheetVolumes()
        val absent = File(temp.newFolder("half-a-download"), parts[1].name)
        val withoutOne = parts.mapIndexed { index, file -> if (index == 1) absent else file }

        val failure = runCatching { ReleaseArchive(password).read(withoutOne, "com.example.big") }.exceptionOrNull()

        assertTrue("was: $failure", failure is ReleaseFormatException)
        val message = failure!!.message.orEmpty()
        assertContains(message, "missing")
        assertContains(message, parts[1].name)
        assertFalse("a short download is not a wrong password: $message", message.contains("password"))
    }

    @Test
    fun `without a sheet the usual names decide, and the sizes come from the header`() {
        val file = archive(
            linkedMapOf(
                "Game.apk" to bytes(1_000),
                "com.example.one/main.1.com.example.one.obb" to bytes(2_000),
                "cover.jpg" to bytes(50),
            ),
        )

        val planned = ReleaseArchive("").read(listOf(file), "com.example.one") as? ReleaseContents.Planned

        assertTrue("should be planned, was: $planned", planned != null)
        planned ?: return
        assertEquals("Game.apk", planned.layout.apk)
        assertEquals(mapOf("com.example.one/main.1.com.example.one.obb" to "main.1.com.example.one.obb"), planned.layout.obb)
        assertEquals(listOf("cover.jpg"), planned.layout.skipped)
        // The cover is not written, so it is not part of the room the job needs.
        assertEquals(3_000L, planned.outputBytes)
    }

    @Test
    fun `an install list is recognised at the release's own root, even inside a wrapper folder`() {
        val file = archive(
            linkedMapOf(
                "BigGame/install.txt" to "adb install \"Big.apk\"".toByteArray(),
                "BigGame/Big.apk" to bytes(900),
            ),
        )

        val planned = ReleaseArchive("").read(listOf(file), "com.example.two") as? ReleaseContents.Planned

        assertEquals("the sheet should have been read, was: $planned", "BigGame/Big.apk", planned?.layout?.apk)
    }

    @Test
    fun `an install list deeper inside the release is a file, not a list of commands`() {
        val file = archive(
            linkedMapOf(
                "Game.apk" to bytes(500),
                // The game's own data folder happens to hold a file of that name.
                "com.example.three/install.txt" to "not a command list at all".toByteArray(),
                "com.example.three/main.1.com.example.three.obb" to bytes(600),
            ),
        )

        val planned = ReleaseArchive("").read(listOf(file), "com.example.three") as? ReleaseContents.Planned

        assertTrue("the names should still decide, was: $planned", planned != null)
        assertEquals("Game.apk", planned?.layout?.apk)
    }

    @Test
    fun `an install list that is empty says nothing, so the release is not installed by guesswork`() {
        val file = archive(
            linkedMapOf(
                "install.txt" to "   \n".toByteArray(),
                "Game.apk" to bytes(500),
            ),
        )

        val refused = ReleaseArchive("").read(listOf(file), "com.example.four") as? ReleaseContents.Refused

        assertTrue("an empty list must not be read as 'nothing to do', was: $refused", refused != null)
        assertContains(refused!!.reason, "Nothing was changed")
    }

    @Test
    fun `an install list too big to read is refused rather than read halfway`() {
        val file = archive(
            linkedMapOf(
                "install.txt" to ByteArray(1024 * 1024 + 1),
                "Game.apk" to bytes(500),
            ),
        )

        val refused = ReleaseArchive("").read(listOf(file), "com.example.five") as? ReleaseContents.Refused

        assertTrue("an oversized list should be refused, was: $refused", refused != null)
        assertContains(refused!!.reason.lowercase(), "install list")
    }

    @Test
    fun `an install list naming a file the archive does not hold is refused`() {
        val file = archive(
            linkedMapOf(
                "install.txt" to "adb install \"Missing.apk\"".toByteArray(),
                "Game.apk" to bytes(500),
            ),
        )

        val refused = ReleaseArchive("").read(listOf(file), "com.example.six") as? ReleaseContents.Refused

        assertTrue("a name the archive does not hold must not be guessed past, was: $refused", refused != null)
        assertContains(refused!!.reason, "Nothing was changed")
    }

    @Test
    fun `a package name the catalog should not have given is refused before the archive is opened`() {
        val file = archive(linkedMapOf("Game.apk" to bytes(10)))

        val refused = ReleaseArchive("").read(listOf(file), "not a package name!") as? ReleaseContents.Refused

        assertTrue("was: $refused", refused != null)
        assertContains(refused!!.reason, "package name")
    }
}
