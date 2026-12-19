package dev.questshelf.ui

import dev.questshelf.Cheer
import dev.questshelf.Notice
import dev.questshelf.NoticeKind
import dev.questshelf.data.Game
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.Retry
import dev.questshelf.tasks.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The playful lines: the copy deck's rules, the rotation, and the places they must never appear. */
class QuipsTest {

    private val game = Game(id = "g", title = "G", packageName = "com.example.g")
    private fun quipFor(state: TaskState, stopping: Boolean = false) = quipSituationFor(GameTask(game, state, stopping = stopping))

    @Test
    fun everyLineIsShortAndPromisesNothing() {
        val forbidden = listOf(
            "save", "saving", "safe", "guarantee", "don't worry", "uninstall", "delete", "archive", "permission",
            "helper", "error", "fail", "pirat", "crack",
        )
        for (situation in QuipSituation.entries) {
            assertTrue("$situation has no lines", situation.lines.isNotEmpty())
            assertEquals("$situation repeats a line", situation.lines.size, situation.lines.toSet().size)
            for (line in situation.lines) {
                assertTrue("too long: $line", line.length <= 70)
                for (word in forbidden) assertTrue("'$word' in: $line", !line.lowercase().contains(word))
            }
        }
    }

    @Test
    fun noSituationIsAboutAForbiddenSubject() {
        val forbidden = listOf("Archive", "Delete", "Uninstall", "Fail", "Error", "Permission", "Helper", "Prompt", "Refus", "Blocked", "Save")
        for (situation in QuipSituation.entries) {
            for (word in forbidden) assertTrue("$situation", !situation.name.contains(word, ignoreCase = true))
        }
    }

    @Test
    fun eachLineComesOnceBeforeAnyRepeatsAndNeverTwiceInARow() {
        for (situation in QuipSituation.entries) {
            val n = situation.lines.size
            for (seed in listOf(0L, 7L, -3L, 123_456_789L)) {
                val shown = (0 until n * 6).map { quipLine(situation, seed, it.toLong()) }
                for (round in 0 until 6) {
                    assertEquals("$situation round $round", situation.lines.toSet(), shown.subList(round * n, round * n + n).toSet())
                }
                if (n > 1) {
                    shown.zipWithNext().forEach { (a, b) -> assertNotEquals("$situation repeated '$a'", a, b) }
                }
            }
        }
    }

    @Test
    fun theSameSeedAndSlotAlwaysGiveTheSameLine() {
        for (slot in 0L until 30) {
            assertEquals(quipLine(QuipSituation.Downloading, 42, slot), quipLine(QuipSituation.Downloading, 42, slot))
        }
    }

    @Test
    fun forbiddenSurfacesNeverGetAPlayfulLine() {
        // Failures, refused updates (a blocked failure), the system prompt the user must answer, a wait
        // for permission, removing old game data, and states that are not a wait at all.
        val plainOnly = listOf(
            TaskState.Failed("The download kept failing"),
            TaskState.Failed("signed by a different publisher", blocked = true),
            TaskState.Installing,
            TaskState.HandingOver(10, 10),
            TaskState.ReadyToInstall(),
            TaskState.ReadyToInstall(ReadyWhy.NoPermission),
            TaskState.ReadyToInstall(ReadyWhy.NotOnScreen),
            TaskState.ReadyToInstall(ReadyWhy.PromptClosed),
            TaskState.ReadyToInstall(ReadyWhy.Stopped),
            TaskState.Paused(1, 2),
            TaskState.Paused(1, 2, byUser = false),
            TaskState.Finishing(FinishStep.RemovingOldData),
            TaskState.Done,
        )
        for (state in plainOnly) assertNull("$state", quipFor(state))
        // Stopping is a plain instruction too.
        assertNull(quipFor(TaskState.Downloading(1, 2, 3), stopping = true))
    }

    @Test
    fun waitsGetTheirSituation() {
        assertEquals(QuipSituation.GettingReady, quipFor(TaskState.Preparing(PrepStep.CheckingInstalled)))
        assertEquals(QuipSituation.WaitingForDownload, quipFor(TaskState.WaitingForDownload("x", 1)))
        assertEquals(QuipSituation.CheckingGameData, quipFor(TaskState.Checking(1, 2, CheckKind.GameData)))
        assertEquals(QuipSituation.CheckingApp, quipFor(TaskState.Checking(0, -1, CheckKind.App)))
        assertEquals(QuipSituation.Downloading, quipFor(TaskState.Downloading(1, 2, 5L * 1024 * 1024)))
        assertEquals(QuipSituation.SlowDownload, quipFor(TaskState.Downloading(1, 2, 1000)))
        assertEquals(QuipSituation.GettingReady, quipFor(TaskState.Preparing(PrepStep.Planning)))
        assertEquals(QuipSituation.Verifying, quipFor(TaskState.Verifying(1, 2, "a")))
        assertEquals(QuipSituation.HandingOver, quipFor(TaskState.HandingOver(1, 2)))
        assertEquals(QuipSituation.WaitingForInstall, quipFor(TaskState.WaitingForInstall("x")))
        assertEquals(QuipSituation.PlacingData, quipFor(TaskState.PlacingData(1, 1, 1, 2)))
        assertEquals(QuipSituation.Finishing, quipFor(TaskState.Finishing(FinishStep.ConfirmingInstall)))
    }

