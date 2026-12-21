package dev.questshelf

import dev.questshelf.data.CatalogFormatException
import dev.questshelf.data.PackageNames
import dev.questshelf.data.VrpList
import dev.questshelf.data.VrpMirror
import dev.questshelf.data.sanitizeCatalog
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The mirror's list is untrusted input that becomes download addresses, and its format is written by
 * somebody else. The cases below are the ones that would do silent damage: a column that moved, a
 * version code that is not a number, a size that is really a guess.
 */
class VrpListTest {

    private val mirror = VrpMirror("https://go.srcdl1.xyz/", "a-key", "rclone/v1.70")

    /** The real header, copied from the live list. */
    private val header =
        "\uFEFFGame Name;Release Name;Package Name;Version Code;Last Updated;Size (MB);Downloads;Rating;Rating Count"

    private fun parse(vararg rows: String) = VrpList.parse((listOf(header) + rows).joinToString("\n"), mirror)

    @Test
    fun theNoteForAReleaseBecomesThatEntryDescriptionAndNothingElseGetsOne() {
        // The list has no description column. What the Windows client shows as a release's text is its
        // note file from the same archive, named after the release - and only 458 of the live list's
        // 3,085 rows have one, so "no description" has to stay the ordinary answer, not a guess.
        val one = "One;One v1+1.0 -VRP;com.example.one;1;2026-01-02 10:00 UTC;4;0;0;0"
        val two = "Two;Two v2+2.0 -VRP;com.example.two;2;2026-01-02 10:00 UTC;4;0;0;0"
        val notes = mapOf("One v1+1.0 -VRP" to "A small game about boxes.")

        val catalog = VrpList.parse(listOf(header, one, two).joinToString("\n"), mirror, notes)

        assertEquals("A small game about boxes.", catalog.games.first { it.packageName == "com.example.one" }.description)
        assertEquals("", catalog.games.first { it.packageName == "com.example.two" }.description)
    }

    @Test
    fun readsARealRowIntoADownload() {
        val catalog = parse(
            "BattleGlide;BattleGlide v52+0.4.0 -VRP;com.bigscreen.battleglide;52;2025-11-04 18:22 UTC;1412;31;4.5;12",
        )
        val game = catalog.games.single()
        assertEquals("BattleGlide", game.title)
        assertEquals("com.bigscreen.battleglide", game.packageName)
        assertTrue(game.packageName, PackageNames.isValid(game.packageName))
        assertEquals(52L, game.versionCode)
        assertEquals("2025-11-04", game.updatedAt)
        assertEquals(1412L * 1024 * 1024, game.totalBytes)

        // One file, and it is volume one of the release: the hash is the one Rookie itself asks for.
        val file = game.apks.single()
        val hash = "fde5c156e1c0923a6d6aa230c7d82b26"
        assertEquals("https://go.srcdl1.xyz/$hash/$hash.7z.001", file.url)
        assertEquals("$hash.7z.001", file.fileName)
        assertTrue(file.isValid)
        assertTrue("the folder name says what it is: $game.id", game.id.startsWith("com.bigscreen.battleglide@52-"))
    }

    @Test
    fun everyRowItAcceptsPassesTheGamesOwnCheck() {
        val catalog = parse(
            "Good;Good v1 -VRP;com.example.good;10;2025-01-02 03:04 UTC;20;1;0;0",
            "No size;No size v1 -VRP;com.example.nosize;3;;0;0;0;0",
        )
        assertTrue(catalog.games.all { it.isValid })
        assertEquals(2, catalog.games.size)
        assertEquals("an unknown size stays unknown, never guessed up", 0L, catalog.games[1].totalBytes)
    }

    @Test
    fun columnsAreFoundByNameNotByPosition() {
        // The same row, columns swapped around and one unknown column added: same library.
        val text = "\uFEFFRating;Version Code;Game Name;Release Name;Package Name;Whatever;Size (MB);Last Updated\n" +
            "4.5;52;BattleGlide;BattleGlide v52+0.4.0 -VRP;com.bigscreen.battleglide;ignored;1412;2025-11-04 18:22 UTC"
        val game = VrpList.parse(text, mirror).games.single()
        assertEquals("BattleGlide", game.title)
        assertEquals(52L, game.versionCode)
        assertEquals(1412L * 1024 * 1024, game.totalBytes)
        assertEquals("2025-11-04", game.updatedAt)
    }

    @Test
    fun aMissingColumnStopsTheWholeListInsteadOfHalfReadingIt() {
        val text = "Game Name;Release Name;Package Name;Last Updated;Size (MB);Downloads\n" +
            "A;A v1;com.example.a;2025-01-01 00:00 UTC;10;1"
        try {
            VrpList.parse(text, mirror)
            fail("a list with no version code column must not be shown")
        } catch (e: CatalogFormatException) {
            assertTrue(e.message, e.message!!.contains("version code"))
        }
    }

