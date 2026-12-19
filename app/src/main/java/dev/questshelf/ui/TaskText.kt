package dev.questshelf.ui

import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import dev.questshelf.tasks.stepText
import dev.questshelf.util.formatBytes
import dev.questshelf.util.formatEta
import dev.questshelf.util.formatSpeed
import kotlin.math.ceil

/*
 * What a task's state means in words. Every screen, the activity indicator and the notices use
 * these functions, so the words always match what the job is doing; they are pure and tested
 * (TaskTextTest). Plain words first; a playful line is only ever a separate, optional second line
 * ([quipSituationFor]).
 */

/** How a task's progress is drawn. */
sealed interface Bar {
    /** No bar: the task is not working, or it waits for something that has no amount. */
    data object None : Bar

    /** Working, but there is no number to show (always with text that says on what). */
    data object Busy : Bar

    /** A measured fraction, 0 to 1. */
    data class Measured(val fraction: Float) : Bar
}

enum class Tone { Normal, Muted, Good, Error }

/**
 * A task's status: [line] is the plain status (always shown), [detail] a plain second line with an
 * explanation or instruction, [bar] how to draw its progress, [quip] the situation for an optional
 * playful line (null where humour is not allowed).
 */
data class TaskStatus(
    val line: String,
    val detail: String? = null,
    val bar: Bar = Bar.None,
    val tone: Tone = Tone.Normal,
    val quip: QuipSituation? = null,
)

/** Speeds below this count as a slow download for the playful line. */
private const val SLOW_BYTES_PER_SECOND = 1024L * 1024

/** After this long in the system prompt, the status adds how to find it. */
const val PROMPT_HINT_AFTER_MS = 15_000L

private fun fraction(done: Long, total: Long): Bar =
    if (total > 0) Bar.Measured((done.toFloat() / total).coerceIn(0f, 1f)) else Bar.Busy

private fun amount(done: Long, total: Long): String =
    if (total > 0) "${formatBytes(done)} of ${formatBytes(total)}" else formatBytes(done)

/** " (file 2 of 3)" when a job reads several files; nothing for one. */
private fun fileOf(file: Int, files: Int): String = if (files > 1) " (file $file of $files)" else ""

/**
 * A file being checked keeps the bar where the whole download is (as while downloading), so it
 * does not jump back to 0 for each file; only when the job's total is not known does it measure
 * the file itself.
 */
private fun verifyingBar(state: TaskState.Verifying): Bar =
    if (state.jobTotalBytes > 0) fraction(state.jobDoneBytes, state.jobTotalBytes) else fraction(state.doneBytes, state.totalBytes)

private fun ordinal(n: Int): String = when {
    n % 100 in 11..13 -> "${n}th"
    n % 10 == 1 -> "${n}st"
    n % 10 == 2 -> "${n}nd"
    n % 10 == 3 -> "${n}rd"
    else -> "${n}th"
}

/**
 * The status of [task]. [now] is the wall clock (for a retry's countdown); [inStateMs] is how long
 * the task has been in its current state (for the hint under the system prompt).
 */
fun taskStatus(task: GameTask, now: Long, inStateMs: Long = 0): TaskStatus {
    val status = stateStatus(task, now, inStateMs)
    if (task.stopping) {
        val stoppingLine = if (task.state.stopsBeforeInstall) "Stopping the install. The download is kept." else "Pausing. What is downloaded is kept."
        return status.copy(detail = stoppingLine, quip = null)
    }
    val step = stepText(task) ?: return status
    return status.copy(detail = listOfNotNull(step, status.detail).joinToString(". "))
}

