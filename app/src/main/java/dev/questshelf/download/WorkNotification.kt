package dev.questshelf.download

import dev.questshelf.tasks.TaskState

/*
 * What the notification of [DownloadService] says. The service runs while any task is in a state
 * that keeps it running (TaskState.keepsServiceRunning): downloading, but also checking files,
 * handing the app to Android, moving game data and finishing. Its notification is shown once, when
 * the service starts, and stays while the job goes from one of those phases to the next, so its
 * words must be true for every one of them. Pure; tested by WorkNotificationTest.
 */

/** What a task that keeps the service running is doing, in the notification's words. */
enum class WorkPhase(val word: String) {
    Downloading("downloading"),
    Checking("checking"),
    Unpacking("unpacking"),
    Installing("installing"),
}

/**
 * The phase [state] is in, or null if it does not keep the service running. A `when` without
 * `else`: a new state does not compile until someone decides what the notification says for it.
 */
fun workPhase(state: TaskState): WorkPhase? = when (state) {
    is TaskState.WaitingForDownload, is TaskState.Downloading -> WorkPhase.Downloading
    is TaskState.Preparing, is TaskState.Checking, is TaskState.Verifying -> WorkPhase.Checking
    is TaskState.Unpacking -> WorkPhase.Unpacking
    is TaskState.HandingOver, is TaskState.PlacingData, is TaskState.Finishing -> WorkPhase.Installing
    is TaskState.Paused, is TaskState.ReadyToInstall, is TaskState.WaitingForInstall, TaskState.Installing,
    TaskState.Done, is TaskState.Failed -> null
}

/** The notification's title. */
const val WORK_NOTIFICATION_TITLE = "Working on a game"

/** The notification's text: names every [WorkPhase], so it stays true whichever the job is in. */
val WORK_NOTIFICATION_TEXT: String = "QuestShelf is " +
    WorkPhase.entries.map { it.word }.let { words -> words.dropLast(1).joinToString(", ") + " or " + words.last() } +
    " a game."
