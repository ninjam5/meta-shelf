package dev.questshelf

import dev.questshelf.unpack.ReleaseLayout
import dev.questshelf.unpack.releaseLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that decides what a release means, taken from what the Windows client does with the same
 * archives. Refusals are as important as plans here: a release that needs something QuestShelf cannot
 * do must be turned down whole, before a single file is written.
 */
class ReleaseLayoutTest {

    private val pkg = "com.example.beat"

    private fun planned(vararg entries: String, packageName: String = pkg): ReleaseLayout.Planned =
        when (val layout = releaseLayout(entries.toList(), packageName)) {
            is ReleaseLayout.Planned -> layout
            is ReleaseLayout.Refused -> throw AssertionError("refused: ${layout.reason}")
        }

    private fun refused(vararg entries: String, packageName: String = pkg): String {
        val layout = releaseLayout(entries.toList(), packageName)
        assertTrue("was planned: $layout", layout is ReleaseLayout.Refused)
        return (layout as ReleaseLayout.Refused).reason
    }

    @Test
    fun `the app is the apk at the release's own root and the package folder holds game data`() {
        val plan = planned("BeatGame.apk", "$pkg/main.1.$pkg.obb", "cover.jpg")
        assertEquals("BeatGame.apk", plan.apk)
        assertEquals(mapOf("$pkg/main.1.$pkg.obb" to "main.1.$pkg.obb"), plan.obb)
        assertEquals(listOf("cover.jpg"), plan.skipped)
    }

    @Test
    fun `a wrapper folder named after the release is not part of any path`() {
        val plan = planned(
            "Beat Game v12 -VRP/BeatGame.apk",
            "Beat Game v12 -VRP/$pkg/main.1.$pkg.obb",
            "Beat Game v12 -VRP/cover.jpg",
        )
        assertEquals("Beat Game v12 -VRP/BeatGame.apk", plan.apk)
        assertEquals(listOf("main.1.$pkg.obb"), plan.obb.values.toList())
        assertEquals(listOf("Beat Game v12 -VRP/cover.jpg"), plan.skipped)
    }

    @Test
    fun `the Android slash obb shape is understood too`() {
        val plan = planned("Beat.apk", "Android/obb/$pkg/main.2.$pkg.obb")
        assertEquals(listOf("main.2.$pkg.obb"), plan.obb.values.toList())
    }

    @Test
    fun `a game-data file keeps the spelling the release gave it`() {
        val plan = planned("Beat.apk", "$pkg/MAIN.1.$pkg.OBB")
        assertEquals(listOf("MAIN.1.$pkg.OBB"), plan.obb.values.toList())
    }

    @Test
    fun `backslashes inside the archive are ordinary separators`() {
        val plan = planned("Beat.apk", "$pkg\\main.1.$pkg.obb")
        assertEquals(listOf("main.1.$pkg.obb"), plan.obb.values.toList())
    }

    @Test
    fun `a release that installs itself with a command list is turned down`() {
        val reason = refused("Beat.apk", "install.txt", "$pkg/main.1.$pkg.obb")
        assertTrue("says what: $reason", reason.contains("install.txt"))
        assertTrue("says nothing was changed: $reason", reason.contains("Nothing was changed"))
    }

    @Test
    fun `a command list deeper in the release is not the release's own`() {
        assertEquals("Beat.apk", planned("Beat.apk", "docs/install.txt").apk)
    }

    @Test
    fun `a release with save data it cannot place is turned down`() {
        val reason = refused("Beat.apk", "Android/data/$pkg/files/save.dat")
        assertTrue("says which kind: $reason", reason.contains("Android/data"))
    }

    @Test
    fun `a release with no app is turned down`() {
        val reason = refused("readme.txt", "$pkg/main.1.$pkg.obb")
        assertTrue(reason.contains("apk"))
    }

    @Test
    fun `a release with two apps at its top is turned down rather than guessed at`() {
        val reason = refused("Beat.apk", "BeatExtra.apk", "$pkg/main.1.$pkg.obb")
        assertTrue("says how many: $reason", reason.contains("2"))
    }

    @Test
    fun `an app in a folder is not the release's app`() {
        assertTrue(refused("apk/Beat.apk", "$pkg/main.1.$pkg.obb").contains("apk"))
    }

    @Test
    fun `game data kept in folders inside the package folder cannot be placed`() {
        val reason = refused("Beat.apk", "$pkg/extra/main.1.$pkg.obb")
        assertTrue("says why: $reason", reason.contains("folders"))
    }

    @Test
    fun `another package's folder is left inside, not installed as this game's data`() {
        val plan = planned("Beat.apk", "com.other/main.1.com.other.obb")
        assertEquals(emptyMap<String, String>(), plan.obb)
        assertEquals(listOf("com.other/main.1.com.other.obb"), plan.skipped)
    }

    @Test
    fun `two game-data files with one name cannot both be placed`() {
        assertTrue(
            refused("Beat.apk", "$pkg/main.1.obb", "Android/obb/$pkg/main.1.obb").contains("same name"),
        )
    }

    @Test
    fun `nothing at all is not a release`() {
        assertTrue(refused().contains("no files"))
        assertTrue(refused("", "  ").contains("no files"))
    }

    @Test
    fun `the package name the catalog gave is checked before anything is placed`() {
        val reason = refused("Beat.apk", "not a package!/main.1.obb", packageName = "not a package!")
        assertTrue("says which one: $reason", reason.contains("package name"))
    }

    @Test
    fun `an archive inside the release is turned down, not left inside`() {
        val reason = refused("Beat.apk", "$pkg/main.1.$pkg.obb", "data.7z")
        assertTrue("says which file: $reason", reason.contains("data.7z"))
        assertTrue("says what was changed: $reason", reason.contains("Nothing was changed"))
    }
}