private fun stateStatus(task: GameTask, now: Long, inStateMs: Long): TaskStatus = when (val state = task.state) {
    is TaskState.Preparing -> TaskStatus(
        line = when (state.step) {
            PrepStep.CheckingInstalled -> "Getting ready: checking what is installed"
            PrepStep.ClearingOldDownload -> "Getting ready: clearing an old download of a different version"
            PrepStep.Planning -> "Getting ready: working out what to download"
        },
        bar = Bar.Busy,
        quip = QuipSituation.GettingReady,
    )
    is TaskState.WaitingForDownload -> TaskStatus(
        line = buildString {
            append(if (state.holder != null) "Waiting for ${state.holder} to finish downloading" else "Waiting for the download before it to finish")
            if (state.position > 1) append(" (${ordinal(state.position)} in line)")
        },
        detail = "One download runs at a time.",
        tone = Tone.Muted,
        quip = QuipSituation.WaitingForDownload,
    )
    is TaskState.Checking -> when (state.kind) {
        CheckKind.GameData -> TaskStatus(
            line = "Checking the game data already on the headset" + fileOf(state.file, state.files) +
                (if (state.totalBytes > 0) "  ·  ${amount(state.doneBytes, state.totalBytes)}" else ""),
            detail = "If it is unchanged, it is not downloaded again.",
            bar = fraction(state.doneBytes, state.totalBytes),
            quip = QuipSituation.CheckingGameData,
        )
        CheckKind.App -> TaskStatus(
            line = "Checking the downloaded app before installing",
            detail = "Is it the right app, and can it go over what is installed?",
            bar = Bar.Busy,
            quip = QuipSituation.CheckingApp,
        )
    }
    is TaskState.Downloading -> {
        val retry = state.retry
        when {
            retry != null -> {
                val seconds = ceil((retry.atMs - now).coerceAtLeast(0) / 1000.0).toLong()
                TaskStatus(
                    line = "Connection dropped. Trying again " + (if (seconds > 0) "in $seconds s" else "now") +
                        " (retry ${retry.retry} of ${retry.maxRetries})",
                    detail = "${amount(state.doneBytes, state.totalBytes)} downloaded; it carries on from there if the server allows.",
                    bar = fraction(state.doneBytes, state.totalBytes),
                    quip = QuipSituation.Retrying,
                )
            }
            state.stalled -> TaskStatus(
                line = "Waiting for the server  ·  ${amount(state.doneBytes, state.totalBytes)}",
                detail = "No data has arrived for a few seconds. QuestShelf keeps waiting, then tries again.",
                bar = fraction(state.doneBytes, state.totalBytes),
                quip = QuipSituation.SlowDownload,
            )
            else -> TaskStatus(
                line = listOf(
                    "Downloading",
                    amount(state.doneBytes, state.totalBytes),
                    formatSpeed(state.bytesPerSecond),
                    formatEta(state.totalBytes - state.doneBytes, state.bytesPerSecond),
                ).filter { it.isNotEmpty() }.joinToString("  ·  "),
                bar = fraction(state.doneBytes, state.totalBytes),
                quip = if (state.bytesPerSecond in 1 until SLOW_BYTES_PER_SECOND) QuipSituation.SlowDownload else QuipSituation.Downloading,
            )
        }
    }
    is TaskState.Verifying -> TaskStatus(
        // The words follow the file being read; the bar stays on the whole download (verifyingBar).
        line = "Checking the downloaded file" + fileOf(state.file, state.files) + "  ·  ${amount(state.doneBytes, state.totalBytes)}",
        detail = "Making sure ${state.fileName} matches the catalog's checksum.",
        bar = verifyingBar(state),
        quip = QuipSituation.Verifying,
    )
    is TaskState.Paused -> {
        val checkNote = if (state.toCheckBytes > 0) {
            "${formatBytes(state.toCheckBytes)} of game data already on the headset is checked first, and downloaded only if it changed."
        } else {
            null
        }
        TaskStatus(
            line = (if (state.byUser) "Paused" else "Stopped when QuestShelf closed") + "  ·  " +
                amount(state.doneBytes, state.totalBytes),
            detail = listOfNotNull(
                if (state.byUser) null else "Press Resume to carry on from where it stopped.",
                checkNote,
            ).joinToString(" ").ifEmpty { null },
            bar = if (state.totalBytes > 0) Bar.Measured((state.doneBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)) else Bar.None,
            tone = Tone.Muted,
        )
    }
    is TaskState.ReadyToInstall -> when (state.why) {
        ReadyWhy.Downloaded -> TaskStatus("Downloaded. Ready to install")
        ReadyWhy.NotOnScreen -> TaskStatus(
            "Downloaded. Ready to install",
            detail = "It waited because QuestShelf was not on screen when the download finished.",
        )
        ReadyWhy.NoPermission -> TaskStatus(
            "Downloaded. Ready to install",
            detail = "QuestShelf has to be allowed to install apps first. Press Install to open that setting.",
        )
        ReadyWhy.PromptClosed -> TaskStatus(
            "You closed the install prompt. Nothing changed.",
            detail = "Press Install when you are ready.",
        )
        ReadyWhy.Stopped -> TaskStatus(
            "Install stopped. The download is kept.",
            detail = "Press Install when you are ready.",
        )
    }
    is TaskState.WaitingForInstall -> TaskStatus(
        line = if (state.holder != null) "Ready. Waiting for the install of ${state.holder} to finish" else "Ready. Waiting for another install to finish",
        detail = "Android installs one app at a time.",
        tone = Tone.Muted,
        quip = QuipSituation.WaitingForInstall,
    )
    is TaskState.HandingOver ->
        if (state.totalBytes > 0 && state.doneBytes < state.totalBytes) {
            TaskStatus(
                line = "Handing the game to Android  ·  ${amount(state.doneBytes, state.totalBytes)}",
                bar = fraction(state.doneBytes, state.totalBytes),
                quip = QuipSituation.HandingOver,
            )
        } else {
            // Plain: Android may show its prompt any moment, and then the user has to act.
            TaskStatus(line = "Handed to Android. Waiting for its answer", bar = Bar.Busy)
        }
    TaskState.Installing -> TaskStatus(
        // Plain only: the user has to act.
        line = "Confirm the install in the system prompt",
        detail = if (inStateMs >= PROMPT_HINT_AFTER_MS) {
            "Can't see it? Look behind this window. Or press Stop install: the download is kept."
        } else {
            null
        },
    )
    is TaskState.PlacingData -> TaskStatus(
        line = "Moving game data into place" + (if (state.files > 1) " (${state.file} of ${state.files})" else "") +
            (if (state.totalBytes > 0) "  ·  ${amount(state.doneBytes, state.totalBytes)}" else ""),
        bar = fraction(state.doneBytes, state.totalBytes),
        quip = QuipSituation.PlacingData,
    )
    is TaskState.Finishing -> when (state.step) {
        // Plain: removing game data is never joked about.
        FinishStep.RemovingOldData -> TaskStatus("Finishing: removing old game data the new version no longer uses", bar = Bar.Busy)
        FinishStep.CleaningUp -> TaskStatus("Finishing: deleting the downloaded files", bar = Bar.Busy, quip = QuipSituation.Finishing)
        FinishStep.ConfirmingInstall ->
            TaskStatus("Finishing: making sure Android lists the new version", bar = Bar.Busy, quip = QuipSituation.Finishing)
    }
    TaskState.Done -> TaskStatus(
        line = when (task.job) {
            JobKind.Update -> "Updated" + (task.game.versionName.takeIf { it.isNotBlank() }?.let { " to $it" } ?: "")
            JobKind.Install, JobKind.Restore -> "Installed"
        },
        tone = Tone.Good,
    )
    is TaskState.Failed -> TaskStatus(line = state.message, tone = Tone.Error)
}

