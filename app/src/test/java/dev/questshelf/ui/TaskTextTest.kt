package dev.questshelf.ui

import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.data.Game
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.JobStep
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.Retry
import dev.questshelf.tasks.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The words for every task state: what the job is doing right now, never a guess. Pure. */
class TaskTextTest {

    private val mb = 1024L * 1024
    private val game = Game(id = "echo", title = "Echo Caverns", packageName = "com.deepwell.echo", versionName = "2.1")

    private fun task(state: TaskState, steps: List<JobStep> = emptyList(), job: JobKind = JobKind.Install, stopping: Boolean = false) =
        GameTask(game, state, steps, stopping, job)

    private fun line(state: TaskState) = taskStatus(task(state), now = 0).line

    // ---- getting ready and waiting are told apart (B4) ----

    @Test
    fun gettingReadyNamesWhatItDoes() {
        assertEquals("Getting ready: checking what is installed", line(TaskState.Preparing(PrepStep.CheckingInstalled)))
        assertEquals(
            "Getting ready: clearing an old download of a different version",
            line(TaskState.Preparing(PrepStep.ClearingOldDownload)),
        )
        assertEquals("Getting ready: working out what to download", line(TaskState.Preparing(PrepStep.Planning)))
        for (step in PrepStep.entries) assertFalse(line(TaskState.Preparing(step)).contains("Waiting"))
    }

    @Test
    fun waitingForTheDownloadSlotNamesTheGameAndThePlaceInLine() {
        assertEquals("Waiting for Orbit Golf to finish downloading", line(TaskState.WaitingForDownload("Orbit Golf", 1)))
        assertEquals("Waiting for Orbit Golf to finish downloading (2nd in line)", line(TaskState.WaitingForDownload("Orbit Golf", 2)))
        assertEquals("Waiting for Orbit Golf to finish downloading (3rd in line)", line(TaskState.WaitingForDownload("Orbit Golf", 3)))
        assertEquals("Waiting for the download before it to finish (11th in line)", line(TaskState.WaitingForDownload(null, 11)))
    }

    // ---- measured progress ----

    @Test
    fun downloadingShowsAmountSpeedAndTimeLeft() {
        val status = taskStatus(task(TaskState.Downloading(400 * mb, 1000 * mb, 10 * mb)), now = 0)
        assertEquals("Downloading  ·  400 MB of 1000 MB  ·  10.0 MB/s  ·  1 min left", status.line)
        assertEquals(Bar.Measured(0.4f), status.bar)
    }

    @Test
    fun aRetryCountsDownAndSaysWhichRetryItIs() {
        val retry = Retry(retry = 2, maxRetries = 5, atMs = 10_000)
        val status = taskStatus(task(TaskState.Downloading(400 * mb, 1000 * mb, 0, retry = retry)), now = 7_000)
        assertEquals("Connection dropped. Trying again in 3 s (retry 2 of 5)", status.line)
        // The bar keeps what was downloaded: it does not jump back (B2).
        assertEquals(Bar.Measured(0.4f), status.bar)
        assertTrue(status.detail!!.startsWith("400 MB of 1000 MB downloaded"))
        assertEquals("Connection dropped. Trying again now (retry 2 of 5)", taskStatus(task(TaskState.Downloading(0, 1, 0, retry = retry)), now = 11_000).line)
        assertEquals("Connection dropped. Trying again in 1 s (retry 2 of 5)", taskStatus(task(TaskState.Downloading(0, 1, 0, retry = retry)), now = 9_100).line)
    }

    @Test
    fun aStalledDownloadSaysItWaitsForTheServerWithoutAnOldSpeed() {
        val status = taskStatus(task(TaskState.Downloading(400 * mb, 1000 * mb, 0, stalled = true)), now = 0)
        assertEquals("Waiting for the server  ·  400 MB of 1000 MB", status.line)
        assertFalse(status.line.contains("/s"))
        assertFalse(status.line.contains("left"))
    }

    @Test
    fun verifyingAFileIsMeasured() {
        val status = taskStatus(task(TaskState.Verifying(2 * 1024 * mb, 4 * 1024 * mb, "main.obb")), now = 0)
        assertEquals("Checking the downloaded file  ·  2.0 GB of 4.0 GB", status.line)
        assertEquals(Bar.Measured(0.5f), status.bar)
    }

