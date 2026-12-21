package dev.questshelf.tasks

import dev.questshelf.data.Game

/** What a job does before it downloads anything. */
enum class PrepStep {
    /** Scanning the installed apps, so the plan rests on what is installed now. */
    CheckingInstalled,

    /** Deleting a download folder that belongs to another version of the game. */
    ClearingOldDownload,

    /** Working out what to download, and whether there is room for it. */
    Planning,
}

/** What a [TaskState.Checking] reads. */
enum class CheckKind {
    /** Game data already in Android/obb, hashed to see whether it can be kept. */
    GameData,

    /** The downloaded APK, read before anything reaches the system. */
    App,
}

/**
 * Why a downloaded task is not at the system prompt yet. The job keeps waiting on its own for the
 * first two ([ReadyWhy.NotOnScreen], [ReadyWhy.NoPermission]) and hands the app over when they clear;
 * the last two are the user's own answer, which the job does not go back on.
 */
enum class ReadyWhy {
    /** Found complete on disk (after a restart, or nothing left to download). */
    Downloaded,

    /** The system prompt can only be shown while QuestShelf is on screen, and it was not. */
    NotOnScreen,

    /** "Install unknown apps" is not allowed for QuestShelf yet. */
    NoPermission,

    /** The user closed the system install prompt. */
    PromptClosed,

    /** The user stopped the install from QuestShelf. */
    Stopped,
}

/** What a job does after the system installed the app. */
enum class FinishStep {
    /** Removing game data the new version no longer uses (only the planner's categories). */
    RemovingOldData,

    /** Deleting the download folder. */
    CleaningUp,

    /** Waiting until Android's list of installed apps shows the new version. */
    ConfirmingInstall,
}

/** What kind of failure a [TaskState.Failed] is, where the screen can offer something for it. */
enum class FailureKind {
    Other,

    /** Not enough free space for the download: the Storage page can help. */
    NotEnoughSpace,
}

/**
 * A dropped connection being retried: this is retry [retry] of at most [maxRetries]; the next
 * attempt starts at [atMs] (wall-clock milliseconds).
 */
data class Retry(val retry: Int, val maxRetries: Int, val atMs: Long)

sealed interface TaskState {
    /** Before the download: [step] says what the job is doing. */
    data class Preparing(val step: PrepStep) : TaskState

    /**
     * Waiting for the one download slot. [holder] is the title of the game downloading now (null if
     * it just finished); [position] is this task's place in line, 1 being next.
     */
    data class WaitingForDownload(val holder: String?, val position: Int) : TaskState

    /**
     * Reading files before going on; [doneBytes] of [totalBytes] of all of them ([totalBytes] is -1
     * when there is no progress to show). [file] of [files] is the one being read now.
     */
    data class Checking(
        val doneBytes: Long,
        val totalBytes: Long,
        val kind: CheckKind,
        val file: Int = 1,
        val files: Int = 1,
    ) : TaskState

    /**
     * Downloading. [totalBytes] is -1 when the catalog does not give sizes. [retry] is set while a
     * dropped connection waits to be tried again; [stalled] while no byte has arrived for a while.
     */
    data class Downloading(
        val doneBytes: Long,
        val totalBytes: Long,
        val bytesPerSecond: Long,
        val retry: Retry? = null,
        val stalled: Boolean = false,
    ) : TaskState

    /**
     * Checking a finished file against the catalog's checksum: [doneBytes] of its [totalBytes] read.
     * It is file [file] of the [files] the job downloads; [jobDoneBytes] of [jobTotalBytes] is the
     * whole download so far (this file included), the same measure [Downloading] uses, so a bar can
     * stay on it (-1 when the total is not known).
     */
    data class Verifying(
        val doneBytes: Long,
        val totalBytes: Long,
        val fileName: String,
        val file: Int = 1,
        val files: Int = 1,
        val jobDoneBytes: Long = -1,
        val jobTotalBytes: Long = -1,
    ) : TaskState

    /**
     * Writing the files inside a packed release out into its download folder: [doneBytes] of
     * [totalBytes] written (-1 for the total when the archive's header does not give sizes). The
     * catalog's file list names the archive, so the app and the game data only exist once this has run.
     */
    data class Unpacking(val doneBytes: Long, val totalBytes: Long) : TaskState

    /**
     * Stopped part way; what is downloaded is kept. [totalBytes] is what is left to download from
     * the server (-1 if sizes are not given); [toCheckBytes] is game data already on the headset that
     * is checked first and downloaded only if it changed. [byUser] is false when the download was
     * interrupted by QuestShelf closing rather than by Pause.
     */
    data class Paused(
        val doneBytes: Long,
        val totalBytes: Long,
        val toCheckBytes: Long = 0,
        val byUser: Boolean = true,
    ) : TaskState

    /** Everything is downloaded; waiting for the user to start the install. [why] says why it waits. */
    data class ReadyToInstall(val why: ReadyWhy = ReadyWhy.Downloaded) : TaskState

    /** Downloaded and checked; waiting while the install of [holder] (another game) finishes. */
    data class WaitingForInstall(val holder: String?) : TaskState

    /**
     * Copying the APK into Android's installer: [doneBytes] of [totalBytes]. Once both are equal it
     * is handed over and the job waits for Android's answer (a prompt, or the install itself).
     */
    data class HandingOver(val doneBytes: Long, val totalBytes: Long) : TaskState

