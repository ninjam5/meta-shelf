package dev.questshelf

import dev.questshelf.data.VrpList
import dev.questshelf.data.VrpMirror
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

/**
 * The parser against the real document, not a sketch of it: `app/src/test/resources/vrp/` holds the
 * list as the mirror actually published it (2,649 rows, 320 KB). Invented rows prove the rules; this
 * proves the rules cover what exists. Re-copy it from `meta.7z` if the numbers below ever move — the
 * point is that nothing is dropped on the way in.
 */
class VrpListFixtureTest {

    private val mirror = VrpMirror(VrpMirror.DEFAULT_BASE_URL, VrpMirror.DEFAULT_API_KEY, VrpMirror.DEFAULT_USER_AGENT)

    private val list by lazy { File("src/test/resources/vrp/VRP-GameList.txt").readText(Charsets.UTF_8) }

    private val catalog by lazy { VrpList.parse(list, mirror) }

    @Test
    fun everyPublishedReleaseSurvivesTheWayIn() {
        assertEquals(VrpList.CATALOG_NAME, catalog.name)
        assertEquals("not one row may be lost", 2649, catalog.games.size)
        assertTrue(catalog.games.all { it.isValid })
        assertEquals("every release needs its own download folder", 2649, catalog.games.map { it.safeId.lowercase() }.distinct().size)
        assertEquals("a game id must not contain a path separator", 2649, catalog.games.map { it.id }.distinct().size)
    }

    @Test
    fun everyFileIsVolumeOneOfItsOwnRelease() {
        for (game in catalog.games) {
            val file = game.apks.single()
            assertTrue(game.id, file.url.startsWith(VrpMirror.DEFAULT_BASE_URL))
            assertTrue(game.id, file.url.matches(Regex("https://go\\.srcdl1\\.xyz/[0-9a-f]{32}/[0-9a-f]{32}\\.7z\\.001")))
            assertEquals(game.id, file.url.substringAfterLast('/'), file.fileName)
            assertEquals("no OBB is known before the archive is opened", emptyList<Any>(), game.obbs)
        }
    }

    @Test
    fun sizesComeFromTheListAndDatesArePlainIsoDates() {
        val dates = Pattern.compile("\\d{4}-\\d{2}-\\d{2}")
        assertEquals(2649, catalog.games.count { dates.matcher(it.updatedAt ?: "").matches() })
        val largest = catalog.games.maxByOrNull { it.totalBytes }!!
        assertEquals("Puzzling Places", largest.title)
        assertEquals(57412L * 1024 * 1024, largest.totalBytes)
        assertEquals("the rows that carry no size stay unknown", 57, catalog.games.count { it.totalBytes == 0L })
    }

    @Test
    fun theSameReleaseAlwaysGetsTheSameFolder() {
        // Ids are the download folder name and the key of anything remembered, so a refresh must not
        // move a half-finished download. Parse twice; nothing may have moved.
        assertEquals(catalog.games.map { it.id to it.apks.single().url }, VrpList.parse(list, mirror).games.map { it.id to it.apks.single().url })
    }
}