/**
 * The playful-line situation for [state], or null where humour must never appear: a failure, the
 * system prompt the user has to answer, a wait for permission, removing old game data, or a task
 * that is not working. Matches [taskStatus]'s [TaskStatus.quip].
 */
fun quipSituationFor(task: GameTask): QuipSituation? = taskStatus(task, now = 0, inStateMs = 0).quip

/** A few words describing a task, for cards, list rows and the activity indicator. Null when there is nothing to say. */
fun shortTaskLabel(state: TaskState?): String? = when (state) {
    null, TaskState.Done -> null
    is TaskState.Preparing -> "Getting ready"
    is TaskState.WaitingForDownload -> "Waiting in line"
    is TaskState.Checking -> if (state.kind == CheckKind.App) "Checking the app" else "Checking data" + percent(state.doneBytes, state.totalBytes)
    is TaskState.Downloading -> when {
        state.retry != null -> "Retrying"
        state.stalled -> "Waiting for server"
        state.totalBytes > 0 -> "Downloading" + percent(state.doneBytes, state.totalBytes)
        else -> "Downloading ${formatBytes(state.doneBytes)}"
    }
    // The same words as the status line ("Checking the downloaded file"); the number is the file's.
    is TaskState.Verifying -> "Checking file" + percent(state.doneBytes, state.totalBytes)
    is TaskState.Paused -> if (state.byUser) "Paused" else "Stopped"
    is TaskState.ReadyToInstall -> "Ready to install"
    is TaskState.WaitingForInstall -> "Waiting to install"
    is TaskState.HandingOver -> "Installing" + percent(state.doneBytes, state.totalBytes)
    TaskState.Installing -> "Confirm install"
    is TaskState.PlacingData -> "Moving data" + percent(state.doneBytes, state.totalBytes)
    is TaskState.Finishing -> "Finishing"
    is TaskState.Failed -> "Failed. Open for details"
}

