package dev.questshelf

import dev.questshelf.unpack.ReleaseInstructions
import dev.questshelf.unpack.ReleaseLayout
import dev.questshelf.unpack.releaseInstructions
import dev.questshelf.unpack.releaseLayoutFromInstructions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A release's `install.txt`, read as requests rather than as commands. The accepted shapes are what the
 * Windows client runs (`Sideloader.RunADBCommandsFromFile` acts on a line only when it starts with
 * `adb`); everything else is turned down whole, so these tests are mostly about the turn-downs.
 */
class ReleaseInstructionsTest {

    private val pkg = "com.example.beat"
    private val obb = "/sdcard/Android/obb/$pkg"

    private fun sheet(vararg lines: String) = lines.joinToString(System.lineSeparator())

    private fun read(vararg lines: String): ReleaseInstructions = releaseInstructions(sheet(*lines), pkg)

    private fun planned(vararg lines: String): ReleaseInstructions.Planned =
        when (val result = read(*lines)) {
            is ReleaseInstructions.Planned -> result
            is ReleaseInstructions.Refused -> throw AssertionError("refused: ${result.reason}")
        }

    private fun refused(vararg lines: String): String {
        val result = releaseInstructions(sheet(*lines), pkg)
        assertTrue("was planned: $result", result is ReleaseInstructions.Refused)
        return (result as ReleaseInstructions.Refused).reason
    }

    private fun layout(entries: List<String>, vararg lines: String): ReleaseLayout =
        releaseLayoutFromInstructions(entries, pkg, sheet(*lines))

    @Test
    fun `the usual sheet asks for one app and one data file`() {
        val plan = planned(
            "adb wait-for-device",
            "adb shell mkdir -p $obb",
            "adb push main.1.$pkg.obb $obb/",
            "adb install -r BeatGame.apk",
        )
        assertEquals("BeatGame.apk", plan.apk)
        assertEquals(mapOf("main.1.$pkg.obb" to "main.1.$pkg.obb"), plan.data)
        assertTrue("the housekeeping is named: ${plan.ignored}", plan.ignored.containsAll(listOf("wait-for-device", "shell mkdir")))
    }

    @Test
    fun `a remote path that names the file decides the name it gets`() {
        val plan = planned("adb push data.obb $obb/patch.1.$pkg.obb")
        assertEquals(listOf("patch.1.$pkg.obb"), plan.data.values.toList())
    }

    @Test
    fun `save data the app cannot place is turned down`() {
        val reason = refused("adb push save.dat /sdcard/Android/data/$pkg/files/save.dat")
        assertTrue("says which kind: $reason", reason.contains("Android/data"))
    }

    @Test
    fun `a folder QuestShelf does not write is turned down`() {
        val reason = refused("adb push thing.bin /sdcard/Download/thing.bin")
        assertTrue("names the place: $reason", reason.contains("/sdcard/Download/thing.bin"))
    }

    @Test
    fun `game data kept in a folder cannot be placed`() {
        val reason = refused("adb push x.obb $obb/extra/x.obb")
        assertTrue("says why: $reason", reason.contains("folders"))
    }

    @Test
    fun `a command QuestShelf has no answer for turns the whole sheet down`() {
        val reason = refused("adb install -r Beat.apk", "adb shell pm clear $pkg")
        assertTrue("names the command: $reason", reason.contains("shell pm"))
    }

    @Test
    fun `two apps in one sheet is more than one job can do`() {
        assertTrue(refused("adb install -r a.apk", "adb install -r b.apk").contains("two apps"))
    }

    @Test
    fun `an install line that names no apk is turned down`() {
        assertTrue(refused("adb install -r").contains("cannot read"))
    }

    @Test
    fun `a push that is not two words is turned down`() {
        assertTrue(refused("adb push onlyone").contains("does not read"))
    }

    @Test
    fun `lines that are not adb commands are left alone, as the Windows client leaves them`() {
        val plan = planned("this line is a note for a human", "adb install -r Beat.apk")
        assertEquals("Beat.apk", plan.apk)
    }

    @Test
    fun `a sheet with nothing to run is turned down rather than installed empty`() {
        assertTrue(refused("", "   ", "just a note").contains("no commands"))
    }