    @Test
    fun anEmptyListOrAListWithNoRowsSaysSo() {
        assertTrue(listOf("", "   ", "\n\n").all { blank ->
            runCatching { VrpList.parse(blank, mirror) }.exceptionOrNull() is CatalogFormatException
        })
        val onlyHeader = runCatching { VrpList.parse(header, mirror) }
        assertTrue(onlyHeader.exceptionOrNull() is CatalogFormatException)
        val noRows = runCatching { VrpList.parse(header + "\nBad Row v1;only;five", mirror) }
        assertTrue(noRows.exceptionOrNull() is CatalogFormatException)
        assertTrue(
            noRows.exceptionOrNull()?.message,
            noRows.exceptionOrNull()!!.message!!.contains("no usable rows"),
        )
    }

    @Test
    fun aRowThatCannotBecomeADownloadIsDroppedAndTheRestSurvive() {
        val good = "Good;Good v1 -VRP;com.example.good;10;2025-01-02 03:04 UTC;20;1;0;0"
        val cases = listOf(
            "No version;No version -VRP;com.example.n;not-a-number;2025-01-02 03:04 UTC;5;0;0;0" to "a version code that is not a number",
            "Blank game;;com.example.blank;5;2025-01-02 03:04 UTC;5;0;0;0" to "a blank release name",
            "Bad pkg;Bad pkg v1;com exam;5;2025-01-02 03:04 UTC;5;0;0;0" to "a package name with a space",
            "Bad pkg;Bad pkg v1;com/foo;5;2025-01-02 03:04 UTC;5;0;0;0" to "a package name with a slash",
            "One word;One word v1;single;5;2025-01-02 03:04 UTC;5;0;0;0" to "a package name with no dot",
            "Short row;short;row" to "a row with fewer fields than the header",
        )
        for ((bad, why) in cases) {
            val catalog = parse(bad, good)
            assertEquals("$why left a row behind", listOf("Good"), catalog.games.map { it.title })
        }
    }

    @Test
    fun aDateStampLosesItsTimeAndAnythingElseIsNoDate() {
        fun updated(stamp: String) = parse("A;A v1 -VRP;com.example.a;1;$stamp;5;0;0;0").games.single().updatedAt
        assertEquals("2024-03-20", updated("2024-03-20 18:56 UTC"))
        assertNull(updated("03/20/2024"))
        assertNull(updated("yesterday"))
        assertNull(updated(""))
    }

    @Test
    fun twoReleasesOfOneVersionStillGetTheirOwnFolder() {
        val catalog = parse(
            "Puzzling;Puzzling Places full v782 -VRP;com.example.puzzling;782;2026-02-01 00:00 UTC;57412;0;0;0",
            "Puzzling;Puzzling Places update v782 -VRP;com.example.puzzling;782;2026-02-02 00:00 UTC;1834;0;0;0",
        )
        assertEquals(2, catalog.games.size)
        assertEquals(2, catalog.games.map { it.safeId.lowercase() }.distinct().size)
        assertTrue(catalog.games.all { it.safeId.startsWith("com.example.puzzling_782-") })
    }

    @Test
    fun idsAreStableAndDependOnTheReleaseName() {
        val a = VrpList.idFor("com.example.a", 5, "A v5 -VRP")
        assertEquals(a, VrpList.idFor("com.example.a", 5, "A v5 -VRP"))
        assertFalse(a == VrpList.idFor("com.example.a", 5, "A v5 -VRP rebuilt"))
        assertFalse(a == VrpList.idFor("com.example.a", 6, "A v5 -VRP"))
    }

    @Test
    fun releasesOfTheSameGameAllSurviveTheCatalogSanityPass() {
        // sanitizeCatalog drops duplicate ids and duplicate folder names; three releases of one game
        // must all stay, because the Updates page needs the newest and the Library needs the rest.
        val catalog = parse(
            "Same;Same v1 -VRP;com.example.same;1;2025-01-01 00:00 UTC;100;0;0;0",
            "Same;Same v2 -VRP;com.example.same;2;2025-02-01 00:00 UTC;120;0;0;0",
            "Same;Same v2 update -VRP;com.example.same;2;2025-02-02 00:00 UTC;20;0;0;0",
        )
        val clean = sanitizeCatalog(catalog, "https://go.srcdl1.xyz/meta.7z".toHttpUrl())
        assertEquals(3, clean.games.size)
        assertTrue(clean.games.all { it.isValid })
    }
}