private fun percent(done: Long, total: Long): String = if (total > 0) " ${(done * 100 / total).coerceIn(0, 100)}%" else ""

/** The measured fraction of [state], or null when there is no number (never a guess). */
fun measuredFraction(state: TaskState): Float? = (taskStatusBar(state) as? Bar.Measured)?.fraction

private fun taskStatusBar(state: TaskState): Bar = when (state) {
    is TaskState.Checking -> if (state.kind == CheckKind.GameData) fraction(state.doneBytes, state.totalBytes) else Bar.Busy
    is TaskState.Downloading -> fraction(state.doneBytes, state.totalBytes)
    is TaskState.Verifying -> verifyingBar(state)
    is TaskState.HandingOver -> fraction(state.doneBytes, state.totalBytes)
    is TaskState.PlacingData -> fraction(state.doneBytes, state.totalBytes)
    is TaskState.Paused -> fraction(state.doneBytes, state.totalBytes)
    else -> Bar.None
}

/** How many bytes "Delete download" would delete, as far as the state knows; null if it does not say. */
fun downloadedBytes(state: TaskState?): Long? = when (state) {
    is TaskState.Downloading -> state.doneBytes
    is TaskState.Paused -> state.doneBytes
    is TaskState.Verifying -> null
    else -> null
}

/**
 * What the "Delete download" confirmation says. [bytes] is what is on disk (null if not known);
 * [canPause] adds that Pause keeps it; [isUpdate] adds what happens to game data already placed.
 */
fun deleteDownloadText(bytes: Long?, canPause: Boolean, isUpdate: Boolean): String = buildString {
    append(
        if (bytes != null && bytes > 0) "This deletes the ${formatBytes(bytes)} downloaded so far. "
        else "This deletes what was downloaded for it. ",
    )
    append("Nothing that is installed is touched. To install it later, it has to be downloaded again.")
    if (isUpdate) {
        append(" Game data placed for this unfinished update is removed too; the installed version's own files are left alone.")
    }
    if (canPause) append("\n\nTo stop for now and keep what is downloaded, choose Pause instead.")
}

/**
 * What the uninstall confirmation says, on the Storage page and on a game's page. [bytes] is how
 * much it frees, or null when the size is not known yet (then no amount is claimed).
 */
fun uninstallDialogText(labels: List<String>, bytes: Long?): String {
    val single = labels.size == 1
    val names = if (single) "" else appNameList(labels) + "\n\n"
    val frees = if (bytes != null && bytes > 0) "This frees about ${formatBytes(bytes)}. " else ""
    return names + frees + "Saves stored on the headset are deleted with the app. Saves that a game syncs to the cloud are " +
        "not affected. The system will ask you to confirm" + (if (single) "." else " each one.")
}

/** The names of the apps to uninstall, one per line; after [MAX_NAMES_SHOWN] the rest are counted. */
internal fun appNameList(labels: List<String>): String {
    val shown = if (labels.size > MAX_NAMES_SHOWN) labels.take(MAX_NAMES_SHOWN - 1) else labels
    val rest = labels.size - shown.size
    return (shown.map { "•  $it" } + if (rest > 0) listOf("•  and $rest more") else emptyList()).joinToString("\n")
}

private const val MAX_NAMES_SHOWN = 6

/** A notice to post about a task's outcome; see [outcomeNotice]. */
data class OutcomeNotice(val message: String, val success: Boolean, val cheer: QuipSituation?)