    @Test
    fun checkingGameDataIsMeasuredAndCheckingTheAppIsNot() {
        val data = taskStatus(task(TaskState.Checking(mb, 4 * mb, CheckKind.GameData)), now = 0)
        assertEquals("Checking the game data already on the headset  ·  1.0 MB of 4.0 MB", data.line)
        assertEquals(Bar.Measured(0.25f), data.bar)
        val app = taskStatus(task(TaskState.Checking(0, -1, CheckKind.App)), now = 0)
        assertEquals("Checking the downloaded app before installing", app.line)
        assertEquals(Bar.Busy, app.bar)
        assertNull(measuredFraction(TaskState.Checking(0, -1, CheckKind.App)))
    }

    // ---- the install, phase by phase (B5, B6) ----

    @Test
    fun handingOverIsNotThePrompt() {
        val copying = taskStatus(task(TaskState.HandingOver(300 * mb, 1200 * mb)), now = 0)
        assertEquals("Handing the game to Android  ·  300 MB of 1.2 GB", copying.line)
        assertEquals(Bar.Measured(0.25f), copying.bar)
        val handed = taskStatus(task(TaskState.HandingOver(1200 * mb, 1200 * mb)), now = 0)
        assertEquals("Handed to Android. Waiting for its answer", handed.line)
        for (status in listOf(copying, handed)) assertFalse(status.line.contains("Confirm"))
    }

    @Test
    fun thePromptIsPlainAndAfterAWhileSaysHowToFindIt() {
        val early = taskStatus(task(TaskState.Installing), now = 0, inStateMs = 2_000)
        assertEquals("Confirm the install in the system prompt", early.line)
        assertNull(early.detail)
        val late = taskStatus(task(TaskState.Installing), now = 0, inStateMs = PROMPT_HINT_AFTER_MS)
        assertTrue(late.detail!!.contains("Can't see it?"))
        assertTrue(late.detail!!.contains("the download is kept"))
    }

    @Test
    fun waitingForAnotherInstallNamesIt() {
        assertEquals("Ready. Waiting for the install of Orbit Golf to finish", line(TaskState.WaitingForInstall("Orbit Golf")))
        assertFalse(line(TaskState.WaitingForInstall("Orbit Golf")).contains("Checking"))
    }

    @Test
    fun placingDataCountsFilesAndBytes() {
        assertEquals(
            "Moving game data into place (1 of 2)  ·  1.0 GB of 4.0 GB",
            line(TaskState.PlacingData(1, 2, 1024 * mb, 4 * 1024 * mb)),
        )
        assertEquals("Moving game data into place  ·  1.0 MB of 2.0 MB", line(TaskState.PlacingData(1, 1, mb, 2 * mb)))
    }

    @Test
    fun finishingNeverAsksTheUserToConfirm() {
        for (step in FinishStep.entries) {
            val text = line(TaskState.Finishing(step))
            assertTrue(text, text.startsWith("Finishing: "))
            assertFalse(text, text.contains("Confirm"))
        }
    }

    @Test
    fun doneSaysWhatHappened() {
        assertEquals("Installed", taskStatus(task(TaskState.Done), 0).line)
        assertEquals("Updated to 2.1", taskStatus(task(TaskState.Done, job = JobKind.Update), 0).line)
        assertEquals(Tone.Good, taskStatus(task(TaskState.Done), 0).tone)
    }

    // ---- paused, ready ----

    @Test
    fun interruptedByAClosedAppIsNotCalledPaused() {
        assertTrue(line(TaskState.Paused(4 * mb, 10 * mb)).startsWith("Paused  ·  4.0 MB of 10.0 MB"))
        val stopped = taskStatus(task(TaskState.Paused(4 * mb, 10 * mb, byUser = false)), 0)
        assertEquals("Stopped when QuestShelf closed  ·  4.0 MB of 10.0 MB", stopped.line)
        assertTrue(stopped.detail!!.contains("Resume"))
    }

