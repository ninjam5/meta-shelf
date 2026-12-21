package dev.questshelf.ui

import dev.questshelf.NoticeAction
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.archive.archiveProgressFraction
import dev.questshelf.data.Game
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import dev.questshelf.tasks.deleteRefusal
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
 * playful line (null where humour is not allowed), [step] "Step 2 of 4: downloading" while the job
 * runs one of its steps (drawn a little stronger than the playful line, so the two never look alike).
 */
data class TaskStatus(
    val line: String,
    val detail: String? = null,
    val bar: Bar = Bar.None,
    val tone: Tone = Tone.Normal,
    val quip: QuipSituation? = null,
    val step: String? = null,
)

/** Speeds below this count as a slow download for the playful line. */
private const val SLOW_BYTES_PER_SECOND = 1024L * 1024

/** After this long in the system prompt, the status adds how to find it. */
const val PROMPT_HINT_AFTER_MS = 15_000L

/**
 * Under the prompt at first. There is no signal when the user confirms: the state stays the same
 * until Android's final answer, so the words cover both a prompt still open and an install running.
 */
internal const val PROMPT_DETAIL = "Once you confirm, Android installs it; large games take a while."

/**
 * Under the prompt after [PROMPT_HINT_AFTER_MS]: for the case where nothing seems to happen. It does
 * not offer Stop install as the next press: after a confirm, Android may finish the install anyway.
 */
internal const val PROMPT_LATE_DETAIL =
    "Already confirmed? Android is still installing it; large games take a while. No prompt in view? It may be behind this window."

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
 * the task has been in its current state (for the hint under the system prompt). [installedVersion]
 * is the version code of the game's package in the installed list on screen (null if it is not
 * listed): a finished task says "Installed" or "Updated" only while that list shows the game at the
 * catalog's version ([finishStillTrue]). [archived] says an archive record exists for the package:
 * then the job brings an archived game back, and nothing about it is ever playful.
 */
fun taskStatus(
    task: GameTask,
    now: Long,
    inStateMs: Long = 0,
    installedVersion: Long? = null,
    archived: Boolean = false,
): TaskStatus {
    val status = stateStatus(task, now, inStateMs, installedVersion).let { if (mustStayPlain(task, archived)) it.copy(quip = null) else it }
    if (task.stopping) {
        // The prompt is up, so Android has the app: the line no longer asks for a confirm, it says what is awaited.
        val line = if (task.state == TaskState.Installing) STOP_PROMPT_LINE else status.line
        return status.copy(line = line, detail = stoppingDetail(task.state))
    }
    return status.copy(step = stepText(task))
}

/** The activity indicator's words for a task whose stop waits for Android's answer ([stopWaitsForAndroid]). */
internal const val STOP_WAITS_LABEL = "Waiting for Android's answer"

/** The line of a task whose system prompt is up while its stop is being dealt with. */
internal const val STOP_PROMPT_LINE = "Stopping: waiting for Android's answer"

/**
 * Under a task that is being stopped. Before the APK is committed to Android the job is cancelled,
 * so it does stop and the download stays. After the commit (the prompt is up) Pause or Stop only
 * asks Android to drop the install and waits for its answer (`GameTaskManager.pause`): the install
 * may still go in, and then the job finishes and deletes the download as usual. When the APK is
 * fully handed over the state cannot tell which of the two it is, so the words cover both. Never
 * says that it stopped before that is known.
 */
internal fun stoppingDetail(state: TaskState): String = when {
    !state.stopsBeforeInstall -> "Pausing. What is downloaded is kept."
    state == TaskState.Installing ->
        "QuestShelf asks Android to drop the install and waits for its answer. The install may still finish: if " +
            "the system prompt is still open, confirming it installs the game."
    state is TaskState.WaitingForInstall || (state is TaskState.HandingOver && state.totalBytes > 0 && state.doneBytes < state.totalBytes) ->
        "Stopping before Android gets the app. The download is kept."
    else ->
        "Stopping. If Android already has the app, QuestShelf asks it to drop the install and waits for its answer: " +
            "the install may still finish."
}

/** The disabled button of a task being stopped: what it waits for ([stoppingDetail] says more). */
fun stopButtonLabel(state: TaskState): String = when {
    state == TaskState.Installing -> "Waiting for Android…"
    state.stopsBeforeInstall -> "Stopping…"
    else -> "Pausing…"
}

/**
 * True where a playful line must never appear (rule 18), whatever situation a state's branch
 * names: anything about an archived game (a restore job, or a package with an archive record),
 * a stop under way, deleting files (the old download of another version, the downloaded files after
 * the install), removing old game data, a dropped connection or a server that sends nothing, the
 * system prompt, and every state that is not a wait (paused, ready, done, failed).
 */