/**
 * What to tell the user when [task] has just ended (it was working, as [before] says), unless it is
 * on screen ([onScreen]): a success, or that it did not finish. A restore of an archived game is
 * worded plainly and gets no playful line (rule 10).
 */
fun outcomeNotice(task: GameTask, before: TaskState?, onScreen: Boolean): OutcomeNotice? {
    if (onScreen || before == null || !before.isBusy) return null
    val title = task.game.title
    return when (val state = task.state) {
        TaskState.Done -> when (task.job) {
            JobKind.Install -> OutcomeNotice("$title is installed.", success = true, cheer = QuipSituation.Installed)
            JobKind.Update -> OutcomeNotice(
                "$title is updated" + (task.game.versionName.takeIf { it.isNotBlank() }?.let { " to $it" } ?: "") + ".",
                success = true,
                cheer = QuipSituation.Updated,
            )
            JobKind.Restore -> OutcomeNotice("$title is installed again.", success = true, cheer = null)
        }
        is TaskState.Failed -> OutcomeNotice(
            "$title did not finish: ${state.message.substringBefore(". ").take(120)}. The Downloads page has the details.",
            success = false,
            cheer = null,
        )
        else -> null
    }
}

/** What the activity indicator in the rail says about all background work. */
data class Activity(
    /** "Working", "2 jobs", "Archiving"; "1 failed" when a failure is all there is. */
    val headline: String,
    /** "1 failed" next to running work; null when nothing failed or the headline says it. */
    val failedText: String?,
    /** The game or app the indicator is about. */
    val title: String,
    /** A few words on what it does. */
    val status: String,
    /** A measured fraction, or null when there is no number. */
    val fraction: Float?,
    /** Something failed: the indicator is drawn in the error colour. */
    val failed: Boolean,
    /** Something is running now. */
    val working: Boolean,
    /** The page that shows it: Downloads, or Storage for archive work. */
    val opensStorage: Boolean,
)

/**
 * A summary of background work for the activity indicator, or null when there is none. The task
 * shown first is the one that needs the user (a system prompt), then one that is working, then one
 * waiting, then one ready to install, then a failure. A failure is never shown as a success: any
 * failed task makes the headline say so, in the error colour.
 */
fun activitySummary(tasks: Collection<GameTask>, archive: Collection<ArchiveProgress>): Activity? {
    val failed = tasks.count { it.state is TaskState.Failed }
    val busy = tasks.filter { it.state.isBusy }
    val ready = tasks.filter { it.state is TaskState.ReadyToInstall }
    val failedPart = if (failed > 0) "$failed failed" else null
    fun rank(state: TaskState): Int = when (state) {
        TaskState.Installing -> 0
        is TaskState.Downloading, is TaskState.Verifying, is TaskState.Checking, is TaskState.HandingOver, is TaskState.PlacingData -> 1
        is TaskState.Preparing, is TaskState.Finishing -> 2
        else -> 3
    }
    val main = busy.minByOrNull { rank(it.state) } ?: ready.firstOrNull()
    if (main != null) {
        val jobs = busy.size + ready.size + archive.size
        return Activity(
            headline = if (jobs > 1) "$jobs jobs" else if (main.state.isBusy) "Working" else "Waiting",
            failedText = failedPart,
            title = main.game.title,
            status = shortTaskLabel(main.state).orEmpty(),
            fraction = measuredFraction(main.state),
            failed = failed > 0,
            working = busy.isNotEmpty(),
            opensStorage = false,
        )
    }
    val work = archive.firstOrNull()
    if (work != null) {
        return Activity(
            headline = if (work.work == ArchiveWork.Archiving) "Archiving" else "Deleting kept data",
            failedText = failedPart,
            title = work.label,
            status = "Step ${work.step} of ${work.of}",
            fraction = work.step.toFloat() / work.of,
            failed = failed > 0,
            working = true,
            opensStorage = true,
        )
    }
    if (failed > 0) {
        val first = tasks.first { it.state is TaskState.Failed }
        return Activity(failedPart!!, null, first.game.title, "Open for details", null, failed = true, working = false, opensStorage = false)
    }
    return null
}