    @Test
    fun onlyGoodNewsNoticesGetAPlayfulLine() {
        assertNull(noticeQuip(Notice(1, "Could not uninstall", NoticeKind.Problem, cheer = Cheer.Installed)))
        assertNull(noticeQuip(Notice(1, "Downloaded", NoticeKind.Info, cheer = Cheer.Installed)))
        assertNull(noticeQuip(Notice(1, "Echo Caverns is installed again.", NoticeKind.Success)))
        assertNotNull(noticeQuip(Notice(1, "Echo Caverns is installed.", NoticeKind.Success, cheer = Cheer.Installed)))
    }

    @Test
    fun aProblemNoticeCannotCarryACheer() {
        val board = dev.questshelf.NoticeBoard()
        board.post("Could not delete", NoticeKind.Problem, cheer = Cheer.Freed)
        assertNull(board.pending.value.single().cheer)
    }

    // ---- F19: job kind, deleting steps, retries and delete notices stay plain ----

    /** One state of every kind a job passes through while it works. */
    private val workingStates = listOf(
        TaskState.Preparing(PrepStep.CheckingInstalled),
        TaskState.Preparing(PrepStep.Planning),
        TaskState.WaitingForDownload("x", 1),
        TaskState.Checking(1, 2, CheckKind.GameData),
        TaskState.Checking(0, -1, CheckKind.App),
        TaskState.Downloading(1, 2, 5L * 1024 * 1024),
        TaskState.Downloading(1, 2, 1000),
        TaskState.Verifying(1, 2, "a"),
        TaskState.WaitingForInstall("x"),
        TaskState.HandingOver(1, 2),
        TaskState.PlacingData(1, 1, 1, 2),
        TaskState.Finishing(FinishStep.ConfirmingInstall),
    )

    @Test
    fun aRestoreOfAnArchivedGameIsPlainInEveryState() {
        for (state in workingStates) {
            val task = GameTask(game, state, job = dev.questshelf.tasks.JobKind.Restore)
            assertNull("restore in $state", quipSituationFor(task))
        }
    }

    @Test
    fun aGameWithAnArchiveRecordIsPlainWhateverItsJobSays() {
        // Before the job has scanned, its kind is not known and says Install: the record decides.
        for (job in dev.questshelf.tasks.JobKind.entries) {
            for (state in workingStates) {
                assertNull("$job in $state", quipSituationFor(GameTask(game, state, job = job), archived = true))
            }
        }
        // The same states without a record and as an install do get their lines (the list above is not all plain).
        assertTrue(workingStates.count { quipFor(it) != null } >= 10)
    }

    @Test
    fun deletingStepsAreNeverJokedAbout() {
        // Deleting the downloaded files, and deleting an old download of another version.
        assertNull(quipFor(TaskState.Finishing(FinishStep.CleaningUp)))
        assertNull(quipFor(TaskState.Preparing(PrepStep.ClearingOldDownload)))
    }

    // ---- every entry of every step, reason and kind is decided, not defaulted ----

    @Test
    fun everyPreparingStepHasAnExplicitAnswer() {
        for (step in PrepStep.entries) {
            val expected = when (step) {
                PrepStep.CheckingInstalled, PrepStep.Planning -> QuipSituation.GettingReady
                PrepStep.ClearingOldDownload -> null
            }
            assertEquals("$step", expected, quipFor(TaskState.Preparing(step)))
            assertEquals("$step", expected == null, mustStayPlain(GameTask(game, TaskState.Preparing(step)), archived = false))
        }
    }

    @Test
    fun everyFinishingStepHasAnExplicitAnswer() {
        for (step in FinishStep.entries) {
            val expected = when (step) {
                FinishStep.ConfirmingInstall -> QuipSituation.Finishing
                FinishStep.RemovingOldData, FinishStep.CleaningUp -> null
            }
            assertEquals("$step", expected, quipFor(TaskState.Finishing(step)))
            assertEquals("$step", expected == null, mustStayPlain(GameTask(game, TaskState.Finishing(step)), archived = false))
        }
    }