internal fun mustStayPlain(task: GameTask, archived: Boolean): Boolean {
    if (archived || task.job == JobKind.Restore || task.stopping) return true
    // Every `when` here names each entry, with no `else`: a new step, reason or state does not
    // compile until someone decides whether it may ever be joked about.
    return when (val state = task.state) {
        is TaskState.Preparing -> when (state.step) {
            PrepStep.CheckingInstalled, PrepStep.Planning -> false
            // Deletes an old download.
            PrepStep.ClearingOldDownload -> true
        }
        // Playful only for a plain running download: any flag set (a retry, a stall, or one added
        // later with a default) makes it plain, since it compares unequal to the state without flags.
        is TaskState.Downloading -> state != TaskState.Downloading(state.doneBytes, state.totalBytes, state.bytesPerSecond)
        is TaskState.Finishing -> when (state.step) {
            FinishStep.ConfirmingInstall -> false
            // Removing old game data, deleting the downloaded files.
            FinishStep.RemovingOldData, FinishStep.CleaningUp -> true
        }
        is TaskState.HandingOver -> state.totalBytes <= 0 || state.doneBytes >= state.totalBytes
        is TaskState.Checking -> when (state.kind) {
            CheckKind.GameData, CheckKind.App -> false
        }
        // Not a wait: the user has to act (or nothing is running).
        is TaskState.ReadyToInstall -> when (state.why) {
            ReadyWhy.Downloaded, ReadyWhy.NotOnScreen, ReadyWhy.NoPermission, ReadyWhy.PromptClosed, ReadyWhy.Stopped -> true
        }
        TaskState.Installing, is TaskState.Paused, TaskState.Done, is TaskState.Failed -> true
        // No playful line is written for unpacking yet; nothing about it forbids one either.
        is TaskState.Unpacking,
        is TaskState.WaitingForDownload, is TaskState.Verifying, is TaskState.WaitingForInstall, is TaskState.PlacingData -> false
    }
}

/**
 * Whether a finished job's words ("Installed", "Updated to 2.1") are still true: the installed list
 * shows the game's package, at the catalog's version when the catalog gives one. After an uninstall,
 * or once another version is installed, they are not.
 */
fun finishStillTrue(game: Game, installedVersion: Long?): Boolean =
    installedVersion != null && (game.versionCode <= 0 || installedVersion == game.versionCode)

private fun stateStatus(task: GameTask, now: Long, inStateMs: Long, installedVersion: Long?): TaskStatus = when (val state = task.state) {
    is TaskState.Preparing -> TaskStatus(
        line = when (state.step) {
            PrepStep.CheckingInstalled -> "Getting ready: checking what is installed"
            PrepStep.ClearingOldDownload -> "Getting ready: clearing an old download of a different version"
            PrepStep.Planning -> "Getting ready: working out what to download"
        },
        bar = Bar.Busy,
        // Clearing an old download deletes files: plain.
        quip = QuipSituation.GettingReady.takeIf { state.step != PrepStep.ClearingOldDownload },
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
                    // Plain: a dropped connection is a problem.
                )
            }
            state.stalled -> TaskStatus(
                line = "Waiting for the server  ·  ${amount(state.doneBytes, state.totalBytes)}",
                detail = "No data has arrived for a few seconds. QuestShelf keeps waiting, then tries again.",
                bar = fraction(state.doneBytes, state.totalBytes),
                // Plain: a server that sends nothing is a problem.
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
    is TaskState.Unpacking -> TaskStatus(
        line = "Writing the files out of the archive" +
            (if (state.totalBytes > 0) "  ·  ${amount(state.doneBytes, state.totalBytes)}" else "  ·  ${formatBytes(state.doneBytes)}"),
        detail = "The app and its game data are inside it, so they have to be written out before they can be installed.",
        bar = fraction(state.doneBytes, state.totalBytes),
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
        detail = if (inStateMs >= PROMPT_HINT_AFTER_MS) PROMPT_LATE_DETAIL else PROMPT_DETAIL,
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
        // Plain: deleting is never joked about.
        FinishStep.CleaningUp -> TaskStatus("Finishing: deleting the downloaded files", bar = Bar.Busy)
        FinishStep.ConfirmingInstall ->
            TaskStatus("Finishing: making sure Android lists the new version", bar = Bar.Busy, quip = QuipSituation.Finishing)
    }
    TaskState.Done -> when {
        finishStillTrue(task.game, installedVersion) -> TaskStatus(
            line = when (task.job) {
                JobKind.Update -> "Updated" + (task.game.versionName.takeIf { it.isNotBlank() }?.let { " to $it" } ?: "")
                JobKind.Install, JobKind.Restore -> "Installed"
            },
            tone = Tone.Good,
        )
        // The job finished, but the list no longer backs its words up (uninstalled, or another version since).
        installedVersion == null -> TaskStatus("Finished earlier. Not installed now", tone = Tone.Muted)
        else -> TaskStatus("Finished earlier. Another version is installed now", tone = Tone.Muted)
    }
    is TaskState.Failed -> TaskStatus(line = state.message, tone = Tone.Error)
}

