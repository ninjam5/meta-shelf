package dev.questshelf.ui

import dev.questshelf.NoticeAction
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.data.Game
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FailureKind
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
        assertNull(early.quip)
        val late = taskStatus(task(TaskState.Installing), now = 0, inStateMs = PROMPT_HINT_AFTER_MS)
        assertTrue(late.detail!!.contains("No prompt in view?"))
        assertNull(late.quip)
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
    fun unpackingSaysWhatItHasWrittenOut() {
        assertEquals(
            "Writing the files out of the archive  ·  1.0 MB of 4.0 MB",
            line(TaskState.Unpacking(mb, 4 * mb)),
        )
        // A bar where there is a number, a busy bar where there is not: never a silent spinner.
        assertEquals(0.25f, measuredFraction(TaskState.Unpacking(mb, 4 * mb))!!, 0.001f)
        assertEquals(Bar.Busy, taskStatus(task(TaskState.Unpacking(3 * mb, -1)), now = 0).bar)
        assertEquals("Writing the files out of the archive  ·  3.0 MB", line(TaskState.Unpacking(3 * mb, -1)))
        assertEquals("Unpacking 25%", shortTaskLabel(TaskState.Unpacking(mb, 4 * mb)))
        // Why the pause in the middle of a download exists at all: the files are inside the archive.
        assertTrue(taskStatus(task(TaskState.Unpacking(mb, 4 * mb)), now = 0).detail!!.contains("written out"))
        // No playful line: none is written for this state (rule 18).
        assertNull(taskStatus(task(TaskState.Unpacking(mb, 4 * mb)), now = 0).quip)
    }

    @Test
    fun anUnpackingTaskBelongsToTheInstallAndCanStillBeDeleted() {
        // After the download, and before the app is checked: the install stage, not a download - so the
        // delete dialog offers "Keep", not "Keep downloading".
        assertEquals(TaskGroup.Installing, taskGroup(TaskState.Unpacking(0, 1)))
        assertEquals("Keep", deleteDownloadKeepLabel(TaskState.Unpacking(0, 1)))
        assertTrue(deleteDownloadAllowed(TaskState.Unpacking(0, 1)))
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
        val installed = 210L
        val echo = game.copy(versionCode = installed)
        fun done(job: JobKind) = GameTask(echo, TaskState.Done, job = job)
        assertEquals("Installed", taskStatus(done(JobKind.Install), 0, installedVersion = installed).line)
        assertEquals("Installed", taskStatus(done(JobKind.Restore), 0, installedVersion = installed).line)
        assertEquals("Updated to 2.1", taskStatus(done(JobKind.Update), 0, installedVersion = installed).line)
        assertEquals(Tone.Good, taskStatus(done(JobKind.Install), 0, installedVersion = installed).tone)
    }

    // ---- F5: a finished task never claims what the installed list does not show ----

    @Test
    fun aFinishedTaskSaysInstalledOnlyWhileTheListShowsThatVersion() {
        val echo = game.copy(versionCode = 210)
        for (job in JobKind.entries) {
            val done = GameTask(echo, TaskState.Done, job = job)
            val gone = taskStatus(done, 0, installedVersion = null)
            assertEquals("Finished earlier. Not installed now", gone.line)
            assertEquals(Tone.Muted, gone.tone)
            val other = taskStatus(done, 0, installedVersion = 200)
            assertEquals("Finished earlier. Another version is installed now", other.line)
            for (status in listOf(gone, other)) {
                assertFalse(status.line, status.line.contains("Installed") || status.line.contains("Updated"))
            }
        }
        // Without a version code in the catalog, being listed is what counts.
        assertTrue(finishStillTrue(game.copy(versionCode = 0), 5))
        assertFalse(finishStillTrue(game.copy(versionCode = 0), null))
        assertTrue(finishStillTrue(echo, 210))
        assertFalse(finishStillTrue(echo, 211))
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
        assertEquals("Step 2 of 5: downloading", status.step)
        val prompt = taskStatus(task(TaskState.Installing, steps), 0)
        assertEquals("Step 4 of 5: installing", prompt.step)
        // The step is its own line: the details stay as they are.
        assertEquals(PROMPT_DETAIL, prompt.detail)
        // Before the steps are known, or outside them, nothing is claimed.
        assertNull(taskStatus(task(TaskState.Downloading(1, 2, 0)), 0).step)
        assertNull(taskStatus(task(TaskState.Preparing(PrepStep.Planning), steps), 0).step)
    }

    @Test
    fun stoppingIsShownAtOnce() {
        assertEquals(
            "Pausing. What is downloaded is kept.",
            taskStatus(task(TaskState.Downloading(1, 2, 0), stopping = true), 0).detail,
        )
        // Before Android has the app, the stop cancels the job: it stops, and the download stays.
        for (state in listOf(TaskState.WaitingForInstall("Orbit Golf"), TaskState.HandingOver(300 * mb, 1200 * mb))) {
            assertEquals(
                "$state",
                "Stopping before Android gets the app. The download is kept.",
                taskStatus(task(state, stopping = true), 0).detail,
            )
        }
    }

    // ---- a stop after the app was handed to Android only asks Android (b862e46) ----

    @Test
    fun aStopAfterTheHandOverSaysAndroidIsAskedAndTheInstallMayStillFinish() {
        // The prompt is up: the APK is committed, so Android is asked to drop it and its answer is awaited.
        val prompt = taskStatus(task(TaskState.Installing, stopping = true), 0, inStateMs = PROMPT_HINT_AFTER_MS)
        assertEquals("Stopping: waiting for Android's answer", prompt.line)
        assertEquals(
            "QuestShelf asks Android to drop the install and waits for its answer. The install may still finish: if " +
                "the system prompt is still open, confirming it installs the game.",
            prompt.detail,
        )
        // Fully handed over: Android may have it already, or the job may stop just before the commit.
        val handed = taskStatus(task(TaskState.HandingOver(1200 * mb, 1200 * mb), stopping = true), 0)
        assertEquals(
            "Stopping. If Android already has the app, QuestShelf asks it to drop the install and waits for its " +
                "answer: the install may still finish.",
            handed.detail,
        )
        for (status in listOf(prompt, handed)) {
            val words = status.line + " " + status.detail
            // Never that it stopped, or that the download stays: an install that goes in deletes it.
            assertFalse(words, words.contains("stopped", ignoreCase = true))
            assertFalse(words, words.contains("download is kept"))
            assertFalse(words, words.contains("uninstall", ignoreCase = true))
            assertTrue(words, words.contains("may still finish"))
            assertNull(status.quip)
        }
        // The disabled button says the same.
        assertEquals("Waiting for Android…", stopButtonLabel(TaskState.Installing))
        assertEquals("Stopping…", stopButtonLabel(TaskState.HandingOver(1, 2)))
        assertEquals("Stopping…", stopButtonLabel(TaskState.WaitingForInstall(null)))
        assertEquals("Pausing…", stopButtonLabel(TaskState.Downloading(1, 2, 3)))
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
        assertEquals(dev.questshelf.NoticeAction.OpenDownloads, failed.action)
        assertEquals("Echo Caverns did not finish. The download kept failing: refused. The Downloads page has the details.", failed.message)
        assertNull(installed.action)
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
        assertEquals("2 jobs", both.jobsText)
        assertEquals("1 failed", both.failedText)
        assertTrue(both.failed)
        assertNull(work.jobsText)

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
        assertEquals("Confirm the install", summary.status)
        assertEquals("Needs you", summary.headline)
        assertEquals("2 jobs", summary.jobsText)
        assertTrue(summary.needsYou)
    }

    // ---- F7: the prompt's wording does not outlive the prompt or push Stop ----

    @Test
    fun thePromptSaysWhatHappensOnceConfirmedAndNeverPushesStop() {
        val early = taskStatus(task(TaskState.Installing), now = 0, inStateMs = 2_000)
        assertTrue(early.detail!!, early.detail!!.contains("Once you confirm, Android installs it"))
        val late = taskStatus(task(TaskState.Installing), now = 0, inStateMs = PROMPT_HINT_AFTER_MS)
        assertTrue(late.detail!!, late.detail!!.contains("behind this window"))
        assertTrue(late.detail!!, late.detail!!.contains("large games take a while"))
        for (status in listOf(early, late)) assertFalse(status.detail!!, status.detail!!.contains("Stop"))
    }

    // ---- F20: the failure notice wraps the message once, plainly ----

    @Test
    fun aFailureNoticeHasNoSecondColonAndNoCapitalAfterAColon() {
        val busy = TaskState.Downloading(1, 2, 0)
        // The wrapper adds a sentence of its own, never a colon: the message's own words follow a full stop.
        val plain = outcomeNotice(task(TaskState.Failed("Can't reach 192.168.1.20. Is the PC server running?")), busy, false)!!
        assertEquals("Echo Caverns did not finish. Can't reach 192.168.1.20. The Downloads page has the details.", plain.message)
        assertFalse(plain.message, plain.message.contains(":"))
        // A message with a colon of its own keeps exactly that one.
        val raw = "The download kept failing: The server answered 503 for notes.apk"
        val notice = outcomeNotice(task(TaskState.Failed(raw)), busy, false)!!
        assertEquals(
            "Echo Caverns did not finish. The download kept failing: The server answered 503 for notes.apk. " +
                "The Downloads page has the details.",
            notice.message,
        )
        assertEquals(1, notice.message.count { it == ':' })
        // A message that ends with a full stop does not get a second one.
        val space = outcomeNotice(task(TaskState.Failed("Not enough storage.")), busy, false)!!
        assertFalse(space.message, space.message.contains(".."))
    }

    // ---- K1: a stop that waits for Android's answer is not "Needs you / Confirm the install" ----

    @Test
    fun aStopWaitingForAndroidIsNotShownAsNeedingAConfirm() {
        val stopping = GameTask(game, TaskState.Installing, stopping = true)
        val summary = activitySummary(listOf(stopping), emptyList())!!
        assertFalse(summary.needsYou)
        assertFalse(summary.headline, summary.headline == "Needs you")
        assertEquals("Waiting for Android's answer", summary.status)
        for (words in listOf(summary.headline, summary.status)) {
            assertFalse(words, words.contains("Confirm", ignoreCase = true))
            assertFalse(words, words.contains("stopped", ignoreCase = true))
        }
        // Counted with the installs, not as one to confirm.
        val counts = taskCounts(listOf(stopping))
        assertEquals(0, counts[TaskGroup.ToConfirm])
        assertEquals(1, counts[TaskGroup.Installing])
        assertEquals("1 installing", countsText(counts))
        // Another game's open prompt still comes first, and still asks for a confirm.
        val other = Game(id = "orbit", title = "Orbit Golf", packageName = "com.tinyplanet.orbit")
        val both = activitySummary(listOf(stopping, GameTask(other, TaskState.Installing)), emptyList())!!
        assertTrue(both.needsYou)
        assertEquals("Orbit Golf", both.title)
        assertEquals("Confirm the install", both.status)
        // The same task without a stop: unchanged.
        assertTrue(activitySummary(listOf(GameTask(game, TaskState.Installing)), emptyList())!!.needsYou)
        assertEquals(1, taskCounts(listOf(GameTask(game, TaskState.Installing)))[TaskGroup.ToConfirm])
        assertEquals(TaskGroup.ToConfirm, taskGroup(GameTask(game, TaskState.Installing)))
        assertEquals(TaskGroup.Installing, taskGroup(stopping))
        assertTrue(stopWaitsForAndroid(stopping))
        // L1: the card's short words say the same; without a stop they are unchanged.
        assertEquals("Waiting for Android's answer", shortTaskLabel(stopping))
        assertEquals("Confirm install", shortTaskLabel(GameTask(game, TaskState.Installing)))
        assertEquals(shortTaskLabel(TaskState.Downloading(4, 10, 0)), shortTaskLabel(GameTask(game, TaskState.Downloading(4, 10, 0), stopping = true)))
        assertNull(shortTaskLabel(null as GameTask?))
        // A stop before Android has the app is not waiting for Android.
        assertFalse(stopWaitsForAndroid(GameTask(game, TaskState.HandingOver(1, 2), stopping = true)))
    }

    // ---- F22: the indicator says when the user is needed ----

    @Test
    fun theActivityIndicatorSaysNeedsYouForThePromptAndForAReadyDownload() {
        val prompt = activitySummary(listOf(GameTask(game, TaskState.Installing)), emptyList())!!
        assertEquals("Needs you", prompt.headline)
        assertFalse("no spinner while the user is needed", prompt.working)
        val ready = activitySummary(listOf(GameTask(game, TaskState.ReadyToInstall())), emptyList())!!
        assertEquals("Needs you", ready.headline)
        assertFalse(ready.working)
    }

    @Test
    fun aFailureForLackOfSpacePointsToStorage() {
        val busy = TaskState.Downloading(1, 2, 0)
        val notice = outcomeNotice(task(TaskState.Failed("Not enough space. Free 1.3 GB.", kind = FailureKind.NotEnoughSpace)), busy, false)!!
        assertEquals(NoticeAction.OpenStorage, notice.action)
        assertEquals("Echo Caverns did not finish. Not enough space. The Storage page shows what uses the space.", notice.message)
    }

    @Test
    fun aLongReasonIsCutAtAWord() {
        val long = "The server " + "kept saying something very long ".repeat(8)
        val text = failureNoticeText("Echo Caverns", TaskState.Failed(long))
        val reason = text.removePrefix("Echo Caverns did not finish. ").removeSuffix(" The Downloads page has the details.")
        assertTrue(reason, reason.endsWith("…"))
        assertTrue(reason, reason.length <= 121)
        assertFalse(reason, reason.endsWith(" …"))
        // An empty message still gives a sentence that says where to look.
        assertEquals("Echo Caverns did not finish. The Downloads page has the details.", failureNoticeText("Echo Caverns", TaskState.Failed("")))
    }

    // ---- F8: one count, one header ----

    private fun other(id: String, size: Long = 0) = Game(id = id, title = id, packageName = "com.example.$id", apks = listOf(dev.questshelf.data.RemoteFile(url = "http://h/$id.apk", name = "$id.apk", size = size)))

    @Test
    fun everyTaskButAFinishedOneIsCountedOnce() {
        val tasks = listOf(
            GameTask(other("a"), TaskState.Installing),
            GameTask(other("b"), TaskState.Downloading(1, 2, 3)),
            GameTask(other("c"), TaskState.Verifying(1, 2, "x")),
            GameTask(other("d"), TaskState.WaitingForDownload("b", 1)),
            GameTask(other("e"), TaskState.PlacingData(1, 1, 1, 2)),
            GameTask(other("f"), TaskState.ReadyToInstall()),
            GameTask(other("g"), TaskState.Failed("x")),
            GameTask(other("h"), TaskState.Paused(1, 2)),
            GameTask(other("i"), TaskState.Done),
        )
        val counts = taskCounts(tasks)
        assertEquals(8, counts.total)
        assertEquals(1, counts.failed)
        assertEquals(
            "1 to confirm, 2 downloading, 1 in line, 1 installing, 1 ready to install, 1 failed, 1 paused",
            countsText(counts),
        )
        assertNull(countsText(taskCounts(listOf(GameTask(other("i"), TaskState.Done)))))
        // The indicator counts the same jobs, plus archive work.
        assertEquals("9 jobs", activitySummary(tasks, listOf(ArchiveProgress(ArchiveWork.Archiving, "Puzzle Rift", 2, 8)))!!.jobsText)
        // Every state belongs to exactly one group.
        for (state in tasks.map { it.state }) taskGroup(state)
    }

    @Test
    fun timeLeftCoversOnlyRunningAndWaitingDownloads() {
        val tasks = listOf(
            GameTask(other("a"), TaskState.Downloading(100 * mb, 400 * mb, 10 * mb)),
            GameTask(other("b"), TaskState.Paused(0, 200 * mb)),
            GameTask(other("c"), TaskState.Done),
        )
        assertEquals("1 downloading, 1 paused  ·  300 MB left  ·  about 30 s", downloadsHeader(tasks, emptyMap()))
        // A new download waiting its turn counts at its full size, as an upper bound.
        val waiting = tasks + GameTask(other("d", size = 300 * mb), TaskState.WaitingForDownload("a", 1))
        assertEquals("1 downloading, 1 in line, 1 paused  ·  up to 600 MB left  ·  up to about 1 min", downloadsHeader(waiting, emptyMap()))
        // A waiting update downloads only what changed, which is not known yet: no amount is claimed.
        val update = tasks + GameTask(other("e", size = 300 * mb), TaskState.WaitingForDownload("a", 1), job = JobKind.Update)
        assertEquals("1 downloading, 1 in line, 1 paused", downloadsHeader(update, emptyMap()))
        // Before its job has said so, an installed game waiting to download is an update too.
        val installed = tasks + GameTask(other("f", size = 300 * mb), TaskState.Preparing(PrepStep.CheckingInstalled))
        assertEquals("2 downloading, 1 paused", downloadsHeader(installed, mapOf("com.example.f" to 1L)))
        assertNull(downloadsHeader(listOf(GameTask(other("c"), TaskState.Done)), emptyMap()))
        // A download whose size is not known: counted, but no amount or time is claimed.
        assertEquals("1 downloading", downloadsHeader(listOf(GameTask(other("d"), TaskState.Downloading(1, -1, 0))), emptyMap()))
    }

    // ---- F17, F25: the delete dialog ----

    @Test
    fun deleteIsOfferedOnlyBeforeTheInstallStarts() {
        val allowed = listOf(
            TaskState.Preparing(PrepStep.Planning), TaskState.WaitingForDownload("x", 1), TaskState.Downloading(1, 2, 3),
            TaskState.Verifying(1, 2, "a"), TaskState.Checking(0, -1, CheckKind.App), TaskState.Paused(1, 2),
            TaskState.ReadyToInstall(), TaskState.Failed("x"),
        )
        val refused = listOf(
            TaskState.WaitingForInstall("x"), TaskState.HandingOver(1, 2), TaskState.Installing,
            TaskState.PlacingData(1, 1, 1, 2), TaskState.Finishing(FinishStep.CleaningUp), TaskState.Done, null,
        )
        for (state in allowed) assertTrue("$state", deleteDownloadAllowed(state))
        for (state in refused) assertFalse("$state", deleteDownloadAllowed(state))
    }

    @Test
    fun theDeleteDialogsSafeButtonSaysWhatItKeepsDoing() {
        assertEquals("Keep downloading", deleteDownloadKeepLabel(TaskState.Downloading(1, 2, 3)))
        assertEquals("Keep downloading", deleteDownloadKeepLabel(TaskState.WaitingForDownload("x", 1)))
        assertEquals("Keep downloading", deleteDownloadKeepLabel(TaskState.Verifying(1, 2, "a")))
        assertEquals("Keep", deleteDownloadKeepLabel(TaskState.Paused(1, 2)))
        assertEquals("Keep", deleteDownloadKeepLabel(TaskState.ReadyToInstall()))
        assertEquals("Keep", deleteDownloadKeepLabel(TaskState.Failed("x")))
    }

    // ---- F24: when the end of a job is on screen ----

    @Test
    fun aFinishedUpdateIsAnnouncedOnTheUpdatesPage() {
        val ids = setOf("echo")
        assertFalse(outcomeOnScreen("echo", TaskState.Done, null, Tab.Updates, ids))
        // A failed update keeps its row there.
        assertTrue(outcomeOnScreen("echo", TaskState.Failed("x"), null, Tab.Updates, ids))
        assertTrue(outcomeOnScreen("echo", TaskState.Done, null, Tab.Downloads, ids))
        assertTrue(outcomeOnScreen("echo", TaskState.Done, "echo", null, ids))
        assertFalse(outcomeOnScreen("echo", TaskState.Done, "other", null, ids))
        assertFalse(outcomeOnScreen("echo", TaskState.Failed("x"), null, Tab.Library, ids))
    }

    // ---- the prompt hint's timer ----

    @Test
    fun theTimeAStateWasEnteredIsKeptUntilTheKindOfStateChanges() {
        val times = TaskStateTimes()
        assertEquals(1_000L, times.enteredAt("a", TaskState.Installing, 1_000))
        assertEquals(1_000L, times.enteredAt("a", TaskState.Installing, 9_000))
        assertEquals(2_000L, times.enteredAt("a", TaskState.Downloading(1, 2, 3), 2_000))
        assertEquals(2_000L, times.enteredAt("a", TaskState.Downloading(5, 6, 7), 3_000))
        times.keepOnly(emptySet())
        assertEquals(4_000L, times.enteredAt("a", TaskState.Downloading(5, 6, 7), 4_000))
    }

    @Test
    fun aPausedDownloadIsShownWhenNothingElseIs() {
        val paused = activitySummary(listOf(GameTask(game, TaskState.Paused(1, 2, byUser = false))), emptyList())!!
        assertEquals("Paused", paused.headline)
        assertEquals("Stopped. Press Resume", paused.status)
        assertFalse(paused.working)
        assertNull(paused.jobsText)
    }

    // ---- one state, one word ----

    @Test
    fun theShortLabelUsesTheRowsWordForHandingOver() {
        assertEquals("Handing over 25%", shortTaskLabel(TaskState.HandingOver(1, 4)))
    }

    @Test
    fun archiveWorkShowsItsStep() {
        val summary = activitySummary(emptyList(), listOf(ArchiveProgress(ArchiveWork.Archiving, "Puzzle Rift", 6, 8)))!!
        assertEquals("Archiving", summary.headline)
        assertEquals("Step 6 of 8", summary.status)
        // Step 6 is running, not done: five of eight steps are finished.
        assertEquals(5f / 8, summary.fraction!!, 0.001f)
        assertTrue(summary.opensStorage)
    }
}
