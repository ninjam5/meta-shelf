package dev.questshelf.ui

import dev.questshelf.data.Game
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import org.junit.Assert.assertEquals
import org.junit.Test

/** The bar stays on the whole job while files are checked; the words follow the file (F21). Pure. */
class TaskProgressTextTest {

    private val mb = 1024L * 1024
    private val game = Game(id = "g", title = "Game", packageName = "com.example.g")

    private fun status(state: TaskState) = taskStatus(GameTask(game, state), now = 0)

    @Test
    fun checkingADownloadedFileKeepsTheBarOnTheWholeDownload() {
        // Second of two files: 1 GB downloaded before it, 3 GB this file, 4 GB in all; 1.5 GB of it read.
        val state = TaskState.Verifying(
            doneBytes = 1536 * mb, totalBytes = 3072 * mb, fileName = "main.obb",
            file = 2, files = 2, jobDoneBytes = 4096 * mb, jobTotalBytes = 4096 * mb,
        )
        assertEquals(Bar.Measured(1f), status(state).bar)
        assertEquals(1f, measuredFraction(state))
        assertEquals("Checking the downloaded file (file 2 of 2)  ·  1.5 GB of 3.0 GB", status(state).line)
        // Cards and the activity indicator use the same words as the row.
        assertEquals("Checking file 50%", shortTaskLabel(state))
    }

    @Test
    fun withoutAJobTotalTheFileItselfIsMeasured() {
        val state = TaskState.Verifying(doneBytes = mb, totalBytes = 4 * mb, fileName = "a.apk")
        assertEquals(Bar.Measured(0.25f), status(state).bar)
        assertEquals("Checking the downloaded file  ·  1.0 MB of 4.0 MB", status(state).line)
    }

    @Test
    fun checkingGameDataOnTheHeadsetSaysWhichFile() {
        val state = TaskState.Checking(mb, 4 * mb, CheckKind.GameData, file = 2, files = 3)
        assertEquals("Checking the game data already on the headset (file 2 of 3)  ·  1.0 MB of 4.0 MB", status(state).line)
        assertEquals(Bar.Measured(0.25f), status(state).bar)
    }
}