/**
 * The playful-line situation for [task], or null where humour must never appear ([mustStayPlain]).
 * [archived]: the game's package has an archive record. Matches [taskStatus]'s [TaskStatus.quip].
 */
fun quipSituationFor(task: GameTask, archived: Boolean = false): QuipSituation? =
    taskStatus(task, now = 0, inStateMs = 0, archived = archived).quip

/**
 * A few words describing [task], for cards and the activity indicator: [shortTaskLabel] of its
 * state, except a stop that waits for Android's answer ([stopWaitsForAndroid]), which is not one to
 * confirm. Null when there is nothing to say.
 */
fun shortTaskLabel(task: GameTask?): String? =
    if (task != null && stopWaitsForAndroid(task)) STOP_WAITS_LABEL else shortTaskLabel(task?.state)

/** A few words describing a task in [state], for cards, list rows and the activity indicator. Null when there is nothing to say. */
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
    is TaskState.Unpacking -> "Unpacking" + percent(state.doneBytes, state.totalBytes)
    is TaskState.Paused -> if (state.byUser) "Paused" else "Stopped"
    is TaskState.ReadyToInstall -> "Ready to install"
    is TaskState.WaitingForInstall -> "Waiting to install"
    // The row says "Handing the game to Android": the same words, shorter.
    is TaskState.HandingOver -> "Handing over" + percent(state.doneBytes, state.totalBytes)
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
    is TaskState.Unpacking -> fraction(state.doneBytes, state.totalBytes)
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
 * Whether "Delete download" may be offered and confirmed on a game's page for a task in [state]:
 * while it downloads (Pause works), and when it is paused, ready to install or failed. Never from
 * the moment the install starts (the task manager's own rule, [deleteRefusal]; a dialog opened
 * earlier closes when the task gets there), and not for a finished task, whose job deleted it.
 */
fun deleteDownloadAllowed(state: TaskState?): Boolean =
    state != null && state != TaskState.Done && deleteRefusal(state, committed = false) == null

/** The safe button of the "Delete download" dialog: "Keep downloading" while it downloads, otherwise "Keep". */
fun deleteDownloadKeepLabel(state: TaskState?): String =
    if (state != null && taskGroup(state) in setOf(TaskGroup.Downloading, TaskGroup.InLine)) "Keep downloading" else "Keep"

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

/**
 * A notice to post about a task's outcome; see [outcomeNotice]. [action] is the button it carries:
 * Storage for a failure for lack of space, Downloads for any other failure, none for a success.
 */
data class OutcomeNotice(val message: String, val success: Boolean, val cheer: QuipSituation?, val action: NoticeAction? = null)

/**
 * What to tell the user when [task] has just ended (it was working, as [before] says), unless it is
 * on screen ([onScreen]): a success, or that it did not finish. A restore of an archived game is
 * worded plainly and gets no playful line (rule 10). A failure is worded by [failureNoticeText].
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
            failureNoticeText(title, state),
            success = false,
            cheer = null,
            action = if (state.kind == FailureKind.NotEnoughSpace) NoticeAction.OpenStorage else NoticeAction.OpenDownloads,
        )
        else -> null
    }
}

/** Longest reason quoted in a failure notice; the Downloads page shows the whole message. */
private const val NOTICE_REASON_MAX = 120

/**
 * "Echo Caverns did not finish. <first sentence of the message>. The Downloads page has the details."
 * The wrapper adds sentences of its own, never a colon, so the message's words keep their own
 * punctuation and capitals and the notice never has a colon the message did not have. For a failure
 * for lack of space the last sentence points to the Storage page, which the notice's button opens.
 */
fun failureNoticeText(title: String, failure: TaskState.Failed): String {
    val next = if (failure.kind == FailureKind.NotEnoughSpace) "The Storage page shows what uses the space." else "The Downloads page has the details."
    return listOfNotNull("$title did not finish.", noticeReason(failure.message), next).joinToString(" ")
}