    /** Android showed its install prompt; waiting for the user to answer it. */
    data object Installing : TaskState

    /** Moving game data into Android/obb: file [file] of [files], [doneBytes] of [totalBytes] of all of them. */
    data class PlacingData(val file: Int, val files: Int, val doneBytes: Long, val totalBytes: Long) : TaskState

    /** The app is installed (or nothing needed installing); the job is tidying up. */
    data class Finishing(val step: FinishStep) : TaskState

    data object Done : TaskState

    /**
     * [blocked]: trying the same catalog entry again fails the same way unless what is installed,
     * the catalog entry or the server changes: the downloaded file cannot go over what is installed
     * (the pre-install check blocked it, or Android refused it as another publisher's or an older
     * version), its game data may not go into the installed game, or the file on the server is not
     * the size the entry gives. "Update all" leaves such a task out. [kind] says whether a screen
     * can offer something for it.
     */
    data class Failed(val message: String, val blocked: Boolean = false, val kind: FailureKind = FailureKind.Other) : TaskState

    /** A job is running for this task right now. */
    val isBusy: Boolean
        get() = when (this) {
            is Preparing, is WaitingForDownload, is Checking, is Downloading, is Verifying,
            is Unpacking, is WaitingForInstall, is HandingOver, Installing, is PlacingData, is Finishing -> true
            is Paused, is ReadyToInstall, Done, is Failed -> false
        }

    /** The task still needs time or attention. */
    val isActive: Boolean get() = isBusy || this is ReadyToInstall

    /**
     * The job is working on files (fetching, reading, copying the APK into Android's installer,
     * moving game data, finishing), which is what keeps the download service (and its wake lock)
     * running, so taking the headset off does not suspend a multi-gigabyte copy. Waiting for the
     * user (the system prompt, another game's install) does not.
     */
    val keepsServiceRunning: Boolean
        get() = when (this) {
            is Preparing, is WaitingForDownload, is Downloading, is Verifying, is Checking,
            is Unpacking, is HandingOver, is PlacingData, is Finishing -> true
            is Paused, is ReadyToInstall, is WaitingForInstall, Installing, Done, is Failed -> false
        }

    /** Pause (or Stop) can stop the job here and keep what is downloaded. */
    val canStop: Boolean
        get() = when (this) {
            is Preparing, is WaitingForDownload, is Checking, is Downloading, is Verifying,
            is Unpacking, is WaitingForInstall, is HandingOver, Installing -> true
            else -> false
        }

    /** Stopping here leaves the download complete, ready to install (the install is what stops). */
    val stopsBeforeInstall: Boolean
        get() = this is WaitingForInstall || this is HandingOver || this == Installing
}

/** What a job does for the game, which decides how its outcome is worded. */
enum class JobKind { Install, Update, Restore }

/** The coarse steps of a job, in the order they run, for "Step 2 of 4". */
enum class JobStep(val label: String) {
    CheckData("checking game data"),
    Download("downloading"),
    CheckApp("checking the app"),

    /** A packed release: writing its files out. Runs after the download and before [CheckApp]. */
    Unpack("unpacking"),
    Install("installing"),
    Finish("finishing"),
}

/**
 * [steps] are the steps this job runs (empty until it knows them, and when it is not running);
 * [stopping] is true from the moment Pause or Stop was pressed until the job has stopped; [job]
 * says whether it installs, updates or restores the game.
 */
data class GameTask(
    val game: Game,
    val state: TaskState,
    val steps: List<JobStep> = emptyList(),
    val stopping: Boolean = false,
    val job: JobKind = JobKind.Install,
)

/**
 * The steps a job runs: checking game data in place, downloading, unpacking a packed release,
 * checking the APK, installing, finishing. [unpacks] is true only for an entry whose files have to be
 * written out of an archive first, so no other source's job claims a step it does not run.
 */
fun jobSteps(checksData: Boolean, downloads: Boolean, checksApp: Boolean, unpacks: Boolean = false): List<JobStep> = listOfNotNull(
    JobStep.CheckData.takeIf { checksData },
    JobStep.Download.takeIf { downloads },
    JobStep.Unpack.takeIf { unpacks },
    JobStep.CheckApp.takeIf { checksApp },
    JobStep.Install,
    JobStep.Finish,
)

/** The step [state] belongs to; null for states before or after the steps (getting ready, paused, done...). */
fun stepOf(state: TaskState): JobStep? = when (state) {
    is TaskState.Checking -> if (state.kind == CheckKind.GameData) JobStep.CheckData else JobStep.CheckApp
    is TaskState.Downloading, is TaskState.Verifying -> JobStep.Download
    is TaskState.Unpacking -> JobStep.Unpack
    is TaskState.WaitingForInstall, is TaskState.HandingOver, TaskState.Installing, is TaskState.PlacingData -> JobStep.Install
    is TaskState.Finishing -> JobStep.Finish
    else -> null
}

/** "Step 2 of 4: downloading" for [task], or null when its state is not one of its steps. */
fun stepText(task: GameTask): String? {
    val step = stepOf(task.state) ?: return null
    val index = task.steps.indexOf(step)
    if (index < 0 || task.steps.size < 2) return null
    return "Step ${index + 1} of ${task.steps.size}: ${step.label}"
}
