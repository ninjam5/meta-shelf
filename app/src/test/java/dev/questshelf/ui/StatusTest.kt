package dev.questshelf.ui

import dev.questshelf.data.Game
import org.junit.Assert.assertEquals
import org.junit.Test

class StatusTest {

    private fun game(versionCode: Long) =
        Game(id = "echo", title = "Echo Caverns", packageName = "com.deepwell.echocaverns", versionCode = versionCode)

    @Test
    fun withoutArchivesTheStatusIsAsBefore() {
        assertEquals(InstallStatus.NotInstalled, statusOf(game(5), emptyMap()))
        assertEquals(InstallStatus.Installed, statusOf(game(5), mapOf("com.deepwell.echocaverns" to 5L)))
        assertEquals(InstallStatus.Installed, statusOf(game(5), mapOf("com.deepwell.echocaverns" to 6L)))
        assertEquals(InstallStatus.UpdateAvailable, statusOf(game(5), mapOf("com.deepwell.echocaverns" to 4L)))
    }

    @Test
    fun anArchivedTitleIsArchivedNotUninstalled() {
        val archived = mapOf("com.deepwell.echocaverns" to 5L)
        assertEquals(InstallStatus.Archived, statusOf(game(5), emptyMap(), archived))
        assertEquals(InstallStatus.Archived, statusOf(game(7), emptyMap(), archived))
    }

    @Test
    fun anOlderCatalogVersionCannotRestoreTheArchive() {
        val archived = mapOf("com.deepwell.echocaverns" to 5L)
        assertEquals(InstallStatus.ArchivedCatalogOlder, statusOf(game(4), emptyMap(), archived))
    }

    @Test
    fun anUnknownCatalogVersionIsOfferedAsARestore() {
        // 0 means the catalog does not say; Android decides, and a refusal explains itself.
        assertEquals(InstallStatus.Archived, statusOf(game(0), emptyMap(), mapOf("com.deepwell.echocaverns" to 5L)))
    }

    @Test
    fun aNewerEntryThatIsNotOfferedIsNotAnUpdate() {
        // Game data without an app file, for a game QuestShelf did not install: the job would refuse it.
        val installed = mapOf("com.deepwell.echocaverns" to 4L)
        assertEquals(InstallStatus.Installed, statusOf(game(5), installed, notOffered = setOf("echo")))
        // Another entry's refusal does not change this one.
        assertEquals(InstallStatus.UpdateAvailable, statusOf(game(5), installed, notOffered = setOf("orbit")))
        // Not installed: nothing to offer or refuse as an update.
        assertEquals(InstallStatus.NotInstalled, statusOf(game(5), emptyMap(), notOffered = setOf("echo")))
    }

    @Test
    fun anInstalledPackageWinsOverAStaleArchiveRecord() {
        val archived = mapOf("com.deepwell.echocaverns" to 5L)
        assertEquals(InstallStatus.Installed, statusOf(game(5), mapOf("com.deepwell.echocaverns" to 5L), archived))
    }
}