    @Test
    fun gameDataToCheckIsCountedApartFromTheDownload() {
        val status = taskStatus(task(TaskState.Paused(0, 10 * mb, toCheckBytes = 3 * 1024 * mb)), 0)
        assertTrue(status.line.endsWith("0 B of 10.0 MB"))
        assertTrue(status.detail!!.contains("3.0 GB of game data already on the headset is checked first"))
    }

    @Test
    fun readyToInstallSaysWhyItWaits() {
        assertEquals("Downloaded. Ready to install", line(TaskState.ReadyToInstall()))
        assertTrue(taskStatus(task(TaskState.ReadyToInstall(ReadyWhy.NotOnScreen)), 0).detail!!.contains("not on screen"))
        assertTrue(taskStatus(task(TaskState.ReadyToInstall(ReadyWhy.NoPermission)), 0).detail!!.contains("allowed to install"))
        assertEquals("You closed the install prompt. Nothing changed.", line(TaskState.ReadyToInstall(ReadyWhy.PromptClosed)))
        assertEquals("Install stopped. The download is kept.", line(TaskState.ReadyToInstall(ReadyWhy.Stopped)))
    }

    // ---- steps, stopping ----

    @Test
    fun aJobSaysWhichStepItIsOn() {
        val steps = listOf(JobStep.CheckData, JobStep.Download, JobStep.CheckApp, JobStep.Install, JobStep.Finish)
        val status = taskStatus(task(TaskState.Downloading(1, 2, 0), steps), 0)
        assertTrue(status.detail!!, status.detail!!.startsWith("Step 2 of 5: downloading"))
        assertTrue(taskStatus(task(TaskState.Installing, steps), 0).detail!!.startsWith("Step 4 of 5: installing"))
        // Before the steps are known, or outside them, nothing is claimed.
        assertNull(taskStatus(task(TaskState.Downloading(1, 2, 0)), 0).detail)
        assertNull(taskStatus(task(TaskState.Preparing(PrepStep.Planning), steps), 0).detail)
    }

    @Test
    fun stoppingIsShownAtOnce() {
        assertEquals(
            "Pausing. What is downloaded is kept.",
            taskStatus(task(TaskState.Downloading(1, 2, 0), stopping = true), 0).detail,
        )
        assertEquals(
            "Stopping the install. The download is kept.",
            taskStatus(task(TaskState.Installing, stopping = true), 0).detail,
        )
    }

    // ---- short labels ----

    @Test
    fun shortLabelsNeverMakeAFailureLookFinished() {
        assertEquals("Failed. Open for details", shortTaskLabel(TaskState.Failed("x")))
        assertEquals("Downloading 40%", shortTaskLabel(TaskState.Downloading(4, 10, 0)))
        assertEquals("Retrying", shortTaskLabel(TaskState.Downloading(4, 10, 0, retry = Retry(1, 5, 0))))
        assertEquals("Confirm install", shortTaskLabel(TaskState.Installing))
        assertEquals("Stopped", shortTaskLabel(TaskState.Paused(1, 2, byUser = false)))
        assertNull(shortTaskLabel(TaskState.Done))
    }

    // ---- confirmations ----

    @Test
    fun deletingADownloadSaysHowMuchAndOffersPause() {
        val text = deleteDownloadText(1600 * mb, canPause = true, isUpdate = false)
        assertTrue(text, text.startsWith("This deletes the 1.6 GB downloaded so far."))
        assertTrue(text.contains("Nothing that is installed is touched."))
        assertTrue(text.contains("choose Pause instead"))
        assertFalse(deleteDownloadText(null, canPause = false, isUpdate = false).contains("Pause"))
        assertTrue(deleteDownloadText(null, canPause = false, isUpdate = true).contains("installed version's own files are left alone"))
    }

    @Test
    fun theUninstallDialogNeverClaimsAnUnknownSize() {
        val unknown = uninstallDialogText(listOf("Echo Caverns"), null)
        assertFalse(unknown, unknown.contains("frees"))
        assertFalse(unknown, unknown.contains("0 B"))
        assertTrue(unknown.contains("Saves stored on the headset are deleted with the app."))
        assertFalse(uninstallDialogText(listOf("Echo Caverns"), 0).contains("0 B"))
        assertTrue(uninstallDialogText(listOf("Echo Caverns"), 2 * 1024 * mb).startsWith("This frees about 2.0 GB."))
        val many = uninstallDialogText(listOf("A", "B"), 10 * mb)
        assertTrue(many.startsWith("•  A\n•  B\n\nThis frees about 10.0 MB."))
        assertTrue(many.endsWith("confirm each one."))
    }