/** The first sentence of [message] as a sentence of its own: capitalised, one full stop, cut at a word if long. */
private fun noticeReason(message: String): String? {
    val first = message.trim().substringBefore(". ").trim().trimEnd('.').trim()
    if (first.isEmpty()) return null
    val sentence = first.replaceFirstChar { it.uppercase() }
    if (sentence.length <= NOTICE_REASON_MAX) return if (sentence.last() in "?!") sentence else "$sentence."
    val cut = sentence.take(NOTICE_REASON_MAX).substringBeforeLast(' ').trimEnd(',', ';', ':', ' ')
    return "$cut…"
}

/** What the activity indicator in the rail says about all background work. */
data class Activity(
    /** "Needs you", "Working", "Archiving", "Paused"; "1 failed" when a failure is all there is. */
    val headline: String,
    /** "3 jobs": every unfinished task ([TaskCounts.total], the rail badge's number) plus archive work; null for one. */
    val jobsText: String?,
    /** "1 failed" next to other work; null when nothing failed or the headline says it. */
    val failedText: String?,
    /** The game or app the indicator is about. */
    val title: String,
    /** A few words on what it does, or what the user has to do. */
    val status: String,
    /** A measured fraction, or null when there is no number. */
    val fraction: Float?,
    /** Something failed: the indicator is drawn in the error colour. */
    val failed: Boolean,
    /** The task shown is running now: a spinner. */
    val working: Boolean,
    /** The task shown waits for the user (the system prompt, or Install): no spinner, an attention mark. */
    val needsYou: Boolean = false,
    /** The page that shows it: Downloads, or Storage for archive work. */
    val opensStorage: Boolean,
)

/**
 * A summary of background work for the activity indicator, or null when there is none. The task
 * shown first is one that needs the user (the system prompt, then a download ready to install),
 * then one that is working, then archive work, then a failure, then a paused download. A failure is
 * never shown as a success: any failed task is counted beside the headline, in the error colour.
 * The number of jobs is the rail badge's number ([taskCounts]) plus archive work.
 */
fun activitySummary(tasks: Collection<GameTask>, archive: Collection<ArchiveProgress>): Activity? {
    val counts = taskCounts(tasks)
    val jobs = counts.total + archive.size
    val jobsText = if (jobs > 1) "$jobs jobs" else null
    val failedPart = if (counts.failed > 0) "${counts.failed} failed" else null
    val anyFailed = counts.failed > 0

    // A prompt whose Stop was pressed is not one to confirm: QuestShelf waits for Android's answer.
    val needy = tasks.firstOrNull { it.state == TaskState.Installing && !stopWaitsForAndroid(it) }
        ?: tasks.firstOrNull { it.state is TaskState.ReadyToInstall }
    if (needy != null) {
        return Activity(
            headline = "Needs you",
            jobsText = jobsText,
            failedText = failedPart,
            title = needy.game.title,
            status = if (needy.state == TaskState.Installing) "Confirm the install" else "Press Install",
            fraction = null,
            failed = anyFailed,
            working = false,
            needsYou = true,
            opensStorage = false,
        )
    }
    fun rank(state: TaskState): Int = when (state) {
        is TaskState.Downloading, is TaskState.Verifying, is TaskState.Checking, is TaskState.HandingOver,
        is TaskState.PlacingData, is TaskState.Unpacking -> 1
        is TaskState.Preparing, is TaskState.Finishing -> 2
        else -> 3
    }
    val main = tasks.filter { it.state.isBusy }.minByOrNull { rank(it.state) }
    if (main != null) {
        return Activity(
            headline = "Working",
            jobsText = jobsText,
            failedText = failedPart,
            title = main.game.title,
            status = shortTaskLabel(main).orEmpty(),
            fraction = measuredFraction(main.state),
            failed = anyFailed,
            working = true,
            opensStorage = false,
        )
    }
    val work = archive.firstOrNull()
    if (work != null) {
        return Activity(
            headline = if (work.work == ArchiveWork.Archiving) "Archiving" else "Deleting kept data",
            jobsText = jobsText,
            failedText = failedPart,
            title = work.label,
            status = "Step ${work.step} of ${work.of}",
            fraction = archiveProgressFraction(work),
            failed = anyFailed,
            working = true,
            opensStorage = true,
        )
    }
    if (anyFailed) {
        val first = tasks.first { it.state is TaskState.Failed }
        return Activity(failedPart!!, jobsText, null, first.game.title, "Open for details", null, failed = true, working = false, opensStorage = false)
    }
    val paused = tasks.firstOrNull { it.state is TaskState.Paused } ?: return null
    return Activity(
        headline = if (counts.paused > 1) "${counts.paused} paused" else "Paused",
        jobsText = jobsText,
        failedText = null,
        title = paused.game.title,
        status = if ((paused.state as TaskState.Paused).byUser) "Press Resume" else "Stopped. Press Resume",
        fraction = null,
        failed = false,
        working = false,
        opensStorage = false,
    )
}

