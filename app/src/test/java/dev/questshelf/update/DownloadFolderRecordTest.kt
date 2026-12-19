package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadFolderRecordTest {

    private val apk = RemoteFile(url = "http://pc/beat/beat-1.0.apk", name = "beat.apk", size = 1000, sha256 = "AB12")
    private val obb = RemoteFile(url = "http://pc/beat/main.10.com.beat.game.obb", size = 5000)
    private val game = Game(
        id = "beat",
        title = "Beat",
        packageName = "com.beat.game",
        versionCode = 10,
        apks = listOf(apk),
        obbs = listOf(obb),
    )

    private val record = DownloadFolderRecord.recordFor(game)

    @Test
    fun theRecordOfAnEntryMatchesThatEntry() {
        assertTrue(DownloadFolderRecord.matches(record, game))
        // Only what decides the files counts: a new title or description changes nothing.
        assertTrue(DownloadFolderRecord.matches(record, game.copy(title = "Beat!", description = "new")))
    }

    @Test
    fun anyChangeToTheFilesOrVersionIsAnotherEntry() {
        val changed = listOf(
            game.copy(versionCode = 11),
            game.copy(packageName = "com.beat.other"),
            game.copy(apks = listOf(apk.copy(url = "http://pc/beat/beat-1.1.apk"))),
            game.copy(apks = listOf(apk.copy(size = 1001))),
            game.copy(apks = listOf(apk.copy(sha256 = "CD34"))),
            game.copy(apks = listOf(apk.copy(sha256 = null))),
            game.copy(apks = listOf(apk.copy(name = "beat2.apk"))),
            game.copy(obbs = listOf(obb.copy(size = 5001))),
            game.copy(obbs = emptyList()),
            game.copy(obbs = listOf(obb, RemoteFile(url = "http://pc/beat/patch.10.com.beat.game.obb", size = 1))),
            // The same file moving from APKs to game data is a different entry.
            game.copy(apks = listOf(apk, obb), obbs = emptyList()),
        )
        for (other in changed) assertFalse("$other matched", DownloadFolderRecord.matches(record, other))
    }

    @Test
    fun checksumCaseAndSpacesAndFileOrderDoNotMatter() {
        val second = RemoteFile(url = "http://pc/beat/split.apk", size = 10)
        val withTwo = game.copy(apks = listOf(apk, second))
        val reordered = game.copy(apks = listOf(second, apk.copy(sha256 = "  ab12 ")))
        assertTrue(DownloadFolderRecord.matches(DownloadFolderRecord.recordFor(withTwo), reordered))
    }

    @Test
    fun aMissingOrUnreadableRecordNeverMatches() {
        assertFalse(DownloadFolderRecord.matches(null, game))
        assertNull(DownloadFolderRecord.decode("not json"))
        assertNull(DownloadFolderRecord.decode("{\"packageName\": 3}"))
        assertNull(DownloadFolderRecord.decode(""))
    }

    @Test
    fun theRecordSurvivesARoundTrip() {
        assertEquals(record, DownloadFolderRecord.decode(DownloadFolderRecord.encode(record)))
    }

    @Test
    fun aFolderIsStaleOnlyIfItHoldsFilesOfAnotherEntry() {
        val files = listOf("beat.apk.part")
        assertFalse("matching record", DownloadFolderRecord.isStale(record, game, files))
        assertTrue("other version", DownloadFolderRecord.isStale(record, game.copy(versionCode = 11), files))
        assertTrue("files without a record", DownloadFolderRecord.isStale(null, game, files))
        // Nothing in it but the record (or its temporary file): there is nothing to throw away.
        assertFalse(DownloadFolderRecord.isStale(null, game, emptyList()))
        assertFalse(
            DownloadFolderRecord.isStale(
                record,
                game.copy(versionCode = 11),
                listOf(DownloadFolderRecord.FILE_NAME, DownloadFolderRecord.TEMP_NAME),
            ),
        )
    }

    @Test
    fun theRecordNameCanNeverBeACatalogFileName() {
        val hostile = RemoteFile(url = "http://pc/x", name = DownloadFolderRecord.FILE_NAME)
        assertFalse(hostile.fileName == DownloadFolderRecord.FILE_NAME)
        assertFalse(hostile.fileName.startsWith("."))
    }
}