    // ---- outcomes and the activity indicator (B9) ----

    @Test
    fun aJobThatEndsOffScreenIsAnnounced() {
        val busy = TaskState.Downloading(1, 2, 0)
        val installed = outcomeNotice(task(TaskState.Done), busy, onScreen = false)!!
        assertEquals("Echo Caverns is installed.", installed.message)
        assertTrue(installed.success)
        assertEquals(QuipSituation.Installed, installed.cheer)
        assertEquals("Echo Caverns is updated to 2.1.", outcomeNotice(task(TaskState.Done, job = JobKind.Update), busy, false)!!.message)
        val failed = outcomeNotice(task(TaskState.Failed("The download kept failing: refused. Try later")), busy, false)!!
        assertFalse(failed.success)
        assertNull(failed.cheer)
        assertTrue(failed.message, failed.message.startsWith("Echo Caverns did not finish: The download kept failing: refused."))
        // A restore is about an archived game's saves: plain, no playful line (rule 10).
        val restored = outcomeNotice(task(TaskState.Done, job = JobKind.Restore), busy, false)!!
        assertEquals("Echo Caverns is installed again.", restored.message)
        assertNull(restored.cheer)
    }

    @Test
    fun nothingIsAnnouncedOnScreenOrWithoutAChange() {
        val busy = TaskState.Downloading(1, 2, 0)
        assertNull(outcomeNotice(task(TaskState.Done), busy, onScreen = true))
        assertNull(outcomeNotice(task(TaskState.Done), null, onScreen = false))
        assertNull(outcomeNotice(task(TaskState.Done), TaskState.Done, onScreen = false))
        assertNull(outcomeNotice(task(TaskState.Done), TaskState.ReadyToInstall(), onScreen = false))
    }

    @Test
    fun theActivityIndicatorShowsWorkAndNeverHidesAFailure() {
        val other = Game(id = "orbit", title = "Orbit Golf", packageName = "com.tinyplanet.orbit")
        val running = GameTask(game, TaskState.Downloading(4, 10, 1))
        val failed = GameTask(other, TaskState.Failed("refused"))

        val work = activitySummary(listOf(running), emptyList())!!
        assertEquals("Working", work.headline)
        assertEquals("Echo Caverns", work.title)
        assertEquals("Downloading 40%", work.status)
        assertEquals(0.4f, work.fraction!!, 0.001f)
        assertFalse(work.failed)

        val both = activitySummary(listOf(running, failed), emptyList())!!
        assertEquals("Working", both.headline)
        assertEquals("1 failed", both.failedText)
        assertTrue(both.failed)

        val onlyFailed = activitySummary(listOf(failed), emptyList())!!
        assertEquals("1 failed", onlyFailed.headline)
        assertTrue(onlyFailed.failed)
        assertFalse(onlyFailed.working)

        assertNull(activitySummary(listOf(GameTask(game, TaskState.Done)), emptyList()))
    }

    @Test
    fun thePromptComesFirstInTheActivityIndicator() {
        val other = Game(id = "orbit", title = "Orbit Golf", packageName = "com.tinyplanet.orbit")
        val summary = activitySummary(listOf(GameTask(other, TaskState.Downloading(1, 2, 3)), GameTask(game, TaskState.Installing)), emptyList())!!
        assertEquals("Echo Caverns", summary.title)
        assertEquals("Confirm install", summary.status)
        assertEquals("2 jobs", summary.headline)
    }

    @Test
    fun archiveWorkShowsItsStep() {
        val summary = activitySummary(emptyList(), listOf(ArchiveProgress(ArchiveWork.Archiving, "Puzzle Rift", 6, 8)))!!
        assertEquals("Archiving", summary.headline)
        assertEquals("Step 6 of 8", summary.status)
        assertEquals(0.75f, summary.fraction!!, 0.001f)
        assertTrue(summary.opensStorage)
    }
}