    @Test
    fun `a path with a space stays one word when it is quoted`() {
        val plan = planned("adb push \"main.1.obb\" \"$obb/\"")
        assertEquals(listOf("main.1.obb"), plan.data.values.toList())
    }

    @Test
    fun `a line with an unbalanced quote is not a command`() {
        assertTrue(refused("adb install -r \"Beat.apk").isNotEmpty())
    }

    @Test
    fun `two data files with one name cannot both be placed`() {
        val reason = refused("adb push a/main.obb $obb/main.obb", "adb push b/main.obb $obb/main.obb")
        assertTrue("says which name: $reason", reason.contains("main.obb"))
    }

    @Test
    fun `a sheet that installs data only is a plan with no app`() {
        val plan = planned("adb push main.1.$pkg.obb $obb/")
        assertNull(plan.apk)
        assertEquals(1, plan.data.size)
    }

    // ---- the sheet and the archive together ----

    @Test
    fun `a file the sheet names is found among the entries as they really are`() {
        val layout = layout(
            listOf("Beat Game v12 -VRP/BeatGame.apk", "Beat Game v12 -VRP/Android/obb/$pkg/main.1.$pkg.obb"),
            "adb push main.1.$pkg.obb $obb/",
            "adb install -r BeatGame.apk",
        )
        val plan = layout as ReleaseLayout.Planned
        assertEquals("Beat Game v12 -VRP/BeatGame.apk", plan.apk)
        assertEquals(
            listOf("Beat Game v12 -VRP/Android/obb/$pkg/main.1.$pkg.obb" to "main.1.$pkg.obb"),
            plan.obb.entries.map { it.key to it.value },
        )
        assertEquals(emptyList<String>(), plan.skipped)
    }

    @Test
    fun `a sheet naming a file the archive does not hold is turned down`() {
        val reason = layout(listOf("BeatGame.apk"), "adb install -r BeatGame.apk", "adb push gone.obb $obb/")
        assertTrue("was: $reason", (reason as ReleaseLayout.Refused).reason.contains("does not hold"))
    }

    @Test
    fun `a file the sheet wants twice is turned down rather than half installed`() {
        val reason = layout(listOf("BeatGame.apk"), "adb install -r BeatGame.apk", "adb push BeatGame.apk $obb/x.obb")
        assertTrue("was: $reason", (reason as ReleaseLayout.Refused).reason.contains("both"))
    }

    @Test
    fun `a name the archive holds twice is not a name to guess at`() {
        val reason = layout(
            listOf("a/main.1.obb", "b/main.1.obb"),
            "adb push main.1.obb $obb/",
        )
        assertTrue("was: $reason", (reason as ReleaseLayout.Refused).reason.contains("does not hold"))
    }

    @Test
    fun `what the sheet does not mention stays inside the archive`() {
        val plan = layout(
            listOf("Beat.apk", "$pkg/main.1.$pkg.obb", "cover.jpg"),
            "adb push main.1.$pkg.obb $obb/",
            "adb install -r Beat.apk",
        ) as ReleaseLayout.Planned
        assertEquals(listOf("cover.jpg"), plan.skipped)
    }

    @Test
    fun `an archive inside the release is turned down on the sheet route too`() {
        val reason = layout(
            listOf("Beat.apk", "extra.7z", "$pkg/main.1.obb"),
            "adb install -r Beat.apk",
            "adb push main.1.obb $obb/",
        )
        assertTrue("was: $reason", (reason as ReleaseLayout.Refused).reason.contains("extra.7z"))
    }

    @Test
    fun `the one entry point follows the sheet when there is one`() {
        val plan = dev.questshelf.unpack.releaseLayout(
            listOf("Beat.apk", "$pkg/main.1.obb", "cover.jpg"),
            pkg,
            sheet("adb install -r Beat.apk", "adb push main.1.obb $obb/"),
        ) as ReleaseLayout.Planned
        assertEquals("Beat.apk", plan.apk)
        assertEquals(listOf("cover.jpg"), plan.skipped)
    }

    @Test
    fun `a release with a sheet that was never read is turned down, not guessed at`() {
        val layout = dev.questshelf.unpack.releaseLayout(
            listOf("Beat.apk", "install.txt"),
            pkg,
            null,
        )
        assertTrue("was: $layout", (layout as ReleaseLayout.Refused).reason.contains("install.txt"))
    }
}
