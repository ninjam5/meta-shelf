package dev.questshelf

import dev.questshelf.data.RemoteFile
import dev.questshelf.install.ObbInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ObbInstallerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val pkg = "com.example.game"
    private val obbName = "main.1.com.example.game.obb"

    private fun obbRoot() = File(temp.root, "Android/obb")

    private fun download(content: String): File =
        File(temp.root, "downloads/game/$obbName").apply {
            parentFile!!.mkdirs()
            writeText(content)
        }

    private fun remote(size: Long = 0) = RemoteFile(url = "http://h/$obbName", name = obbName, size = size)

    /** The game data already on the headset from an earlier install. */
    private fun existingData(installer: ObbInstaller): File =
        File(installer.dirFor(pkg), obbName).apply {
            parentFile!!.mkdirs()
            writeText("old data")
        }

    @Test
    fun movesTheFileIntoPlace() {
        val installer = ObbInstaller(obbRoot = { obbRoot() })
        val source = download("new data")
        installer.install(pkg, listOf(remote() to source))

        assertEquals("new data", File(obbRoot(), "$pkg/$obbName").readText())
        assertFalse(source.exists())
    }

    @Test
    fun replacesExistingDataByCopyingWhenItCannotBeMoved() {
        // Moving between the app folder and Android/obb is not always possible; the copy path is used then.
        val installer = ObbInstaller(obbRoot = { obbRoot() }, move = { _, _ -> false })
        val old = existingData(installer)
        val source = download("new data")
        installer.install(pkg, listOf(remote() to source))

        assertEquals("new data", old.readText())
        assertFalse(source.exists())
        assertFalse(File(old.path + ".tmp").exists())
    }

    @Test
    fun theOldDataSurvivesAFailedCopy() {
        val installer = ObbInstaller(obbRoot = { obbRoot() }, move = { _, _ -> false })
        val old = existingData(installer)
        // Something is in the way of the working copy (a folder of the same name), so copying fails.
        File(old.path + ".tmp", "blocker").apply { parentFile!!.mkdirs(); writeText("x") }
        val source = download("new data")

        try {
            installer.install(pkg, listOf(remote() to source))
            fail("expected the copy to fail")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains(obbName))
        }
        assertTrue("the old game data must still be there", old.isFile)
        assertEquals("old data", old.readText())
        assertTrue("the download must be kept for a retry", source.isFile)
    }

    /**
     * Something that the last swap cannot replace: a folder with the target's name, holding
     * the "old game data". Renaming a file over a non-empty folder fails on Windows and Linux.
     */
    private fun unreplaceableTarget(installer: ObbInstaller): File =
        File(installer.dirFor(pkg), obbName).apply {
            mkdirs()
            File(this, "old").writeText("old data")
        }

    private fun installExpectingFailure(installer: ObbInstaller, source: File): IOException {
        try {
            installer.install(pkg, listOf(remote() to source))
        } catch (e: IOException) {
            return e
        }
        fail("expected the swap into place to fail")
        throw AssertionError()
    }

    @Test
    fun aFailedSwapAfterAMovePutsTheDownloadBack() {
        // The default move is a real rename, so the download is only in <name>.tmp when the swap fails.
        val installer = ObbInstaller(obbRoot = { obbRoot() })
        val target = unreplaceableTarget(installer)
        val source = download("new data")

        installExpectingFailure(installer, source)

        assertTrue("the download must be kept for a retry", source.isFile)
        assertEquals("new data", source.readText())
        assertEquals("the old game data must still be there", "old data", File(target, "old").readText())
        assertFalse(File(target.path + ".tmp").exists())
    }

    @Test
    fun aFailedSwapPutsTheDownloadBackByCopyingWhenItCannotBeMovedBack() {
        var moves = 0
        // The first move (into <name>.tmp) is a real rename; moving it back is "not possible".
        val installer = ObbInstaller(obbRoot = { obbRoot() }, move = { from, to -> ++moves == 1 && from.renameTo(to) })
        val target = unreplaceableTarget(installer)
        val source = download("new data")

        installExpectingFailure(installer, source)

        assertTrue("the download must be kept for a retry", source.isFile)
        assertEquals("new data", source.readText())
        assertEquals("old data", File(target, "old").readText())
        assertFalse(File(target.path + ".tmp").exists())
    }

    @Test
    fun aDownloadThatCannotBePutBackIsNeverDeleted() {
        var moves = 0
        lateinit var source: File
        val installer = ObbInstaller(obbRoot = { obbRoot() }, move = { from, to ->
            if (++moves == 1) {
                val moved = from.renameTo(to)
                // Something takes the download's old place, so neither moving nor copying it back works.
                File(source, "in-the-way").apply { parentFile!!.mkdirs(); writeText("x") }
                moved
            } else {
                false
            }
        })
        val target = unreplaceableTarget(installer)
        source = download("new data")

        val error = installExpectingFailure(installer, source)

        val working = File(target.path + ".tmp")
        assertTrue("the only copy of the download was deleted", working.isFile)
        assertEquals("new data", working.readText())
        assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("$obbName.tmp"))
        assertEquals("old data", File(target, "old").readText())
    }

    @Test
    fun deletingGameDataOnlyEverRemovesOnePlainFileInTheGamesFolder() {
        val installer = ObbInstaller(obbRoot = { obbRoot() })
        val dir = installer.dirFor(pkg).apply { mkdirs() }
        val old = File(dir, "main.9.$pkg.obb").apply { writeText("old") }
        val outside = File(temp.root, "Android/keep.txt").apply { writeText("keep") }
        val sibling = File(obbRoot(), "com.other.game/main.1.com.other.game.obb").apply { parentFile!!.mkdirs(); writeText("x") }
        val folder = File(dir, "folder").apply { mkdirs(); File(this, "inside").writeText("x") }

        for (name in listOf("..", ".", "", "../keep.txt", "../../keep.txt", "../com.other.game/main.1.com.other.game.obb", "folder/inside")) {
            try {
                installer.deleteFile(pkg, name)
                fail("'$name' was accepted")
            } catch (e: IOException) {
                // Expected: refused before anything is touched.
            }
        }
        assertFalse("a folder is never deleted", installer.deleteFile(pkg, "folder"))
        assertTrue("a missing file is already gone", installer.deleteFile(pkg, "not-there.obb"))
        assertTrue(installer.deleteFile(pkg, old.name))

        assertFalse(old.exists())
        assertTrue(outside.isFile)
        assertTrue(sibling.isFile)
        assertTrue(File(folder, "inside").isFile)
    }

    @Test
    fun theListingHoldsOnlyFilesWithTheirSizes() {
        val installer = ObbInstaller(obbRoot = { obbRoot() })
        assertTrue("no folder yet", installer.listFiles(pkg).isEmpty())
        val dir = installer.dirFor(pkg).apply { mkdirs() }
        File(dir, obbName).writeText("12345")
        File(dir, "sub").mkdirs()
        val listed = installer.listFiles(pkg)
        assertEquals(listOf(obbName), listed.map { it.name })
        assertEquals(5L, listed.single().size)
    }

    @Test
    fun aMissingDownloadIsAnErrorNotTakenAsAlreadyInPlace() {
        // Whether game data is in place is decided by the update plan, never by a name and size here.
        val installer = ObbInstaller(obbRoot = { obbRoot() })
        File(installer.dirFor(pkg), obbName).apply { parentFile!!.mkdirs(); writeText("old data") }
        try {
            installer.install(pkg, listOf(remote(size = 8) to File(temp.root, "downloads/game/$obbName")))
            fail("a missing download was taken as in place")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("missing"))
        }
    }

    @Test
    fun aPackageNameCannotPointOutsideTheObbFolder() {
        val installer = ObbInstaller(obbRoot = { obbRoot() })
        for (name in listOf("..", ".", "", "a/b", "../data")) {
            try {
                val dir = installer.dirFor(name)
                fail("'$name' was accepted as $dir")
            } catch (e: IOException) {
                // Expected.
            }
        }
    }
}
