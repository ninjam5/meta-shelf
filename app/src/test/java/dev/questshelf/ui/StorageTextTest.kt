package dev.questshelf.ui

import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchiveResult
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.data.Game
import dev.questshelf.install.LedgerSource
import dev.questshelf.storage.AppSize
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageTextTest {

    private val mb = 1024L * 1024

    @Test
    fun sizeBreakdownLeavesOutZeroParts() {
        assertEquals("App 12.0 MB", sizeBreakdown(AppSize(12 * mb, 0, 0, exact = false)))
        assertEquals("App 12.0 MB  ·  Game data 30.0 MB", sizeBreakdown(AppSize(12 * mb, 0, 30 * mb, exact = false)))
        assertEquals("App 12.0 MB", sizeBreakdown(AppSize(12 * mb, 0, 0, exact = true)))
        assertEquals("App 12.0 MB  ·  Saves and data 2.0 MB", sizeBreakdown(AppSize(12 * mb, 2 * mb, 0, exact = true)))
        assertEquals("", sizeBreakdown(AppSize(0, 0, 0, exact = true)))
    }

    @Test
    fun appNameListIsCappedWithACount() {
        assertEquals("•  A\n•  B", appNameList(listOf("A", "B")))
        // Up to six names are shown in full; past that five and a count, so it never ends in "and 1 more".
        assertEquals(6, appNameList(listOf("A", "B", "C", "D", "E", "F")).lines().size)
        val long = appNameList(listOf("A", "B", "C", "D", "E", "F", "G", "H")).lines()
        assertEquals(listOf("•  A", "•  B", "•  C", "•  D", "•  E", "•  and 3 more"), long)
    }

    // ---- archive outcomes (F6) ----

    @Test
    fun anArchiveOutcomeIsShownAsWhatItIs() {
        val record = ArchivedApp(packageName = "com.example.game", label = "Game", versionCode = 1, archivedAt = 0, finished = true)
        assertEquals(NoticeKind.Success, archiveNoticeKind(ArchiveResult.Archived(record, "archived")))
        assertEquals(NoticeKind.Success, archiveNoticeKind(ArchiveResult.KeptDataDeleted("deleted")))
        for (result in listOf(
            ArchiveResult.Unverified("removed, not confirmed"),
            ArchiveResult.NotKept("removed, not kept"),
            ArchiveResult.KeptDataPartlyDeleted("partly"),
            ArchiveResult.Failed("failed"),
            ArchiveResult.Refused("not allowed"),
        )) {
            assertEquals(result.toString(), NoticeKind.Problem, archiveNoticeKind(result))
        }
    }

    // ---- download folders and their tasks (F16) ----

    private val game = Game(id = "echo", title = "Echo Caverns", packageName = "com.deepwell.echocaverns")

    private fun task(state: TaskState, job: JobKind = JobKind.Install, stopping: Boolean = false) =
        GameTask(game, state, stopping = stopping, job = job)

    @Test
    fun aFolderWithoutATaskIsAPlainDelete() {
        val offer = folderOffer(null)
        assertTrue(offer.canDelete)
        assertFalse(offer.busy)
        assertFalse(offer.canPause)
        assertFalse(offer.isUpdate)
        assertNull(offer.status)
        assertTrue(folderOffer(task(TaskState.Done)).canDelete)
    }

    @Test
    fun noDeleteWhileTheInstallIsUnderWay() {
        val installing = listOf(
            TaskState.WaitingForInstall("Orbit Golf"),
            TaskState.HandingOver(10, 100),
            TaskState.Installing,
            TaskState.PlacingData(1, 2, 10, 100),
            TaskState.Finishing(FinishStep.RemovingOldData),
            TaskState.Finishing(FinishStep.CleaningUp),
            TaskState.Finishing(FinishStep.ConfirmingInstall),
        )
        for (state in installing) {
            val offer = folderOffer(task(state, JobKind.Update))
            assertFalse("Delete offered while $state", offer.canDelete)
            assertTrue(offer.busy)
            assertTrue(offer.inUseByInstall)
            assertEquals(FOLDER_IN_USE_BY_INSTALL, offer.whyNoDelete)
            assertFalse(offer.canPause)
        }
    }

    @Test
    fun noDeleteWhileTheTaskIsStopping() {
        val offer = folderOffer(task(TaskState.Downloading(1, 2, 3), stopping = true))
        assertFalse(offer.canDelete)
        assertFalse(offer.inUseByInstall)
        assertEquals(FOLDER_STOPPING, offer.whyNoDelete)
    }

    @Test
    fun aRunningDownloadCanBeDeletedOrPausedAndIsMarkedBusy() {
        val running = listOf(
            TaskState.Preparing(PrepStep.Planning),
            TaskState.WaitingForDownload("Orbit Golf", 1),
            TaskState.Checking(1, 2, CheckKind.GameData),
            TaskState.Checking(0, -1, CheckKind.App),
            TaskState.Downloading(1, 2, 3),
            TaskState.Verifying(1, 2, "echo.apk"),
        )
        for (state in running) {
            val offer = folderOffer(task(state))
            assertTrue("no Delete while $state", offer.canDelete)
            assertTrue(offer.canPause)
            assertTrue(offer.busy)
            assertEquals(shortTaskLabel(state), offer.status)
            assertNull(offer.whyNoDelete)
        }
    }

    @Test
    fun aStoppedTaskCanBeDeletedAndAnUpdateSaysSo() {
        for (state in listOf(TaskState.Paused(1, 2), TaskState.ReadyToInstall(ReadyWhy.Stopped), TaskState.Failed("x", blocked = true))) {
            val offer = folderOffer(task(state, JobKind.Update))
            assertTrue(offer.canDelete)
            assertFalse(offer.busy)
            assertFalse(offer.canPause)
            assertTrue(offer.isUpdate)
        }
        assertFalse(folderOffer(task(TaskState.Paused(1, 2), JobKind.Restore)).isUpdate)
        // A failure is not summed up on Storage; its reason is on the Downloads page.
        assertNull(folderOffer(task(TaskState.Failed("x"))).status)
        assertEquals("Paused", folderOffer(task(TaskState.Paused(1, 2))).status)
    }

    @Test
    fun aDeleteThatNoLongerAppliesSaysWhy() {
        val inUse = folderNotDeletedText("Echo Caverns", folderOffer(task(TaskState.Installing)))
        assertEquals("The download of Echo Caverns was not deleted: the install is using it now.", inUse)
        val stopping = folderNotDeletedText("Echo Caverns", folderOffer(task(TaskState.Downloading(1, 2, 3), stopping = true)))
        assertTrue(stopping, stopping.contains("not deleted"))
    }

    // ---- what the page claims before it knows ----

    @Test
    fun aMissingSizeIsOnlySaidToComeWhenSomethingBringsIt() {
        val coming = "Size not known yet: it is measured once the scan finishes"
        assertEquals(coming, missingSizeText(measuring = false, scanning = true, source = LedgerSource.Fresh))
        assertEquals(coming, missingSizeText(measuring = false, scanning = false, source = LedgerSource.Saved))
        assertEquals(coming, missingSizeText(measuring = false, scanning = false, source = LedgerSource.None))
        assertEquals(coming, missingSizeText(measuring = false, scanning = true, source = LedgerSource.ScanFailed))
        assertEquals(
            "Size not known: the list of installed apps could not be checked",
            missingSizeText(measuring = true, scanning = false, source = LedgerSource.ScanFailed),
        )
        assertEquals("Size not known yet: measuring now", missingSizeText(measuring = true, scanning = false, source = LedgerSource.Fresh))
        assertEquals("Size could not be measured", missingSizeText(measuring = false, scanning = false, source = LedgerSource.Fresh))
    }

    @Test
    fun nothingToCleanUpIsOnlySaidWhenLeftoversWereLookedFor() {
        assertEquals(CleanupEmpty("No unfinished downloads or leftover game data to clean up.", mayJoke = true), cleanupEmpty(LedgerSource.Fresh))
        for (source in listOf(LedgerSource.None, LedgerSource.Saved, LedgerSource.ScanFailed)) {
            val empty = cleanupEmpty(source)
            assertFalse(empty.text, empty.text.contains("leftover game data to clean up"))
            assertFalse(empty.mayJoke)
        }
    }

    // ---- uninstalling (F30) ----

    @Test
    fun anUninstallThatWorkedIsConfirmedPlainly() {
        assertEquals("Echo Caverns is uninstalled.", uninstalledText(listOf("Echo Caverns")))
        assertEquals("2 apps are uninstalled: Echo Caverns and Orbit Golf.", uninstalledText(listOf("Echo Caverns", "Orbit Golf")))
        assertEquals("3 apps are uninstalled: A, B and C.", uninstalledText(listOf("A", "B", "C")))
        assertEquals("Uninstalling", UninstallMark.Uninstalling.label)
        assertTrue(UninstallMark.Uninstalling.detail.contains("system prompt"))
    }
}