    @Test
    fun everyReasonToWaitForInstallIsPlain() {
        for (why in ReadyWhy.entries) {
            val plain = when (why) {
                ReadyWhy.Downloaded, ReadyWhy.NotOnScreen, ReadyWhy.NoPermission, ReadyWhy.PromptClosed, ReadyWhy.Stopped -> true
            }
            assertTrue("$why", plain)
            assertNull("$why", quipFor(TaskState.ReadyToInstall(why)))
            assertTrue("$why", mustStayPlain(GameTask(game, TaskState.ReadyToInstall(why)), archived = false))
        }
    }

    @Test
    fun everyCheckKindHasAnExplicitAnswer() {
        for (kind in CheckKind.entries) {
            val expected = when (kind) {
                CheckKind.GameData -> QuipSituation.CheckingGameData
                CheckKind.App -> QuipSituation.CheckingApp
            }
            assertEquals("$kind", expected, quipFor(TaskState.Checking(1, 2, kind)))
        }
    }

    @Test
    fun aDownloadWithAnyFlagSetIsPlain() {
        val retry = Retry(1, 5, 0)
        for (withRetry in listOf(false, true)) {
            for (stalled in listOf(false, true)) {
                val state = TaskState.Downloading(1, 2, 5L * 1024 * 1024, retry = if (withRetry) retry else null, stalled = stalled)
                val plain = withRetry || stalled
                assertEquals("$state", plain, mustStayPlain(GameTask(game, state), archived = false))
                assertEquals("$state", if (plain) null else QuipSituation.Downloading, quipFor(state))
            }
        }
    }

    @Test
    fun aDroppedConnectionOrAStalledServerIsAProblemAndStaysPlain() {
        assertNull(quipFor(TaskState.Downloading(1, 2, 0, retry = Retry(1, 5, 0))))
        assertNull(quipFor(TaskState.Downloading(1, 2, 0, stalled = true)))
    }

    @Test
    fun aNoticeAboutADeleteNeverCarriesAPlayfulLineWhateverTheCallerPasses() {
        // The Storage page posts "Deleted the download of X" as good news with the Freed cheer.
        assertNull(noticeQuip(Notice(1, "Deleted the download of Echo Caverns: 1.2 GB freed.", NoticeKind.Success, cheer = Cheer.Freed)))
        val board = dev.questshelf.NoticeBoard()
        board.post("Deleted the download of Echo Caverns: 1.2 GB freed.", NoticeKind.Success, cheer = Cheer.Freed)
        assertNull(noticeQuip(board.pending.value.single()))
    }

    // ---- F28: the rotation carries on, and a speed change waits for it ----

    @Test
    fun theRotationSlotComesFromTheClockSoOpeningAPageAgainCarriesOn() {
        assertEquals(0L, quipSlot(123_456, 0))
        assertEquals(15L, quipSlot(15 * 8_000 + 10, 8_000))
        assertEquals(16L, quipSlot(16 * 8_000, 8_000))
    }

    @Test
    fun aSwitchBetweenNormalAndSlowDownloadLinesWaitsForTheNextSlot() {
        val down = QuipSituation.Downloading
        val slow = QuipSituation.SlowDownload
        assertEquals(down, quipSituationToShow(shown = down, shownSlot = 4, wanted = slow, slot = 4))
        assertEquals(slow, quipSituationToShow(shown = down, shownSlot = 4, wanted = slow, slot = 5))
        // Any other change shows at once, and the end of a wait ends the line at once.
        assertEquals(QuipSituation.Verifying, quipSituationToShow(shown = down, shownSlot = 4, wanted = QuipSituation.Verifying, slot = 4))
        assertNull(quipSituationToShow(shown = down, shownSlot = 4, wanted = null, slot = 4))
        assertEquals(down, quipSituationToShow(shown = null, shownSlot = 0, wanted = down, slot = 4))
    }

    @Test
    fun noLineContradictsThePlainLineAboveIt() {
        // "(2nd in line)" above "Next up"; several waiting installs above "next in the install line";
        // "making sure Android lists the new version" above tidying up boxes; a demo or web catalog
        // above "Your PC".
        assertTrue(QuipSituation.WaitingForDownload.lines.none { it.contains("Next up", ignoreCase = true) })
        assertTrue(QuipSituation.WaitingForInstall.lines.none { it.contains("next in", ignoreCase = true) })
        assertTrue(QuipSituation.Finishing.lines.none { it.contains("Tidying") || it.contains("recycling") })
        assertTrue(QuipSituation.LoadingLibrary.lines.none { it.contains("PC") })
        // Getting ready also covers clearing an old download: no line about making room.
        assertTrue(QuipSituation.GettingReady.lines.none { it.contains("room", ignoreCase = true) || it.contains("Clearing", ignoreCase = true) })
    }
}
