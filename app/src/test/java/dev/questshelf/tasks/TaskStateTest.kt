package dev.questshelf.tasks

import dev.questshelf.data.Game
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which states count as busy, stoppable or keeping the download service alive; the steps of a job. Pure. */
class TaskStateTest {

    private val all = listOf(
        TaskState.Preparing(PrepStep.CheckingInstalled),
        TaskState.WaitingForDownload("x", 1),
        TaskState.Checking(0, 1, CheckKind.GameData),
        TaskState.Checking(0, -1, CheckKind.App),
        TaskState.Downloading(0, 1, 0),
        TaskState.Verifying(0, 1, "f"),
        TaskState.Paused(0, 1),
        TaskState.ReadyToInstall(),
        TaskState.WaitingForInstall("x"),
        TaskState.HandingOver(0, 1),
        TaskState.Installing,
        TaskState.PlacingData(1, 1, 0, 1),
        TaskState.Finishing(FinishStep.ConfirmingInstall),
        TaskState.Done,
        TaskState.Failed("x"),
    )

    @Test
    fun busyMeansAJobRuns() {
        val notBusy = all.filterNot { it.isBusy }
        assertEquals(listOf(TaskState.Paused(0, 1), TaskState.ReadyToInstall(), TaskState.Done, TaskState.Failed("x")), notBusy)
    }

    @Test
    fun waitingForAnotherInstallDoesNotKeepTheDownloadServiceRunning() {
        assertFalse(TaskState.WaitingForInstall("x").keepsServiceRunning)
        assertFalse(TaskState.Installing.keepsServiceRunning)
        assertTrue(TaskState.Downloading(0, 1, 0).keepsServiceRunning)
        assertTrue(TaskState.Verifying(0, 1, "f").keepsServiceRunning)
        assertTrue(TaskState.WaitingForDownload("x", 1).keepsServiceRunning)
    }

    @Test
    fun handingOverPlacingDataAndFinishingKeepTheServiceRunning() {
        // A multi-gigabyte copy must not be suspended when the headset is taken off.
        assertTrue(TaskState.HandingOver(0, 1).keepsServiceRunning)
        assertTrue(TaskState.PlacingData(1, 1, 0, 1).keepsServiceRunning)
        for (step in FinishStep.entries) assertTrue(TaskState.Finishing(step).keepsServiceRunning)
        // Waiting on the user is not work.
        assertFalse(TaskState.ReadyToInstall().keepsServiceRunning)
        assertFalse(TaskState.Paused(0, 1).keepsServiceRunning)
        assertFalse(TaskState.Done.keepsServiceRunning)
        assertFalse(TaskState.Failed("x").keepsServiceRunning)
    }

    @Test
    fun nothingStopsOnceTheAppIsInstalledOrDataIsBeingMoved() {
        assertFalse(TaskState.PlacingData(1, 1, 0, 1).canStop)
        for (step in FinishStep.entries) assertFalse(TaskState.Finishing(step).canStop)
        assertTrue(TaskState.Installing.canStop)
        assertTrue(TaskState.Installing.stopsBeforeInstall)
        assertTrue(TaskState.HandingOver(0, 1).stopsBeforeInstall)
        assertFalse(TaskState.Downloading(0, 1, 0).stopsBeforeInstall)
    }

    @Test
    fun aJobListsOnlyTheStepsItRuns() {
        assertEquals(
            listOf(JobStep.CheckData, JobStep.Download, JobStep.CheckApp, JobStep.Install, JobStep.Finish),
            jobSteps(checksData = true, downloads = true, checksApp = true),
        )
        assertEquals(listOf(JobStep.Download, JobStep.Install, JobStep.Finish), jobSteps(false, true, false))
    }

    @Test
    fun theStepTextFollowsTheState() {
        val game = Game(id = "g", title = "G", packageName = "com.example.g")
        val steps = jobSteps(checksData = true, downloads = true, checksApp = true)
        assertEquals("Step 1 of 5: checking game data", stepText(GameTask(game, TaskState.Checking(0, 1, CheckKind.GameData), steps)))
        assertEquals("Step 2 of 5: downloading", stepText(GameTask(game, TaskState.Verifying(0, 1, "f"), steps)))
        assertEquals("Step 3 of 5: checking the app", stepText(GameTask(game, TaskState.Checking(0, -1, CheckKind.App), steps)))
        assertEquals("Step 4 of 5: installing", stepText(GameTask(game, TaskState.PlacingData(1, 1, 0, 1), steps)))
        assertEquals("Step 5 of 5: finishing", stepText(GameTask(game, TaskState.Finishing(FinishStep.CleaningUp), steps)))
        assertNull(stepText(GameTask(game, TaskState.Paused(0, 1), steps)))
        assertNull(stepText(GameTask(game, TaskState.Downloading(0, 1, 0), emptyList())))
    }

    @Test
    fun aPackedReleaseRunsTheUnpackStepBetweenDownloadingAndCheckingTheApp() {
        assertEquals(
            listOf(JobStep.CheckData, JobStep.Download, JobStep.Unpack, JobStep.CheckApp, JobStep.Install, JobStep.Finish),
            jobSteps(checksData = true, downloads = true, checksApp = true, unpacks = true),
        )
        // A library whose files are used exactly as listed never claims a step it does not run.
        assertEquals(
            listOf(JobStep.Download, JobStep.CheckApp, JobStep.Install, JobStep.Finish),
            jobSteps(checksData = false, downloads = true, checksApp = true, unpacks = false),
        )
        val game = Game(id = "g", title = "G", packageName = "com.example.g")
        val steps = jobSteps(checksData = true, downloads = true, checksApp = true, unpacks = true)
        assertEquals("Step 3 of 6: unpacking", stepText(GameTask(game, TaskState.Unpacking(0, 10), steps)))
        // A job that does not unpack says nothing about it, even if the state arrives by mistake.
        assertNull(stepText(GameTask(game, TaskState.Unpacking(0, 10), jobSteps(false, true, true))))
    }

    /**
     * Unpacking sits before the app is checked and before Android is asked for anything: what it has
     * written is in the game's download folder, so a stop and a delete are both still possible, and the
     * task is not ready to install (the app may not be written out yet).
     */
    @Test
    fun unpackingIsAStepThatCanStillBePausedAndWhoseFilesCanStillBeDeleted() {
        val state = TaskState.Unpacking(1, 2)
        assertTrue(state.isBusy)
        assertTrue("it works on files, which is what keeps the service running", state.keepsServiceRunning)
        assertTrue(state.canStop)
        assertFalse(state.stopsBeforeInstall)
        assertNull(deleteRefusal(state, committed = false))
        assertEquals(DeleteRefusal.Installing, deleteRefusal(state, committed = true))
    }
}
