package dev.questshelf.download

import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The service's notification says something true for every phase that keeps it running. Pure. */
class WorkNotificationTest {

    private val states: List<TaskState> =
        PrepStep.entries.map { TaskState.Preparing(it) } +
            FinishStep.entries.map { TaskState.Finishing(it) } +
            ReadyWhy.entries.map { TaskState.ReadyToInstall(it) } +
            listOf(
                TaskState.WaitingForDownload("x", 1), TaskState.Checking(1, 2, CheckKind.GameData),
                TaskState.Checking(0, -1, CheckKind.App), TaskState.Downloading(1, 2, 3), TaskState.Verifying(1, 2, "a"),
                TaskState.Paused(1, 2), TaskState.WaitingForInstall("x"), TaskState.HandingOver(1, 2), TaskState.Installing,
                TaskState.PlacingData(1, 1, 1, 2), TaskState.Unpacking(1, 2), TaskState.Done, TaskState.Failed("x"),
            )

    @Test
    fun everyStateThatKeepsTheServiceRunningHasAPhaseAndNoOtherDoes() {
        for (state in states) {
            assertEquals("$state", state.keepsServiceRunning, workPhase(state) != null)
        }
    }

    @Test
    fun theTextNamesEveryPhaseItCovers() {
        assertEquals("QuestShelf is downloading, checking, unpacking or installing a game.", WORK_NOTIFICATION_TEXT)
        for (state in states.filter { it.keepsServiceRunning }) {
            val phase = assertNotNullPhase(state)
            assertTrue("$state: $WORK_NOTIFICATION_TEXT", WORK_NOTIFICATION_TEXT.contains(phase.word))
        }
        // Writing the files out of a release is called unpacking, not checking and not downloading.
        assertEquals(WorkPhase.Unpacking, workPhase(TaskState.Unpacking(1, 2)))
        // Handing over, moving game data and finishing are not called downloading.
        for (state in listOf(TaskState.HandingOver(1, 2), TaskState.PlacingData(1, 1, 1, 2), TaskState.Finishing(FinishStep.CleaningUp))) {
            assertEquals(WorkPhase.Installing, workPhase(state))
        }
        assertFalse(WORK_NOTIFICATION_TITLE.contains("Download"))
        assertNull(workPhase(TaskState.Installing))
    }

    private fun assertNotNullPhase(state: TaskState): WorkPhase {
        val phase = workPhase(state)
        assertNotNull("$state", phase)
        return phase!!
    }
}
