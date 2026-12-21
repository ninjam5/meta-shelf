package dev.questshelf.ui

import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.TaskState
import dev.questshelf.util.formatBytes
import dev.questshelf.util.formatEta
import kotlin.reflect.KClass

/*
 * How tasks are counted. The rail badge, the Downloads page's header and the activity indicator all
 * count with [taskCounts], so the three never disagree about how much work there is. Pure and tested
 * (TaskTextTest, TaskUiTest).
 */

/** What a task is doing, in the words of the Downloads page's header. */
enum class TaskGroup {
    /** The system install prompt waits for the user. */
    ToConfirm,

    /** Getting ready, checking game data in place, downloading or checking a downloaded file. */
    Downloading,

    /** Waiting for the one download slot. */
    InLine,

    /** Unpacking a release, checking the app, waiting for or running the install, placing game data, finishing. */
    Installing,

    /** Downloaded; waits for the Install button. */
    Ready,
    Failed,
    Paused,

    /** Done: listed until removed from the list, but not counted. */
    Finished,
}

fun taskGroup(state: TaskState): TaskGroup = when (state) {
    TaskState.Installing -> TaskGroup.ToConfirm
    is TaskState.Preparing, is TaskState.Downloading, is TaskState.Verifying -> TaskGroup.Downloading
    is TaskState.Checking -> if (state.kind == CheckKind.GameData) TaskGroup.Downloading else TaskGroup.Installing
    is TaskState.WaitingForDownload -> TaskGroup.InLine
    is TaskState.WaitingForInstall, is TaskState.HandingOver, is TaskState.PlacingData, is TaskState.Finishing,
    // After the download, and before the app is checked: the install stage, not a download.
    is TaskState.Unpacking -> TaskGroup.Installing
    is TaskState.ReadyToInstall -> TaskGroup.Ready
    is TaskState.Failed -> TaskGroup.Failed
    is TaskState.Paused -> TaskGroup.Paused
    TaskState.Done -> TaskGroup.Finished
}

/**
 * The group of [task]. As [taskGroup] of its state, except a stop that waits for Android's answer
 * after the hand-over (the prompt was up when Stop was pressed): that is not one to confirm, it is an
 * install Android is answering about, which may still go in (`stoppingDetail`).
 */
fun taskGroup(task: GameTask): TaskGroup =
    if (stopWaitsForAndroid(task)) TaskGroup.Installing else taskGroup(task.state)

/** [task]'s Stop was pressed while the system prompt was up: QuestShelf waits for Android's answer to it. */
fun stopWaitsForAndroid(task: GameTask): Boolean = task.stopping && task.state == TaskState.Installing

/** How many tasks are in each [TaskGroup]. */
data class TaskCounts(val byGroup: Map<TaskGroup, Int>) {
    operator fun get(group: TaskGroup): Int = byGroup[group] ?: 0

    /** Every task that is not finished: the rail badge's number, and the jobs in the activity indicator. */
    val total: Int get() = byGroup.filterKeys { it != TaskGroup.Finished }.values.sum()

    val failed: Int get() = this[TaskGroup.Failed]
    val paused: Int get() = this[TaskGroup.Paused]
}

fun taskCounts(tasks: Collection<GameTask>): TaskCounts = TaskCounts(tasks.groupingBy { taskGroup(it) }.eachCount())

/** "1 to confirm, 1 downloading, 2 in line, 1 failed": the groups that have tasks, in the page's order; null for none. */
fun countsText(counts: TaskCounts): String? {
    val words = listOf(
        TaskGroup.ToConfirm to "to confirm",
        TaskGroup.Downloading to "downloading",
        TaskGroup.InLine to "in line",
        TaskGroup.Installing to "installing",
        TaskGroup.Ready to "ready to install",
        TaskGroup.Failed to "failed",
        TaskGroup.Paused to "paused",
    )
    return words.filter { counts[it.first] > 0 }.joinToString(", ") { "${counts[it.first]} ${it.second}" }.ifEmpty { null }
}

/**
 * The Downloads page's header: what each task does ([countsText]), then how much is left to download
 * and about how long it takes at the current speed. Only running and waiting downloads count;
 * paused ones do not. A download that has not started yet counts at the game's full size, as an
 * upper bound ("up to"), since part of it may already be on the headset; one whose size is not known
 * (an update, which downloads only what changed, or a catalog without sizes, or a file being checked)
 * leaves the amount out rather than guess. [installedVersions] is the installed list on screen: a
 * game in it that is waiting to download is an update even before its job has said so.
 */
fun downloadsHeader(tasks: Collection<GameTask>, installedVersions: Map<String, Long>): String? {
    val counts = countsText(taskCounts(tasks)) ?: return null
    var left = 0L
    var known = true
    var upperBound = false
    var speed = 0L
    for (task in tasks) {
        when (val state = task.state) {
            is TaskState.Downloading -> if (state.totalBytes > 0) {
                left += (state.totalBytes - state.doneBytes).coerceAtLeast(0)
                speed = maxOf(speed, state.bytesPerSecond)
            } else {
                known = false
            }
            is TaskState.Preparing, is TaskState.WaitingForDownload -> {
                val update = task.job == JobKind.Update || installedVersions.containsKey(task.game.packageName)
                if (!update && task.game.totalBytes > 0) {
                    left += task.game.totalBytes
                    upperBound = true
                } else {
                    known = false
                }
            }
            // Between files: how much of the job is left to download is not in the state.
            is TaskState.Verifying -> known = false
            is TaskState.Checking -> if (state.kind == CheckKind.GameData) known = false
            else -> Unit
        }
    }
    val parts = mutableListOf(counts)
    if (known && left > 0) {
        val upTo = if (upperBound) "up to " else ""
        parts += "$upTo${formatBytes(left)} left"
        formatEta(left, speed).takeIf { it.isNotEmpty() }?.let { parts += "${upTo}about ${it.removeSuffix(" left")}" }
    }
    return parts.joinToString("  ·  ")
}

/**
 * When each task entered its current kind of state, so "how long in the system prompt" does not start
 * over when a page is opened again. `AppRoot` records every change as it happens; a task card reads it.
 */
class TaskStateTimes {
    private val entered = HashMap<String, Pair<KClass<out TaskState>, Long>>()

    /** When task [id] entered a state of [state]'s kind; [now] if this is the first time it is seen in it. */
    @Synchronized
    fun enteredAt(id: String, state: TaskState, now: Long): Long {
        val kind = state::class
        val known = entered[id]
        if (known != null && known.first == kind) return known.second
        entered[id] = kind to now
        return now
    }

    /** Forgets tasks that are gone. */
    @Synchronized
    fun keepOnly(ids: Set<String>) {
        entered.keys.retainAll(ids)
    }
}
