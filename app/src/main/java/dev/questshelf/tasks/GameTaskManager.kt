package dev.questshelf.tasks

import android.content.Context
import dev.questshelf.NoticeAction
import dev.questshelf.NoticeKind
import dev.questshelf.Notices
import dev.questshelf.TaskController
import dev.questshelf.data.Game
import dev.questshelf.data.PackageNames
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.DownloadService
import dev.questshelf.download.FatalDownloadException
import dev.questshelf.download.FileDownloader
import dev.questshelf.download.FileSizeMismatchException
import dev.questshelf.install.AppInstaller
import dev.questshelf.install.InstallProgress
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledVersions
import dev.questshelf.install.ObbInstaller
import dev.questshelf.storage.GameDataJobs
import dev.questshelf.update.ApkVerdict
import dev.questshelf.update.DownloadFolderRecord
import dev.questshelf.update.FolderRecord
import dev.questshelf.update.InstallRecord
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.InstalledNow
import dev.questshelf.update.PackageFacts
import dev.questshelf.update.PendingUpdate
import dev.questshelf.update.RecordedFile
import dev.questshelf.update.UpdatePlan
import dev.questshelf.update.checkDownloadedApk
import dev.questshelf.update.gameDataRefusal
import dev.questshelf.update.installedByAnother
import dev.questshelf.update.needsApkStep
import dev.questshelf.update.normalizeSha256
import dev.questshelf.update.planUpdate
import dev.questshelf.unpack.ReleaseArchive
import dev.questshelf.unpack.ReleaseContents
import dev.questshelf.unpack.ReleaseFormatException
import dev.questshelf.unpack.ReleaseUnpacker
import dev.questshelf.update.resolveAbandoned
import dev.questshelf.util.SafePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A job ends with [failure], worded for the user (a download that could not finish, not enough space). */
private class JobFailedException(val failure: TaskState.Failed) : IOException(failure.message)

/**
 * Decides, under one lock, which comes first in a job: a stop, or the job's point of no return.
 * That point is committing the APK to Android (after it only Android's answer ends the install),
 * or, with no APK to install, starting to put game data in place for the installed game. Before
 * it a stop cancels the job; after it the job is never cut short: a stop only asks Android to drop
 * the install it holds, and the job is waited for. Internal for its tests.
 */
internal class JobGate {
    private var stopRequested = false
    private var committed = false
    private var abandon: (() -> Unit)? = null

    val isCommitted: Boolean
        @Synchronized get() = committed

    val isStopRequested: Boolean
        @Synchronized get() = stopRequested

    /** The job reaches its point of no return. False if a stop came first: then it must not go on. */
    @Synchronized
    fun commit(): Boolean {
        if (stopRequested) return false
        committed = true
        return true
    }

    /** Android installed the app: whatever was asked meanwhile, the job now runs to its end. */
    @Synchronized
    fun installed() {
        committed = true
        abandon = null
    }

    /** Android holds the APK; [action] asks it to drop the install. Runs at once if a stop came already. */
    fun onAbandon(action: () -> Unit) {
        val stopNow = synchronized(this) {
            abandon = action
            stopRequested
        }
        if (stopNow) action()
    }

    /** Android answered: there is nothing left to ask it to drop. */
    @Synchronized
    fun answered() {
        abandon = null
    }

    /**
     * Asks the job to stop. True: it was not committed, so cancelling it is safe. False: it is past
     * its point of no return; Android was asked to drop its install, if it holds one, and the job
     * must be waited for.
     */
    fun stop(): Boolean {
        val action = synchronized(this) {
            stopRequested = true
            if (!committed) return true
            abandon
        }
        action?.invoke()
        return false
    }

    /** Stops the job only if it is not committed yet. True if it was (cancel it); false leaves it alone. */
    @Synchronized
    fun stopIfNotCommitted(): Boolean {
        if (committed) return false
        stopRequested = true
        return true
    }
}

/** A running job and the gate that decides whether a stop may still cancel it. */
private class Running(val job: Job, val gate: JobGate)

/**
 * Runs the whole job for a game: download what is needed, check the downloaded APK, install it,
 * put the game data in place, and remove game data the new version no longer uses. One download
 * runs at a time, and one install at a time. An update follows the order in [installAll].
 */
class GameTaskManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val downloader: FileDownloader,
    private val apkInstaller: AppInstaller,
    private val obbInstaller: ObbInstaller,
    private val installedApps: InstalledVersions,
    private val isAppInForeground: () -> Boolean,
    private val headersFor: (String) -> Map<String, String>,
    /** The files one of an entry's files really is. A source that splits a release answers with all its parts. Replaced in tests. */
    private val volumesOf: suspend (RemoteFile) -> List<RemoteFile> = { listOf(it) },
    /**
     * The password a release of this entry is packed with, or null when its listed files are used as
     * they are (the library the entry came from answers, see `CatalogSource.releasePasswordOf`).
     * Never shown, never part of a message. Replaced in tests by a plain "this entry is packed".
     */
    private val releasePassword: (Game) -> String? = { null },
    /** What a release's archive holds, read from its own header. Replaced in tests. */
    private val readContents: suspend (password: String, volumes: List<File>, packageName: String) -> ReleaseContents = { password, volumes, packageName ->
        ReleaseArchive(password).read(volumes, packageName)
    },
    /** Writes the files a release holds, through [targetOf]. Replaced in tests. */
    private val writeRelease: suspend (
        password: String,
        volumes: List<File>,
        targetOf: (name: String) -> File?,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ) -> Unit = { password, volumes, targetOf, onProgress -> ReleaseUnpacker(password).unpack(volumes, targetOf, onProgress) },
    private val notices: Notices,
    /** What QuestShelf installed and checked, per package. */
    private val installRecords: InstallRecordStore,
    /** Reads the downloaded APK and the installed copy before the system install. */
    private val packageFacts: PackageFacts,
    /** Deletes a folder and everything in it; false if anything is left. Replaced in tests. */
    private val deleteTree: (File) -> Boolean = { it.deleteRecursively() },
    /** The version an archive record kept saves for, or null if the package is not archived; changes some failure messages. */
    private val archivedVersion: (packageName: String) -> Long? = { null },
    /** SHA-256 of a file, reporting bytes read; may throw to stop. Replaced in tests. */
    private val hash: (File, (Long) -> Unit) -> String = { file, progress -> FileDownloader.sha256(file, progress) },
    /** How long to wait for Android's list of installed apps to show a finished install before saying Done anyway. */
    private val installedListTimeoutMs: Long = 30_000,
    /** Wall-clock time, for when a retry starts. Replaced in tests. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** The wait before retry n is n times this. Replaced in tests. */
    private val retryDelayMs: Long = RETRY_DELAY_MS,
    /** With no byte for this long, a download is shown as waiting for the server. Replaced in tests. */
    private val stallAfterMs: Long = STALL_AFTER_MS,
    /** How often a job that cannot show the system prompt yet looks again (shortened in tests). */
    private val installWaitPollMs: Long = INSTALL_WAIT_POLL_MS,
    /** Told of every state a task is set to, in the order they are set; tests check the order of phases with it. */
    private val onStateChange: (gameId: String, state: TaskState) -> Unit = { _, _ -> },
    /** Downloads one file ([FileDownloader.download]). Replaced in tests by a server that misbehaves in ways a real one rarely does. */
    private val fetch: suspend (
        file: RemoteFile,
        dest: File,
        headers: Map<String, String>,
        onVerify: (doneBytes: Long, totalBytes: Long) -> Unit,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ) -> Unit = { file, dest, headers, onVerify, onProgress -> downloader.download(file, dest, headers, onVerify, onProgress) },
) : TaskController, GameDataJobs {
    private val _tasks = MutableStateFlow<Map<String, GameTask>>(emptyMap())
    override val tasks: StateFlow<Map<String, GameTask>> = _tasks.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Running>()
    private val downloadSlot = Semaphore(1)
    private val installLock = Mutex()

    /** Title of the game holding the download slot, and the tasks waiting for it, in order (the semaphore is fair). */
    @Volatile
    private var slotHolder: String? = null
    private val slotLine = mutableListOf<String>()

    /** Title of the game holding the install lock. */
    @Volatile
    private var installHolder: String? = null

    /** The steps of each running job, what kind of job it is, and the tasks being stopped right now. */
    private val stepsOf = ConcurrentHashMap<String, List<JobStep>>()
    private val kindOf = ConcurrentHashMap<String, JobKind>()
    private val stopping: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Ready tasks already told about when the app came back on screen, so each is told once. */
    private val announced: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Held while a download folder is checked against its catalog entry, discarded or written to first. */
    private val folderLock = Mutex()

    /** The version each finished task left installed, where known: a scan that no longer shows it ends the task. */
    private val doneVersions = ConcurrentHashMap<String, Long>()

    init {
        // Keep the foreground service running exactly while a job works on files (see keepsServiceRunning).
        scope.launch {
            tasks
                .map { all -> all.values.any { it.state.keepsServiceRunning } }
                .distinctUntilChanged()
                .collect { working ->
                    if (working) DownloadService.start(context) else DownloadService.stop(context)
                }
        }
        // A finished task must not keep saying "Installed" for a game a scan of this run no longer shows.
        scope.launch {
            installedApps.versions.collect { versions -> if (versions.isNotEmpty()) dropUninstalledDone(versions) }
        }
    }

    /**
     * Removes finished tasks whose game [versions] (a successful scan) no longer lists, or lists at
     * another version than the one the task installed.
     */
    private fun dropUninstalledDone(versions: Map<String, Long>) {
        _tasks.update { all ->
            all.filterNot { (id, task) ->
                if (task.state != TaskState.Done) return@filterNot false
                val now = versions[task.game.packageName] ?: return@filterNot true
                doneVersions[id]?.let { it != now } == true
            }
        }
    }

    val downloadRoot: File
        get() = context.getExternalFilesDir("downloads") ?: File(context.filesDir, "downloads")

    /** The game's download folder. Throws if its name could point anywhere but directly inside [downloadRoot]. */
    @Throws(IOException::class)
    private fun dirFor(game: Game): File = SafePaths.childOf(downloadRoot, game.safeId)

    /** Where [file] is downloaded to inside [dir]. */
    @Throws(IOException::class)
    private fun fileIn(dir: File, file: RemoteFile): File = SafePaths.childOf(dir, file.fileName)

    /**
     * Guards starting a job against [followCatalog] deleting the same task's folder: a job starts
     * only while its folder is not being deleted ([retiring]), and the folder is deleted only while
     * no job of the task has started since it was decided.
     */
    private val startLock = Any()

    /** Tasks whose download folder [followCatalog] is deleting right now; they cannot be started meanwhile. */
    private val retiring = mutableSetOf<String>()

    /** Starts, resumes or retries the job for [game]. Finished files of this exact entry are not downloaded again. */
    override fun start(game: Game) {
        synchronized(startLock) { startLocked(game) }
    }

    private fun startLocked(game: Game) {
        // Its folder is being deleted (the catalog lists another version, or Delete was pressed): the
        // task goes with it.
        if (game.id in retiring || game.safeId in deletingFolders) return
        if (_tasks.value[game.id]?.state?.isBusy == true) return
        announced -= game.id
        stepsOf.remove(game.id)
        doneVersions.remove(game.id)
        setState(game, TaskState.Preparing(PrepStep.CheckingInstalled))
        val gate = JobGate()
        val job = scope.launch {
            try {
                runPipeline(game, gate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: JobFailedException) {
                setState(game, e.failure)
            } catch (e: Exception) {
                val message = e.message?.takeIf { it.isNotBlank() }
                    ?: "The job for ${game.title} stopped because of an unexpected error. Press Try again."
                setState(game, TaskState.Failed(message))
            }
        }
        jobs[game.id] = Running(job, gate)
    }

    /**
     * Stops [id]'s job and returns once it has ended. Before its point of no return ([JobGate]) the
     * job is cancelled. After it, it is not cut short: Android is asked to drop the install it holds
     * (it may not), and the job is waited for. It then ends with what really happened: installed and
     * finished, refused, or dropped.
     */
    private suspend fun stopJob(id: String) {
        val running = jobs[id] ?: return
        if (running.gate.stop()) running.job.cancelAndJoin() else running.job.join()
        jobs.remove(id, running)
    }

    /**
     * Why [task]'s download cannot be deleted now, or null if it can: the one rule
     * ([deleteRefusal] in JobMessages, the pages' rule too), with whether its job is past its point
     * of no return. A job whose task already shows how it ended (failed, ready, paused) does nothing
     * more, even in the moment before its coroutine has finished, so it does not count as committed.
     */
    private fun deleteRefusalNow(task: GameTask): DeleteRefusal? {
        val running = jobs[task.game.id]
        val committed = running != null && running.job.isActive && running.gate.isCommitted && task.state.isBusy
        return deleteRefusal(task.state, committed)
    }

    /**
     * Before [task]'s download is deleted: decides whether it may be and stops its job, in one step
     * with the job's gate ([JobGate.stopIfNotCommitted]), so a job that reaches its point of no
     * return meanwhile is refused, never waited for. Returns null once no job of the task runs any
     * more; otherwise why the delete is refused (nothing was stopped then).
     */
    private suspend fun stopForDelete(task: GameTask): DeleteRefusal? {
        val id = task.game.id
        val current = _tasks.value[id] ?: task
        deleteRefusalNow(current)?.let { return it }
        val running = jobs[id] ?: return null
        if (running.job.isActive) {
            if (current.state.isBusy) {
                if (!running.gate.stopIfNotCommitted()) {
                    // It reached its point of no return since it was looked at.
                    return deleteRefusal(_tasks.value[id]?.state ?: current.state, committed = true)
                }
                running.job.cancelAndJoin()
            } else {
                // Its task already shows how it ended; only its coroutine is still finishing.
                running.job.join()
            }
        }
        jobs.remove(id, running)
        return null
    }

    /**
     * Stops the job but keeps what was fetched so far. During the download it becomes Paused (or
     * ready to install, if everything is there). While it waits for another install or copies the
     * APK, it becomes ready to install again. Once the APK is committed to Android, Android is asked
     * to drop the install and the task keeps saying it is stopping until Android answers: dropped or
     * refused, it is ready to install again ([ReadyWhy.Stopped]); installed after all, the job
     * finishes as usual. The task says it is stopping at once. Nothing is stopped once Android has
     * installed the app or game data is being moved ([TaskState.canStop]).
     */
    override fun pause(id: String) {
        val task = _tasks.value[id] ?: return
        val state = task.state
        if (!state.canStop || !stopping.add(id)) return
        _tasks.update { all -> all[id]?.let { all + (id to it.copy(stopping = true)) } ?: all }
        scope.launch {
            val reachedAndroid = jobs[id]?.gate?.isCommitted == true
            stopJob(id)
            val now = _tasks.value[id]?.state
            stopping -= id
            // The job ended on its own while it was being stopped (installed, or failed): keep that.
            if (now == null || now == TaskState.Done || now is TaskState.Failed) {
                _tasks.update { all -> all[id]?.let { all + (id to it.copy(stopping = false)) } ?: all }
                return@launch
            }
            val next = if (reachedAndroid || state.stopsBeforeInstall || now.stopsBeforeInstall) {
                TaskState.ReadyToInstall(ReadyWhy.Stopped)
            } else {
                // A pause during the download (or while the downloaded app is checked): what is on
                // disk says what it is, "Downloaded" if nothing is left to fetch.
                try {
                    withContext(Dispatchers.IO) { stateFromDisk(task.game) }
                } catch (e: IOException) {
                    TaskState.Failed(e.message ?: "Could not read the downloaded files")
                }
            }
            setState(task.game, next)
        }
    }

    /**
     * Stops the job and deletes its downloaded files. If they cannot all be deleted, the task
     * stays, as [TaskState.Failed] with the reason, so the user sees it and can try again.
     * The update is abandoned, so game data it already placed in Android/obb is cleaned up
     * ([abandonUpdate]). Refused, with a notice saying why ([deleteRefusal]), while the game waits in
     * line for another install, while its app is with Android, or once the job is past its point of
     * no return; decided again in one step with stopping the job ([stopForDelete]), so a job that
     * reaches that point meanwhile is refused too, never waited for.
     */
    override fun cancel(id: String) {
        val task = _tasks.value[id] ?: return
        deleteRefusalNow(task)?.let { refusal ->
            notices.show(deleteRefusedText(task.game.title, refusal))
            return
        }
        scope.launch {
            // No job of this game starts while its folder is being deleted.
            withFolderClaimed(task.game.safeId) {
                val problem = folderLock.withLock {
                    stopForDelete(task)?.let { refusal ->
                        notices.show(deleteRefusedText(task.game.title, refusal))
                        return@withFolderClaimed
                    }
                    try {
                        val deleted = withContext(Dispatchers.IO) { deleteTree(dirFor(task.game)) }
                        if (deleted) null else "Could not delete all downloaded files of ${task.game.title}. Try again."
                    } catch (e: IOException) {
                        "Could not delete the downloaded files of ${task.game.title}: ${e.message}"
                    }
                }
                if (problem == null) {
                    abandonUpdate(task.game)
                    _tasks.update { it - id }
                } else {
                    setState(task.game, TaskState.Failed(problem))
                }
            }
        }
    }

    /** Download folders being deleted by [cancel] or [deleteDownloadFolder]; no job starts on one meanwhile. Guarded by [startLock]. */
    private val deletingFolders = mutableSetOf<String>()

    /**
     * Runs [block] while no job can start on download [folder] ([start] ignores a game whose folder
     * this is). A job that started before is not affected: [block] stops it itself ([stopForDelete]).
     */
    private suspend fun <T> withFolderClaimed(folder: String, block: suspend () -> T): T {
        val mine = synchronized(startLock) { deletingFolders.add(folder) }
        try {
            return block()
        } finally {
            if (mine) synchronized(startLock) { deletingFolders -= folder }
        }
    }

    /**
     * [game]'s download is gone and its update will not finish: clean up the game data it placed
     * (see [cleanUpPending]). Called only once the game's job has ended, so its own install is not
     * still with Android; an install from an earlier run that Android still holds keeps the data
     * ([cleanUpPending] asks).
     */
    private suspend fun abandonUpdate(game: Game) {
        val entry = DownloadFolderRecord.recordFor(game)
        cleanUpPending(game.packageName, exceptTask = game.id, scan = true, title = game.title) { item ->
            item.entry != entry
        }
    }

    /**
     * True while a job of [packageName]'s game runs (it may be placing game data in
     * `Android/obb/<package>`, or be about to), or has finished it in this run and a scan has not
     * dropped it yet: until Android's list shows the new install, a scan may not list the package,
     * yet its game data is the installed game's.
     */
    override fun isUsingGameData(packageName: String): Boolean =
        _tasks.value.values.any { task ->
            task.game.packageName == packageName &&
                (task.state.isBusy || task.state == TaskState.Done || jobs[task.game.id]?.job?.isActive == true)
        }

    /** Removes a finished task from the list. */
    override fun dismiss(id: String) {
        if (_tasks.value[id]?.state is TaskState.Done) _tasks.update { it - id }
    }

    /**
     * Run for every published catalog. Brings back unfinished downloads that are still on disk,
     * but only those whose folder belongs to the entry the catalog lists now; a folder from another
     * version is deleted instead, never offered for install. A task whose game changed in the
     * catalog follows it (see [followCatalog]). Downloads found cut off (QuestShelf closed while they
     * ran) are told about in one notice with a way to the Downloads page. Last, game data placed
     * for updates that can no longer finish (no task, no folder of their entry) is cleaned up
     * ([sweepPending]). The returned job ends when all of that is done.
     */
    fun restore(games: List<Game>): Job {
        catalogGames = games
        return scope.launch(Dispatchers.IO) {
            val folders = downloadRoot.list()?.toSet().orEmpty()
            val cutOff = mutableListOf<String>()
            for (game in games) {
                val task = _tasks.value[game.id]
                if (task != null) {
                    followCatalog(task, game)
                    continue
                }
                if (game.safeId in folders) {
                    val restored = restoreFromDisk(game)
                    if (restored is TaskState.Paused && !restored.byUser) cutOff += game.title
                }
            }
            interruptedDownloadsText(cutOff)?.let { notices.post(it, NoticeKind.Info, NoticeAction.OpenDownloads) }
            sweepPending()
        }
    }

    /** Brings back [game]'s task from its folder; returns the state it was given, or null if none was. */
    private suspend fun restoreFromDisk(game: Game): TaskState? = folderLock.withLock {
        if (_tasks.value.containsKey(game.id)) return@withLock null
        val state = try {
            if (discardIfStale(game)) {
                notices.show(
                    "An unfinished download of ${game.title} was for a different version than your library lists " +
                        "now, so it was deleted. Download it again from the Library.",
                )
                return@withLock null
            }
            // Nobody pressed Pause: QuestShelf closed while it downloaded.
            when (val fromDisk = stateFromDisk(game)) {
                is TaskState.Paused -> fromDisk.copy(byUser = false)
                else -> fromDisk
            }
        } catch (e: IOException) {
            TaskState.Failed(e.message ?: "Could not read the downloaded files")
        }
        if (state is TaskState.Paused && state.doneBytes == 0L) return@withLock null
        var added = false
        _tasks.update {
            added = !it.containsKey(game.id)
            if (added) it + (game.id to GameTask(game, state)) else it
        }
        if (!added) return@withLock null
        onStateChange(game.id, state)
        state
    }

    /**
     * The catalog now lists [game] differently from the entry [task] was started for (another
     * version, other files). Its download no longer fits:
     * - still downloading or checking: stopped, its folder emptied, and started again with the new entry
     *   (which cleans up game data the old entry placed, when it starts);
     * - paused, ready to install or failed: its folder is deleted, game data the old entry's update
     *   placed is cleaned up ([abandonUpdate]), and the task removed; unless its job was started
     *   since [task] was read, which leaves it alone (decided under [startLock], see [retire]);
     * - installing, copying data or done: left alone (the install is under way or over), also when
     *   the job reached Android while this was being decided.
     */
    private suspend fun followCatalog(task: GameTask, game: Game) {
        if (DownloadFolderRecord.recordFor(task.game) == DownloadFolderRecord.recordFor(game)) return
        when (task.state) {
            // The install is under way or over.
            is TaskState.HandingOver, TaskState.Installing, is TaskState.PlacingData, is TaskState.Finishing,
            TaskState.Done -> return
            is TaskState.Preparing, is TaskState.WaitingForDownload, is TaskState.Downloading, is TaskState.Verifying,
            is TaskState.Unpacking, is TaskState.Checking, is TaskState.WaitingForInstall -> {
                val running = jobs[game.id]
                if (running != null) {
                    // It reached its point of no return meanwhile: the install is under way.
                    if (running.job.isActive && !running.gate.stopIfNotCommitted()) return
                    running.job.cancelAndJoin()
                    jobs.remove(game.id, running)
                }
                _tasks.update { it - game.id }
                notices.show(
                    "Your library now lists a different version of ${game.title}, so its download started again " +
                        "with that version.",
                )
                start(game)
            }
            is TaskState.Paused, is TaskState.ReadyToInstall, is TaskState.Failed -> folderLock.withLock {
                // Decided again here, against a job starting (startLock): if the task changed since
                // it was read (Install or Resume was pressed meanwhile), it is left alone. Its state
                // is one no job works in, so no job touches the folder while it is deleted, and none
                // can start until the task is gone ([retiring]).
                val claimed = synchronized(startLock) {
                    (_tasks.value[game.id] == task).also { if (it) retiring += game.id }
                }
                if (!claimed) return
                try {
                    retire(task, game)
                } finally {
                    synchronized(startLock) { retiring -= game.id }
                }
            }
        }
    }

    /**
     * Deletes the folder of [task], whose job is not running and cannot start, because the catalog
     * now lists [game] instead; cleans up game data the old entry's update placed ([abandonUpdate])
     * and removes the task. Call with [folderLock] held and the task in [retiring].
     */
    private suspend fun retire(task: GameTask, game: Game) {
        val deleted = try {
            withContext(Dispatchers.IO) { deleteTree(dirFor(game)) }
        } catch (e: IOException) {
            false
        }
        if (!deleted) {
            setState(
                game,
                TaskState.Failed(
                    "Your library now lists a different version of ${game.title}, but the earlier download " +
                        "could not be deleted. Press Delete download, or try again.",
                ),
            )
            return
        }
        // The old entry's update is abandoned: its game data in Android/obb goes too.
        abandonUpdate(task.game)
        _tasks.update { if (it[game.id] == task) it - game.id else it }
        if (task.state !is TaskState.Failed) {
            notices.show(
                "Your library now lists a different version of ${game.title}, so its earlier download was " +
                    "deleted. Download it again from the Library.",
            )
        }
    }

    /**
     * Deletes one folder of downloaded files, stopping its task first if there is one.
     * Throws an [IOException] if [folder] is not a plain folder name directly inside
     * [downloadRoot] (nothing is touched then), if its task's job is past its point of no return
     * (nothing is touched then either; [deleteRefusal] says why), or if not everything could be
     * deleted. The message is written to follow "Could not delete ...: ". It returns only once the
     * folder is deleted: whether the job may still be stopped is decided in one step with stopping
     * it ([JobGate.stopIfNotCommitted]), so a job that reached its point of no return just before is
     * refused too, never waited for (it could otherwise finish installing while this waited, and
     * this would return as if it had deleted). No job can start on [folder] while it runs, whether it
     * had a task or not ([withFolderClaimed]). A notice about game data of an unfinished update
     * names the game by its catalog title where the catalog knows it ([titleFor]).
     */
    override suspend fun deleteDownloadFolder(folder: String) {
        val dir = SafePaths.childOf(downloadRoot, folder)
        withFolderClaimed(folder) { deleteClaimedFolder(folder, dir) }
    }

    /** [deleteDownloadFolder] once no job can start on [folder] any more. */
    private suspend fun deleteClaimedFolder(folder: String, dir: File) {
        // Under folderLock, like every other check of a folder against its entry and every other
        // delete of one: a catalog publish (restore) cannot bring a task back for this folder while
        // it goes, and nothing else deletes or prepares it meanwhile.
        val (task, record) = folderLock.withLock {
            // Looked up only now: a job started just before the claim has its task by now.
            val task = _tasks.value.values.firstOrNull { it.game.safeId == folder }
            if (task != null) {
                stopForDelete(task)?.let { refusal -> throw IOException(deleteRefusedReason(refusal)) }
                _tasks.update { it - task.game.id }
            }
            // Which entry the folder was for, read before it goes (there may be no task, after a restart).
            val record = withContext(Dispatchers.IO) {
                try {
                    readFolderRecord(dir)
                } catch (e: IOException) {
                    null
                }
            }
            val deleted = withContext(Dispatchers.IO) { deleteTree(dir) }
            if (!deleted) throw IOException("some files in $folder could not be deleted. Try again.")
            task to record
        }
        // The update of that entry is abandoned: game data it placed in Android/obb is cleaned up.
        if (task != null) {
            abandonUpdate(task.game)
        } else if (record != null && PackageNames.isValid(record.packageName)) {
            cleanUpPending(record.packageName, exceptTask = null, scan = true, title = titleFor(folder, record.packageName)) { item ->
                item.entry != record || item.folder != folder
            }
        }
    }

    /** The games of the catalog last given to [restore], to name a game whose task is gone. */
    @Volatile
    private var catalogGames: List<Game> = emptyList()

    /**
     * The title to name a download [folder] of [packageName] by: the catalog game of that folder,
     * else the catalog game of that package, else (the catalog does not know it) the folder's name.
     */
    private fun titleFor(folder: String, packageName: String): String {
        val games = catalogGames
        return (games.firstOrNull { it.safeId == folder } ?: games.firstOrNull { it.packageName == packageName })?.title
            ?: folder
    }

    private fun setState(game: Game, state: TaskState) {
        val busy = state.isBusy
        val task = GameTask(
            game = game,
            state = state,
            steps = if (busy) stepsOf[game.id].orEmpty() else emptyList(),
            stopping = busy && game.id in stopping,
            job = kindOf[game.id] ?: JobKind.Install,
        )
        _tasks.update { it + (game.id to task) }
        onStateChange(game.id, state)
    }

    /** Sets [state] only if [game]'s task is still in a state [current] accepts (a stop may have replaced it). */
    private fun replaceState(game: Game, current: (TaskState) -> Boolean, state: (TaskState) -> TaskState) {
        var applied: TaskState? = null
        _tasks.update { all ->
            val task = all[game.id]
            applied = null
            if (task != null && current(task.state)) {
                val next = state(task.state)
                applied = next
                all + (game.id to task.copy(state = next))
            } else {
                all
            }
        }
        applied?.let { onStateChange(game.id, it) }
    }

    // ---- the download folder belongs to one exact catalog entry ----

    @Throws(IOException::class)
    private fun readFolderRecord(dir: File): FolderRecord? {
        val file = SafePaths.childOf(dir, DownloadFolderRecord.FILE_NAME)
        if (!file.isFile) return null
        return DownloadFolderRecord.decode(file.readText())
    }

    @Throws(IOException::class)
    private fun writeFolderRecord(dir: File, record: FolderRecord) {
        val temp = SafePaths.childOf(dir, DownloadFolderRecord.TEMP_NAME)
        temp.writeText(DownloadFolderRecord.encode(record))
        Files.move(
            temp.toPath(),
            SafePaths.childOf(dir, DownloadFolderRecord.FILE_NAME).toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }

    /**
     * True if [game]'s folder held files for another entry and was deleted ([onDiscard] runs just
     * before it is). Call with [folderLock] held, on IO.
     */
    @Throws(IOException::class)
    private fun discardIfStale(game: Game, onDiscard: () -> Unit = {}): Boolean {
        val dir = dirFor(game)
        val entries = dir.list()?.toList().orEmpty()
        if (!DownloadFolderRecord.isStale(readFolderRecord(dir), game, entries)) return false
        onDiscard()
        if (!deleteTree(dir)) {
            throw IOException(
                "The earlier download of ${game.title} was for a different version and could not be deleted. " +
                    "Delete it on the Storage page, then try again.",
            )
        }
        return true
    }

    /** Makes [game]'s folder hold only files of this exact entry, and records which entry that is. */
    private suspend fun prepareFolder(game: Game, dir: File) = folderLock.withLock {
        withContext(Dispatchers.IO) {
            discardIfStale(game) { setState(game, TaskState.Preparing(PrepStep.ClearingOldDownload)) }
            dir.mkdirs()
            if (!DownloadFolderRecord.matches(readFolderRecord(dir), game)) {
                writeFolderRecord(dir, DownloadFolderRecord.recordFor(game))
            }
        }
    }

    // ---- what is needed ----

    /** What is known about a package's installed version: [now], and whether it comes from a scan of this run ([fresh]). */
    private data class InstalledKnowledge(val now: InstalledNow, val fresh: Boolean) {
        val version: Long? get() = now.versionCode
    }

    /**
     * Whether [packageName] is installed, and at which version. From the latest scan when it
     * worked ([InstalledVersions.versions] is not empty); otherwise Android is asked about this
     * one package directly ([PackageFacts]), and that answer is marked as not from a scan, so
     * nothing is deleted on it. Unknown only if that fails too.
     */
    private suspend fun installedKnowledge(packageName: String): InstalledKnowledge {
        val versions = installedApps.versions.value
        if (versions.isNotEmpty()) {
            return InstalledKnowledge(versions[packageName]?.let { InstalledNow.Version(it) } ?: InstalledNow.NotInstalled, true)
        }
        val now = withContext(Dispatchers.IO) {
            try {
                packageFacts.installed(packageName)?.let { InstalledNow.Version(it.versionCode) }
                    ?: when (packageFacts.isInstalled(packageName)) {
                        false -> InstalledNow.NotInstalled
                        // Installed but unreadable, or no answer at all.
                        else -> InstalledNow.Unknown
                    }
            } catch (e: RuntimeException) {
                // The package manager failed: the "unknown" behaviour, as with no answer.
                InstalledNow.Unknown
            }
        }
        return InstalledKnowledge(now, fresh = false)
    }

    /**
     * A plan and what it was made from: the installed version, whether the job installs the APK
     * ([installsApk]), QuestShelf's record of the package, whether Android names another installer,
     * and when Android says it last installed the package ([updatedAt]).
     */
    private class Planned(
        val plan: UpdatePlan,
        val installed: InstalledKnowledge,
        val installsApk: Boolean,
        val record: InstallRecord?,
        val otherInstaller: Boolean,
        val updatedAt: Long?,
    ) {
        /**
         * Why this job may not put its game data on the headset ([gameDataRefusal]: it installs no
         * APK, and QuestShelf has no record that it installed the game on the headset); null if it may.
         */
        val refusal: String?
            get() = gameDataRefusal(plan.game, installed.version, installsApk, record, otherInstaller, updatedAt)
    }

    /**
     * The plan for [game] as things are on disk now, for a job that hands the APK to Android if
     * [installsApk] (null: if [needsApkStep] says so for what is installed now, for a job that has
     * not decided yet). [extra] are hashes just computed, used even if they could not be saved.
     */
    private suspend fun planNow(game: Game, extra: List<RecordedFile> = emptyList(), installsApk: Boolean? = null): Planned {
        val installed = installedKnowledge(game.packageName)
        val apkStep = installsApk ?: needsApkStep(game, installed.version)
        val updatedAt = installedUpdatedAt(game.packageName, installed.now)
        return withContext(Dispatchers.IO) {
            val saved = installRecords.find(game.packageName)
            val record = saved ?: InstallRecord(game.packageName)
            val otherInstaller = installedByAnother(installerOf(game.packageName), context.packageName)
            val plan = planUpdate(
                game = game,
                installedVersion = installed.version,
                record = record.copy(checked = record.checked + extra),
                obbFolder = obbInstaller.listFiles(game.packageName),
                installedVersionConfirmed = installed.fresh,
                installsApk = apkStep,
                otherInstaller = otherInstaller,
                installedUpdatedAt = updatedAt,
            )
            Planned(plan, installed, apkStep, saved, otherInstaller, updatedAt)
        }
    }

    /** The installer Android names for [packageName]; null if none, or it could not be read. Call on IO. */
    private fun installerOf(packageName: String): String? = try {
        packageFacts.installerOf(packageName)
    } catch (e: RuntimeException) {
        // The package manager failed: no installer named, so the record alone decides (installedByAnother).
        null
    }

    private suspend fun currentPlan(game: Game, extra: List<RecordedFile> = emptyList()): UpdatePlan = planNow(game, extra).plan

    /**
     * Bytes of [file] already at [dest], finished or partial, but never more than its catalog size:
     * a part file an older build wrote past it is thrown away by the next attempt, so it must not
     * make a bar pass 100% or count as more of the download than there is.
     */
    private fun onDiskAtMostSize(dest: File, file: RemoteFile): Long {
        val bytes = FileDownloader.bytesOnDisk(dest)
        return if (file.size > 0) bytes.coerceAtMost(file.size) else bytes
    }

    /** True if [file] is downloaded completely into [dir] (the downloader would not fetch anything). */
    private fun isComplete(dir: File, file: RemoteFile): Boolean {
        val dest = fileIn(dir, file)
        return dest.isFile && (file.size <= 0 || dest.length() == file.size)
    }

    /**
     * What the files on disk say about [game]'s job. A folder that does not belong to [game]'s
     * entry counts as empty, so it is never ready. Everything that still has to be downloaded is
     * complete (or nothing is left to download, for example a data-only entry whose files are
     * already in Android/obb): [TaskState.ReadyToInstall], since Install finishes the job without
     * downloading anything. Game data still to be checked counts as not downloaded. An entry
     * without any files cannot be finished at all.
     */
    @Throws(IOException::class)
    private suspend fun stateFromDisk(game: Game): TaskState {
        if (game.apks.isEmpty() && game.obbs.isEmpty()) return TaskState.Failed(NO_FILES)
        val dir = dirFor(game)
        val plan = currentPlan(game)
        val files = plan.download + plan.toCheck
        // Game data on the headset still to be checked is counted apart: it is downloaded only if
        // it changed, so counting it as "left to download" would make the total shrink on resume.
        // A packed release's other parts are only known by asking the mirror, which a look at the disk
        // does not do; saying "of 4 GB" from the one file the entry lists would be part of the truth.
        val sizesKnown = plan.download.all { it.size > 0 } && releasePassword(game) == null
        val total = if (sizesKnown) plan.download.sumOf { it.size } else -1L
        val toCheck = plan.toCheck.sumOf { it.size.coerceAtLeast(0) }
        val entries = dir.list()?.toList().orEmpty()
        if (DownloadFolderRecord.isStale(readFolderRecord(dir), game, entries)) return TaskState.Paused(0, total, toCheck)
        if (files.all { fileIn(dir, it).isFile }) return TaskState.ReadyToInstall()
        val done = files.sumOf { onDiskAtMostSize(fileIn(dir, it), it) }
        return TaskState.Paused(if (total > 0) done.coerceAtMost(total) else done, total, toCheck)
    }

    // ---- the job ----

    /**
     * The parts beyond the first, of an entry whose file is a split archive.
     *
     * A mirror release is one 7z archive in pieces, and its list names only the archive, so the other
     * pieces have to be asked for. Asked here, once per job, where the list of files to download is
     * made: the total, the room check and the download then all count the same bytes.
     *
     * A planned file is replaced by its parts **including the first one**, because the sizes have to
     * come from the same answer: the list states a release in whole megabytes for the whole archive,
     * which is not a promise about one volume [measured on the live mirror: a row of 107 MB whose
     * `.001` is 95,783,841 bytes]. Held to that figure, every split release would fail as "does not
     * match the catalog" and a finished part could never be recognised as finished.
     *
     * These are deliberately not merged into [Game.apks]: that list means "the APK set to hand to
     * Android", which is a different thing from "the files to fetch" — a split APK is installed as
     * several files, a split archive is unpacked into one. A source that stores one file answers with
     * that file, so nothing changes for it.
     *
     * A mirror that will not answer is not guessed at: the failure travels up as it is, and the task
     * says what the mirror said.
     */
    private suspend fun partsOf(game: Game, planned: List<RemoteFile>): List<RemoteFile> {
        val archive = game.apks.firstOrNull()?.url ?: return planned
        var asked: List<RemoteFile>? = null // One answer per job: the mirror is paced, and probing twice is two visits.
        return planned.flatMap { file ->
            if (file.url != archive) return@flatMap listOf(file)
            val parts = asked ?: volumesOf(file).also { asked = it }
            parts.ifEmpty { listOf(file) }
        }
    }

    /**
     * The files the rest of the job works with: [game] as it is, or — for a release that arrives as one
     * archive ([releasePassword] answers for it) — the same entry with the file lists it really has,
     * once its app and game data are written out into the same download folder.
     *
     * The download folder, and not `Android/obb` or a folder of QuestShelf's own, because everything
     * already decided about that folder then holds: it belongs to this exact catalog entry (rule 16, so
     * unpacked files go stale with it), what reaches `Android/obb` still goes through
     * `install/ObbInstaller.kt` and is recorded like any other placed file (rule 15), and the job's
     * last step already deletes it, so no new delete rule is needed for the archive. Only [game] is
     * ever handed to `DownloadFolderRecord.recordFor`: a folder is claimed for the catalog entry, not
     * for the files that came out of it.
     *
     * Two answers end the job before a byte is written, both `blocked` or of a kind the screen can
     * answer: a release whose shape QuestShelf does not handle (the same release meets the same answer
     * again, and the message says nothing was changed), and not enough room for what it would write
     * (the archive it already downloaded stays, so freeing space does not mean fetching the game again).
     *
     * Throws [ReleaseFormatException] for an archive that will not open or is damaged: that is a failure
     * to read, not a release that is refused, and pressing Try again is a sensible answer to it.
     */
    private suspend fun unpackRelease(game: Game, dir: File, parts: List<RemoteFile>): Game {
        val password = releasePassword(game) ?: return game
        val archive = game.apks.firstOrNull()
            ?: throw JobFailedException(
                TaskState.Failed(
                    "The catalog entry for ${game.title} names no archive to unpack, so nothing was installed. " +
                        "Check the entry, then press Try again.",
                    blocked = true,
                ),
            )
        val volumes = parts.map { fileIn(dir, it) }
        setState(game, TaskState.Unpacking(0, -1))
        val contents = when (val read = withContext(Dispatchers.IO) { readContents(password, volumes, game.packageName) }) {
            is ReleaseContents.Refused -> throw JobFailedException(TaskState.Failed(read.reason, blocked = true))
            is ReleaseContents.Planned -> read
        }
        val layout = contents.layout
        val apkName = layout.apk?.substringAfterLast('/')
        if (layout.apk != null && apkName.isNullOrBlank()) {
            throw JobFailedException(refusal("${game.title}'s release names its app in a way QuestShelf cannot write. Nothing was changed."))
        }
        val targets = LinkedHashMap<String, File>()
        val names = mutableSetOf<String>()
        val partNames = parts.mapTo(mutableSetOf()) { it.fileName.lowercase() }
        // The archive's own entry name to the place it is written: the catalog's rules for a file name
        // are the job's rules here, because these names come out of a file nobody checked before now.
        // [exact] is true for game data: a game looks its own data up by name, so a name QuestShelf
        // would have to clean up is a release it must not install rather than one it installs with a
        // file renamed. An APK's own name is not read by anything after the install, so it may be cleaned.
        fun claim(entryName: String, name: String, exact: Boolean) {
            val size = contents.sizes[entryName]?.coerceAtLeast(0L) ?: 0L
            val file = RemoteFile(url = archive.url, name = name, size = size)
            val problem = when {
                !SafePaths.isSingleSegment(name) -> "it keeps a file in a place QuestShelf cannot write ($name)"
                exact && file.fileName != name -> "it keeps its game data under a name QuestShelf cannot use ($name)"
                file.fileName.lowercase() in partNames -> "it holds a file with the same name as one of its own archive parts ($name)"
                !names.add(file.fileName.lowercase()) -> "it has two files with the same name ($name)"
                else -> null
            }
            if (problem != null) throw JobFailedException(refusal("${game.title}'s release cannot be unpacked because $problem. Nothing was changed."))
            targets[entryName] = fileIn(dir, file)
        }
        apkName?.let { claim(layout.apk!!, it, exact = false) }
        layout.obb.forEach { (entryName, name) -> claim(entryName, name, exact = true) }

        val free = withContext(Dispatchers.IO) { dir.usableSpace }
        if (contents.outputBytes > 0 && free < contents.outputBytes) {
            throw JobFailedException(
                TaskState.Failed(notEnoughSpaceToUnpackText(game.title, contents.outputBytes, free), kind = FailureKind.NotEnoughSpace),
            )
        }

        // What an earlier run of this job already wrote whole is left alone: the folder holds this
        // exact entry's archive, so the same archive gives the same file. Its bytes count towards the
        // bar from the moment the archive is read past them, which is why the bar can step rather
        // than climb.
        val throttle = Throttle()
        // The job, not a scope: a progress report is the one place this read can notice a stop, and the
        // read itself is a blocking loop that a cancelled scope does not interrupt on its own.
        val job = currentCoroutineContext().job
        var already = 0L
        withContext(Dispatchers.IO) {
            writeRelease(password, volumes, { name ->
                val target = targets[name] ?: return@writeRelease null
                val size = contents.sizes[name] ?: -1L
                if (target.isFile && size >= 0 && target.length() == size) {
                    already += size
                    return@writeRelease null
                }
                target
            }) { done, total ->
                // A stop takes effect between files, never in the middle of one: what is written is
                // whole, and the archive's temporary file is removed on the way out.
                job.ensureActive()
                if (throttle.ready(force = false)) setState(game, TaskState.Unpacking(already + done, total))
            }
        }

        val apk = apkName?.let { name -> RemoteFile(url = archive.url, name = name, size = contents.sizes[layout.apk] ?: 0L) }
        val data = layout.obb.map { (entryName, name) -> RemoteFile(url = archive.url, name = name, size = contents.sizes[entryName] ?: 0L) }
        return game.copy(apks = listOfNotNull(apk), obbs = data)
    }

    /** A release QuestShelf will not unpack: the same entry meets the same answer again. */
    private fun refusal(reason: String) = TaskState.Failed(reason, blocked = true)

    private suspend fun runPipeline(game: Game, gate: JobGate) {
        if (game.apks.isEmpty() && game.obbs.isEmpty()) throw IOException(NO_FILES)
        val dir = dirFor(game)
        // What is installed decides the plan: rest it on a scan made now, never on a saved list.
        // If the scan fails, Android is asked about this one package (installedKnowledge); nothing is
        // removed on that answer. If that fails too, the game is treated as not installed.
        installedApps.refreshNow()
        val installedAtStart = installedKnowledge(game.packageName).version
        kindOf[game.id] = when {
            installedAtStart == null && archivedVersion(game.packageName) != null -> JobKind.Restore
            installedAtStart != null && game.versionCode > installedAtStart -> JobKind.Update
            else -> JobKind.Install
        }
        // Game data placed for another entry of this game whose update was abandoned.
        cleanUpPending(game.packageName, exceptTask = game.id, scan = false, title = null) { item ->
            item.entry == DownloadFolderRecord.recordFor(game)
        }
        val prepared = prepareDownload(game, dir, installedAtStart) ?: return
        // Only a job that has something to fetch waits for the download slot: a downloaded game
        // goes on to its install while another game downloads.
        if (prepared.toFetch.isNotEmpty()) withDownloadSlot(game) { downloadAll(game, dir, prepared) }

        // A release that arrives as one archive: its app and its game data are written out of it now,
        // and the rest of the job works with those files. For every other entry this is [game] as it is.
        val contents = unpackRelease(game, dir, prepared.files)

        // Skip the APK step if this exact version is already installed (a retry after the
        // data copy failed, for example). What is installed now is what the rest of the job rests
        // on: if it changes before the install, the job stops (installAll).
        val decidedOn = installedKnowledge(game.packageName).now
        // A release whose install list installs game data only has no app to hand to Android.
        val needsApk = contents.apks.isNotEmpty() && needsApkStep(contents, decidedOn.versionCode)
        stepsOf[game.id]?.let { steps ->
            if ((JobStep.CheckApp in steps) != needsApk) {
                stepsOf[game.id] = jobSteps(JobStep.CheckData in steps, JobStep.Download in steps, needsApk, JobStep.Unpack in steps)
            }
        }

        var apkVersion: Long? = null
        if (needsApk) {
            // Before anything reaches the system: is this the right app, and can it go over the installed one?
            setState(game, TaskState.Checking(0, -1, CheckKind.App))
            val verdict = runInterruptible(Dispatchers.IO) {
                checkDownloadedApk(
                    contents,
                    packageFacts.readApk(fileIn(dir, contents.apks.first())),
                    packageFacts.installed(game.packageName),
                )
            }
            when (verdict) {
                is ApkVerdict.Blocked -> {
                    setState(game, TaskState.Failed(verdict.message, blocked = true))
                    return
                }
                is ApkVerdict.Proceed -> apkVersion = verdict.apkVersion
            }
        }

        if (needsApk) awaitInstallAllowed(game)
        withInstallLock(game) {
            // Waiting for another game's install may have taken long: check again before handing over.
            if (needsApk) awaitInstallAllowed(game)
            installAll(game, contents, dir, decidedOn, needsApk, apkVersion, prepared.checked, gate)
        }
    }

    /**
     * Waits, and says why while it waits, until the system prompt could be shown: QuestShelf on screen
     * and allowed to install apps.
     *
     * A download that finished behind the panel — or before that permission was ever granted — is not
     * something the user has to notice and then act on: the job stays alive and hands the app over by
     * itself the moment it can, so the Install button is a way to get there sooner, not a step that is
     * required. What the job does not do is offer a prompt again on its own after the user closed it or
     * stopped it ([ReadyWhy.PromptClosed], [ReadyWhy.Stopped]): that job has ended, on purpose.
     */
    private suspend fun awaitInstallAllowed(game: Game) {
        while (true) {
            val onScreen = isAppInForeground()
            if (onScreen) {
                if (withContext(Dispatchers.IO) { apkInstaller.canInstall() }) return
                setState(game, TaskState.ReadyToInstall(ReadyWhy.NoPermission))
            } else {
                setState(game, TaskState.ReadyToInstall(ReadyWhy.NotOnScreen))
            }
            delay(installWaitPollMs)
        }
    }

    /**
     * Runs [block] holding the one download slot. While another game holds it, the task says which
     * one and where it is in line.
     */
    private suspend fun <T> withDownloadSlot(game: Game, block: suspend () -> T): T {
        if (!downloadSlot.tryAcquire()) {
            synchronized(slotLine) { slotLine += game.id }
            showLine()
            try {
                downloadSlot.acquire()
            } finally {
                synchronized(slotLine) { slotLine -= game.id }
                // Those behind move up (also when this one was stopped while waiting).
                showLine()
            }
        }
        try {
            slotHolder = game.title
            showLine()
            return block()
        } finally {
            slotHolder = null
            downloadSlot.release()
        }
    }

    /** Tells every task waiting for the download slot who holds it and where it is in line. */
    private fun showLine() {
        val line = synchronized(slotLine) { slotLine.toList() }
        val holder = slotHolder
        line.forEachIndexed { index, id ->
            val game = _tasks.value[id]?.game ?: return@forEachIndexed
            replaceState(game, { it.isBusy && it !is TaskState.Downloading }) { TaskState.WaitingForDownload(holder, index + 1) }
        }
    }

    /** Runs [block] holding the install lock. While another game installs, the task says so. */
    private suspend fun <T> withInstallLock(game: Game, block: suspend () -> T): T {
        if (!installLock.tryLock()) {
            setState(game, TaskState.WaitingForInstall(installHolder))
            installLock.lock()
        }
        try {
            installHolder = game.title
            return block()
        } finally {
            installHolder = null
            installLock.unlock()
        }
    }

    /**
     * What [prepareDownload] worked out: the [files] of the plan (in download order), the [total]
     * bytes of them (-1 if a size is unknown), those not complete in the folder yet ([toFetch]),
     * the [plan] itself and the hashes [checked] on the way.
     */
    private class Prepared(
        val plan: UpdatePlan,
        val files: List<RemoteFile>,
        val toFetch: List<RemoteFile>,
        val total: Long,
        val checked: List<RecordedFile>,
    )

    /**
     * Makes the folder belong to [game]'s entry, works out what to download, checks game data
     * already in place, and checks there is room. Returns null if the job ends here (an entry
     * whose game data may not go on the headset: the task says why). [installed] is the version
     * installed when the job started, for the job's steps.
     */
    private suspend fun prepareDownload(game: Game, dir: File, installed: Long?): Prepared? {
        setState(game, TaskState.Preparing(PrepStep.Planning))
        prepareFolder(game, dir)

        var planned = planNow(game)
        planned.refusal?.let {
            setState(game, TaskState.Failed(it, blocked = true))
            return null
        }
        var plan = planned.plan
        val needsApk = needsApkStep(game, installed)
        // A packed release runs the unpack step whatever else it does; nothing else claims it.
        val unpacks = releasePassword(game) != null
        stepsOf[game.id] = jobSteps(
            checksData = plan.toCheck.isNotEmpty(),
            downloads = plan.download.any { !isComplete(dir, it) },
            checksApp = needsApk,
            unpacks = unpacks,
        )
        var checked = emptyList<RecordedFile>()
        if (plan.toCheck.isNotEmpty()) {
            checked = checkInPlace(game, plan.toCheck)
            planned = planNow(game, checked)
            plan = planned.plan
        }
        // Anything that changed while it was being checked is downloaded again.
        // Parts of a split archive follow the file they belong to, so they are fetched in order.
        val files = partsOf(game, plan.download + plan.toCheck)
        val toFetch = files.filterNot { isComplete(dir, it) }
        if (toFetch.isNotEmpty() && stepsOf[game.id]?.contains(JobStep.Download) == false) {
            stepsOf[game.id] = jobSteps(
                checksData = JobStep.CheckData in stepsOf[game.id].orEmpty(),
                downloads = true,
                checksApp = needsApk,
                unpacks = unpacks,
            )
        }
        val sizesKnown = files.all { it.size > 0 }
        val prepared = Prepared(plan, files, toFetch, if (sizesKnown) files.sumOf { it.size } else -1L, checked)
        checkSpace(game, dir, prepared)
        return prepared
    }

    /** Throws a [TaskState.Failed] of kind [FailureKind.NotEnoughSpace] if the job does not fit in the free space. */
    private suspend fun checkSpace(game: Game, dir: File, prepared: Prepared) = withContext(Dispatchers.IO) {
        val onDisk = prepared.files.sumOf { onDiskAtMostSize(fileIn(dir, it), it) }
        val needed = prepared.plan.freeSpaceNeeded(onDisk) ?: return@withContext
        val free = dir.usableSpace
        if (free < needed) {
            throw JobFailedException(TaskState.Failed(notEnoughSpaceText(game.title, needed, free), kind = FailureKind.NotEnoughSpace))
        }
    }

    /**
     * Downloads what [prepared] lists, one file at a time, with retries; complete files are only
     * counted. Room is checked again first: another download may have used it meanwhile.
     */
    private suspend fun downloadAll(game: Game, dir: File, prepared: Prepared) {
        checkSpace(game, dir, prepared)
        val files = prepared.files
        val total = prepared.total
        var finishedBytes = 0L
        // The last amount shown, so a failed attempt does not make the bar jump back.
        var shown = 0L
        val meter = SpeedMeter()
        for ((index, file) in files.withIndex()) {
            val dest = fileIn(dir, file)
            var failures = 0
            // The furthest any attempt got into the content being downloaded now. Only getting
            // further than that counts as progress, so a server that always breaks off at the same
            // point runs out of retries instead of looping forever.
            var furthest = withContext(Dispatchers.IO) { onDiskAtMostSize(dest, file) }
            // An attempt that started the file over (the server's file changed, or it ignored the
            // resume, like a plain home PC server) counts with how far it got since then: further
            // than every attempt before is progress. One that did not get further counts as a failure,
            // and from then on the bytes before are gone, so the furthest point is where the new
            // content got to. Such start-overs are limited on their own, so a server that starts over
            // now and then (letting the next attempt look like progress) cannot loop forever.
            var startOvers = 0
            // Some attempt started the file over: the server does not continue where it stopped.
            var sawStartOver = false
            while (true) {
                var latest = -1L
                var reached = -1L
                // Where this attempt started on disk; a report below it means the file started over.
                val onDiskBefore = withContext(Dispatchers.IO) { onDiskAtMostSize(dest, file) }
                var startedOver = false
                // The furthest this attempt got since it last started the file over.
                var sinceStart = -1L
                try {
                    coroutineScope {
                        val lastByteAt = AtomicLong(System.nanoTime())
                        // With no byte for a while, say so instead of showing an old speed.
                        val watcher = launch {
                            while (true) {
                                delay(STALL_POLL_MS.coerceAtMost(stallAfterMs))
                                if (System.nanoTime() - lastByteAt.get() >= stallAfterMs * 1_000_000) markStalled(game)
                            }
                        }
                        try {
                            fetch(
                                file,
                                dest,
                                headersFor(file.url),
                                { done, size ->
                                    lastByteAt.set(System.nanoTime())
                                    setState(
                                        game,
                                        TaskState.Verifying(
                                            doneBytes = done,
                                            totalBytes = size,
                                            fileName = file.fileName,
                                            file = index + 1,
                                            files = files.size,
                                            // The whole download stays where it is while this file is read.
                                            jobDoneBytes = finishedBytes + size,
                                            jobTotalBytes = total,
                                        ),
                                    )
                                },
                            ) { done, _ ->
                                if (done > latest) lastByteAt.set(System.nanoTime())
                                if (done < (if (latest < 0) onDiskBefore else latest)) {
                                    startedOver = true
                                    sinceStart = done
                                } else {
                                    sinceStart = maxOf(sinceStart, done)
                                }
                                latest = done
                                reached = maxOf(reached, done)
                                shown = finishedBytes + done
                                meter.sample(finishedBytes + done)?.let { speed ->
                                    setState(game, TaskState.Downloading(finishedBytes + done, total, speed))
                                }
                            }
                        } finally {
                            watcher.cancel()
                        }
                    }
                    break
                } catch (e: FatalDownloadException) {
                    val failure = downloadFailure(game.title, file.fileName, e)
                    // The server's file is not the size this catalog entry gives: trying the same entry
                    // again downloads the same wrong file, so it is refused for this entry, like a
                    // refused update ("Update all" leaves it out; a new catalog entry starts afresh).
                    throw JobFailedException(if (e is FileSizeMismatchException) failure.copy(blocked = true) else failure)
                } catch (e: IOException) {
                    // A dropped connection: wait a little and continue from where it stopped. Only an
                    // attempt that got further than any before into the content now being downloaded
                    // (whether or not it started the file over) starts the count again; one that failed
                    // before its first byte (server off, refused, answering 5xx) or did not get past the
                    // furthest point counts towards giving up.
                    val point = if (startedOver) sinceStart else reached
                    if (startedOver) sawStartOver = true
                    if (point > furthest) {
                        furthest = point
                        failures = 0
                    } else if (startedOver) {
                        startOvers++
                        furthest = point
                    }
                    failures++
                    if (failures > MAX_RETRIES || startOvers > MAX_RETRIES) {
                        throw JobFailedException(
                            // The last try broke off part way (not a refusal before any byte), and tries
                            // were started from the beginning again: say so.
                            if (sawStartOver && reached >= 0) {
                                startedOverFailure(game.title, file.fileName)
                            } else {
                                downloadFailure(game.title, file.fileName, e)
                            }
                        )
                    }
                    val wait = retryDelayMs * failures
                    setState(game, TaskState.Downloading(shown, total, 0, retry = Retry(failures, MAX_RETRIES, clock() + wait)))
                    delay(wait)
                }
            }
            finishedBytes += dest.length()
            shown = finishedBytes
            setState(game, TaskState.Downloading(finishedBytes, total, 0))
        }
    }

    /** No byte arrived for a while: the download is shown as waiting for the server, without an old speed. */
    private fun markStalled(game: Game) {
        replaceState(game, { it is TaskState.Downloading && it.retry == null && !it.stalled }) {
            (it as TaskState.Downloading).copy(bytesPerSecond = 0, stalled = true)
        }
    }

    /**
     * Hashes game data that is already in place but whose checksum is not known yet, once, and
     * records each result as soon as it is known, so a pause (or QuestShelf closing) keeps what was
     * already hashed. Returns what was found.
     */
    private suspend fun checkInPlace(game: Game, files: List<RemoteFile>): List<RecordedFile> {
        val total = files.sumOf { it.size.coerceAtLeast(0) }
        var before = 0L
        val meter = SpeedMeter()
        val results = mutableListOf<RecordedFile>()
        setState(game, TaskState.Checking(0, total, CheckKind.GameData, file = 1, files = files.size))
        for ((index, file) in files.withIndex()) {
            val found = withContext(Dispatchers.IO) {
                val target = obbInstaller.fileFor(game.packageName, file.fileName)
                val size = target.length()
                val modifiedAt = target.lastModified()
                val sha = hash(target) { done ->
                    ensureActive()
                    meter.sample(before + done)?.let {
                        setState(game, TaskState.Checking(before + done, total, CheckKind.GameData, file = index + 1, files = files.size))
                    }
                }
                RecordedFile(file.fileName, size, sha, modifiedAt)
            }
            results += found
            before += found.size
            // Saved even if the job is stopped right now: the hash is right whatever happens next.
            withContext(NonCancellable) {
                saveRecord(game) { record ->
                    record.copy(checked = record.checked.filterNot { it.name.equals(found.name, ignoreCase = true) } + found)
                }
            }
        }
        return results
    }

    /**
     * Installs what was downloaded. The order keeps a working game at every step:
     * 1. game-data files with names the installed version does not have are placed (update only;
     *    the old files stay, so a cancelled update leaves the game as it was);
     * 2. the APK is handed to the system;
     * 3. game-data files replacing one of the same name are swapped in (for a first install, all of them);
     * 4. the install record is saved (before anything else, so it survives QuestShelf being closed);
     * 5. game data the new version no longer uses is removed (a failure is a notice, not a failed update);
     * 6. the download folder is deleted, and the task is Done once Android's list of installed apps
     *    shows the new version.
     * From the moment Android has installed the app (or, with no APK to install, from the first file
     * placed after it), the job is past its point of no return ([gate]): nothing cuts steps 3 to 6 short.
     *
     * [decidedOn] is what was installed when the job decided whether to install the APK ([needsApk]).
     * If a scan made now shows something else (another app installed or updated the game while this
     * job waited), the job stops before anything is placed, installed or removed, and says why:
     * its decisions no longer fit the game on the headset. The plan is made for what the job really
     * does ([needsApk]), never worked out again from what is installed now.
     */
    private suspend fun installAll(
        game: Game,
        contents: Game,
        dir: File,
        decidedOn: InstalledNow,
        needsApk: Boolean,
        apkVersion: Long?,
        checked: List<RecordedFile>,
        gate: JobGate,
    ) {
        // The download may have taken long; decide the order and the clean-up on a scan made now.
        installedApps.refreshNow()
        val installedNow = installedKnowledge(game.packageName).now
        if (installedNow != decidedOn) {
            setState(game, TaskState.Failed(installedNotAsDecidedText(game.title, decidedOn, installedNow)))
            return
        }
        cleanUpPending(game.packageName, exceptTask = game.id, scan = false, title = null) { item ->
            item.entry == DownloadFolderRecord.recordFor(game)
        }
        val planned = planNow(contents, checked, installsApk = needsApk)
        if (planned.installed.now != decidedOn) {
            setState(game, TaskState.Failed(installedNotAsDecidedText(game.title, decidedOn, planned.installed.now)))
            return
        }
        val plan = planned.plan
        if (plan.toCheck.isNotEmpty()) {
            throw IOException("The game data of ${game.title} on the headset changed while it downloaded. Try again.")
        }
        planned.refusal?.let {
            setState(game, TaskState.Failed(it, blocked = true))
            return
        }
        val installedBefore = planned.installed.version
        val newVersion = apkVersion ?: game.versionCode.takeIf { it > 0 }
        val placed = mutableListOf<RemoteFile>()

        // New-named game data goes in before the app only when the version code can later tell
        // whether the update went in (PendingUpdate.installedVersion): the new version is known and
        // higher. Otherwise (an APK with the installed version code, or no version known) it is
        // placed after the app, as the installed app's, like a first install's.
        val newNamesFirst = needsApk && plan.isUpdate && installedBefore != null && newVersion != null && newVersion > installedBefore
        if (newNamesFirst && plan.placeBeforeApk.isNotEmpty()) {
            // Recorded as pending, not as the installed version's: until the update finishes they
            // are not used by what is installed, and they are removed if the update is abandoned.
            placeObbs(game, dir, plan.placeBeforeApk, placed, pendingSince = installedBefore)
        }
        if (needsApk) {
            val apks = contents.apks.map { fileIn(dir, it) }
            setState(game, TaskState.HandingOver(0, withContext(Dispatchers.IO) { apks.sumOf { it.length() } }))
            val throttle = Throttle()
            val progress = object : InstallProgress {
                override fun copied(doneBytes: Long, totalBytes: Long) {
                    if (throttle.ready(force = doneBytes >= totalBytes)) {
                        replaceState(game, { it is TaskState.HandingOver }) { TaskState.HandingOver(doneBytes, totalBytes) }
                    }
                }

                override fun promptShown() {
                    replaceState(game, { it is TaskState.HandingOver }) { TaskState.Installing }
                }

                override fun mayCommit(): Boolean = gate.commit()

                override fun committed(abandon: () -> Unit) = gate.onAbandon(abandon)
            }
            val result = apkInstaller.install(game.packageName, apks, progress)
            gate.answered()
            when (result) {
                InstallResult.Success -> gate.installed()
                InstallResult.Cancelled -> {
                    // A stop came first (before the commit, or Android dropped the session as asked):
                    // the stop says what the task is now. Otherwise the user closed the prompt.
                    if (gate.isStopRequested) throw CancellationException("The install was stopped")
                    setState(game, TaskState.ReadyToInstall(ReadyWhy.PromptClosed))
                    return
                }
                is InstallResult.Failure -> {
                    val facts = InstallFacts(
                        installedVersion = installedBefore,
                        newVersion = newVersion,
                        archivedVersion = archivedVersion(game.packageName),
                    )
                    setState(
                        game,
                        TaskState.Failed(installFailureMessage(result, game.title, facts), blocked = isRefusedForGood(result, facts)),
                    )
                    return
                }
            }
        } else if (!gate.commit()) {
            // Stopped before anything was put in place for the installed game.
            throw CancellationException("The install was stopped")
        }
        // From here the game is installed (or its data goes into the installed game): nothing may
        // cut this short before the record is saved and the task says Done. A Pause or Delete is
        // refused now, and a stop that raced it waits for this.
        withContext(NonCancellable) {
            // Data placed for this update is the installed app's now, whatever happens next (also
            // when the version code cannot tell, and if QuestShelf is closed before the end).
            if (needsApk) adoptPending(game, newVersion)
            val rest = if (newNamesFirst) plan.placeAfterApk else plan.placeBeforeApk + plan.placeAfterApk
            if (rest.isNotEmpty()) placeObbs(game, dir, rest, placed)
            finish(game, contents, dir, needsApk, newVersion, plan.superfluous, placed)
        }
    }

    /**
     * Android accepted [game]'s APK: the game data placed for this entry's update
     * ([InstallRecord.pending]) belongs to the installed app now and becomes [InstallRecord.placed],
     * and the record says QuestShelf installed [versionCode] (kept as it was when that is not known).
     */
    private suspend fun adoptPending(game: Game, versionCode: Long?) {
        val entry = DownloadFolderRecord.recordFor(game)
        // When Android says it installed it: a later time means it was installed again since (by
        // something else). Not known: 0, so only the other checks decide (installedByQuestShelf).
        val acceptedAt = installedUpdatedAt(game.packageName, versionCode?.let { InstalledNow.Version(it) } ?: InstalledNow.Unknown)
        saveRecord(game) { record ->
            val mine = record.pending.filter { it.entry == entry && it.folder == game.safeId }
            val files = mine.flatMap { it.files }
            val names = files.map { it.name.lowercase() }.toSet()
            record.copy(
                versionCode = versionCode ?: record.versionCode,
                installedAt = acceptedAt ?: 0,
                placed = record.placed.filterNot { it.name.lowercase() in names } + files,
                checked = record.checked.filterNot { it.name.lowercase() in names },
                pending = record.pending - mine.toSet(),
            )
        }
    }

    /**
     * Saves the install record, removes old game data, deletes the download, waits for Android's
     * list, then Done. [expected] is the version the APK installs (null if there was no APK step, or
     * it is not known). [contents] is the entry as the job works with it (see [unpackRelease]): its
     * game-data names are the ones now in place, while the record stays keyed to [game]'s entry.
     */
    private suspend fun finish(
        game: Game,
        contents: Game,
        dir: File,
        needsApk: Boolean,
        expected: Long?,
        superfluous: List<String>,
        placed: List<RemoteFile>,
    ) {
        setState(game, TaskState.Finishing(FinishStep.RemovingOldData))
        // The record first: if QuestShelf is closed from here on, the next update still knows what
        // was installed and placed. Without an APK step QuestShelf installed nothing now, so the
        // version it says it installed stays as it was.
        val versionNow = if (needsApk) expected ?: installedKnowledge(game.packageName).version else null
        saveInstallRecord(game, contents, placed, versionNow)
        val notRemoved = removeSuperfluous(game.packageName, superfluous)
        val removed = superfluous.filterNot { name -> notRemoved.any { it.equals(name, ignoreCase = true) } }
        if (removed.isNotEmpty()) {
            saveRecord(game) { record ->
                record.copy(placed = record.placed.filterNot { file -> removed.any { it.equals(file.name, ignoreCase = true) } })
            }
        }

        setState(game, TaskState.Finishing(FinishStep.CleaningUp))
        val cleanedUp = withContext(Dispatchers.IO) { deleteTree(dir) }
        setState(game, TaskState.Finishing(FinishStep.ConfirmingInstall))
        val listed = awaitInstalled(game.packageName, expected, waitForIt = needsApk)
        val listedVersion = installedApps.versions.value[game.packageName]
        if (needsApk && listed && listedVersion != null && listedVersion != versionNow) {
            // The list knows better than the catalog or an unreadable APK.
            saveRecord(game) { it.copy(versionCode = listedVersion) }
        }
        if (needsApk && listed && listedVersion != null) {
            // Android's time for the version it lists now (the APK's own may not have been known above).
            installedUpdatedAt(game.packageName, InstalledNow.Version(listedVersion))?.let { at ->
                saveRecord(game) { it.copy(installedAt = at) }
            }
        }
        (listedVersion ?: versionNow)?.let { doneVersions[game.id] = it }

        // Told before Done is shown, so the message is there when the user looks.
        if (notRemoved.isNotEmpty()) {
            notices.show(
                "${game.title} is installed, but old game data it no longer uses could not be removed from " +
                    "Android/obb/${game.packageName}: ${notRemoved.joinToString(", ")}.",
            )
        }
        if (!cleanedUp) {
            // The game itself is installed; only the leftover download is in the way.
            notices.show(
                "${game.title} is installed, but some of its downloaded files could not be deleted. " +
                    "You can delete them on the Storage page.",
            )
        }
        if (!listed) {
            notices.show(
                "${game.title} was installed, but Android's list of installed apps does not show the new version " +
                    "yet. If it still offers an update, close and reopen QuestShelf.",
            )
        }
        setState(game, TaskState.Done)
    }

    /**
     * Moves each of [files] into Android/obb and records it, one at a time: as placed by QuestShelf,
     * or, with [pendingSince] (the version installed now), as pending for [game]'s entry: placed for
     * an update that has not finished (see [PendingUpdate]). A file and its record go together: a
     * stop takes effect between files, never between moving one and recording it.
     */
    private suspend fun placeObbs(
        game: Game,
        dir: File,
        files: List<RemoteFile>,
        placed: MutableList<RemoteFile>,
        pendingSince: Long? = null,
    ) {
        val entry = DownloadFolderRecord.recordFor(game)
        val total = files.sumOf { it.size.coerceAtLeast(0) }
        var before = 0L
        val throttle = Throttle()
        for ((index, file) in files.withIndex()) {
            currentCoroutineContext().ensureActive()
            setState(game, TaskState.PlacingData(index + 1, files.size, before, total))
            withContext(NonCancellable) { placeOne(game, dir, file, entry, pendingSince, index, files.size, before, total, throttle) }
            before += file.size.coerceAtLeast(0)
            placed += file
        }
    }

    /**
     * Moves [file] into Android/obb and records it (see [placeObbs]). Game data placed for an
     * unfinished update ([pendingSince]) is recorded as pending first, and placed only if that
     * record was saved: a file placed but not recorded could never be cleaned up if the update is
     * abandoned. (Recorded with no modified time until it is in place, which never authorises a
     * delete: `resolveAbandoned` deletes only files exactly as placed.)
     */
    private suspend fun placeOne(
        game: Game,
        dir: File,
        file: RemoteFile,
        entry: FolderRecord,
        pendingSince: Long?,
        index: Int,
        count: Int,
        before: Long,
        total: Long,
        throttle: Throttle,
    ) {
        if (pendingSince != null) {
            try {
                withContext(Dispatchers.IO) {
                    installRecords.update(game.packageName) { record ->
                        val item = record.pending.firstOrNull { it.entry == entry && it.folder == game.safeId }
                            ?: PendingUpdate(entry, game.safeId, pendingSince)
                        val planned = RecordedFile(file.fileName, file.size.coerceAtLeast(0), normalizeSha256(file.sha256), 0)
                        record.copy(
                            pending = record.pending.filterNot { it.entry == entry && it.folder == game.safeId } +
                                item.copy(files = item.files.filterNot { it.name.equals(file.fileName, ignoreCase = true) } + planned),
                        )
                    }
                }
            } catch (e: IOException) {
                throw JobFailedException(
                    TaskState.Failed(
                        "QuestShelf did not put the new game data of ${game.title} in place, because it could not save " +
                            "its list of installed game files. Without that list it could not remove the data again if " +
                            "the update does not finish. The installed game was not changed. Try again. The reason " +
                            "given: ${e.message ?: "unknown"}",
                    ),
                )
            }
        }
        withContext(Dispatchers.IO) {
            obbInstaller.install(game.packageName, listOf(file to fileIn(dir, file))) { _, done ->
                if (throttle.ready(force = false)) {
                    setState(game, TaskState.PlacingData(index + 1, count, (before + done).coerceAtMost(total), total))
                }
            }
        }
        val onDisk = withContext(Dispatchers.IO) {
            obbInstaller.listFiles(game.packageName).firstOrNull { it.name.equals(file.fileName, ignoreCase = true) }
        } ?: return
        saveRecord(game) { record ->
            val recorded = RecordedFile(onDisk.name, onDisk.size, normalizeSha256(file.sha256), onDisk.modifiedAt)
            fun List<RecordedFile>.without() = filterNot { it.name.equals(file.fileName, ignoreCase = true) }
            if (pendingSince == null) {
                record.copy(placed = record.placed.without() + recorded, checked = record.checked.without())
            } else {
                val item = record.pending.firstOrNull { it.entry == entry && it.folder == game.safeId }
                    ?: PendingUpdate(entry, game.safeId, pendingSince)
                record.copy(
                    checked = record.checked.without(),
                    pending = record.pending.filterNot { it.entry == entry && it.folder == game.safeId } +
                        item.copy(files = item.files.without() + recorded),
                )
            }
        }
    }

    /** Deletes each of [names] from Android/obb/[packageName] (one plain file each, through [SafePaths]). Returns those still there. */
    private suspend fun removeSuperfluous(packageName: String, names: List<String>): List<String> = withContext(Dispatchers.IO) {
        names.filterNot { name ->
            try {
                obbInstaller.deleteFile(packageName, name)
            } catch (e: IOException) {
                false
            }
        }
    }

    // ---- game data of updates that did not finish ----

    /** True if a task other than [exceptTask] is for exactly the catalog entry [item] was placed for (it may still finish). */
    private fun isLive(packageName: String, item: PendingUpdate, exceptTask: String?): Boolean =
        _tasks.value.values.any {
            it.game.id != exceptTask && it.game.packageName == packageName && DownloadFolderRecord.recordFor(it.game) == item.entry
        }

    /** True if [item]'s download folder is still there and still holds its entry: it can be resumed or installed. Call on IO. */
    private fun folderHolds(item: PendingUpdate): Boolean = try {
        readFolderRecord(SafePaths.childOf(downloadRoot, item.folder)) == item.entry
    } catch (e: IOException) {
        // Not a plain folder name, or unreadable: nothing there to resume.
        false
    }

    /**
     * Resolves the game data that unfinished updates of [packageName] placed ([InstallRecord.pending])
     * whose update was abandoned: every pending entry [keep] does not keep. What happens to it is
     * [resolveAbandoned]'s rule: deleted only when a scan of this run shows the update never went
     * in, and only the very files placed; the installed game's own data is never touched. Nothing
     * happens while another job of the package runs ([exceptTask] is the caller's own task). With
     * [scan] the installed apps are scanned first. Nothing happens either while Android still holds
     * an install of the package that QuestShelf handed over and never heard back about (QuestShelf
     * was closed while its prompt was open, or that cannot be told): it may still go in, and then
     * these files are its data. [title] names the game in a notice when the user asked for this
     * (null: quietly; a later attempt tries again). Never throws but for a cancellation.
     */
    private suspend fun cleanUpPending(
        packageName: String,
        exceptTask: String?,
        scan: Boolean,
        title: String?,
        keep: (PendingUpdate) -> Boolean,
    ) {
        if (_tasks.value.values.any { it.game.packageName == packageName && it.game.id != exceptTask && it.state.isBusy }) return
        val record = withContext(Dispatchers.IO) { installRecords.find(packageName) } ?: return
        if (record.pending.all { keep(it) || isLive(packageName, it, exceptTask) }) return
        val openInstall = withContext(Dispatchers.IO) { apkInstaller.hasOpenInstall(packageName) }
        if (openInstall != false) {
            if (title != null) {
                notices.show(
                    "Android may still be installing an update of $title that QuestShelf handed over earlier (its system " +
                        "prompt may still be open), so the game data placed for that update stays in Android/obb/$packageName " +
                        "for now. It is removed later, once that install has ended. The installed game was not touched.",
                )
            }
            return
        }
        if (scan) installedApps.refreshNow()
        val installed = installedKnowledge(packageName)
        val disk = try {
            withContext(Dispatchers.IO) { obbInstaller.listFiles(packageName) }
        } catch (e: IOException) {
            // Not a folder name QuestShelf can use: there is nothing it could delete there either.
            return
        }
        val outcome = resolveAbandoned(
            record = record,
            abandoned = { !keep(it) && !isLive(packageName, it, exceptTask) },
            installed = installed.now,
            freshScan = installed.fresh,
            disk = disk,
            installedUpdatedAt = installedUpdatedAt(packageName, installed.now),
        )
        if (outcome.isEmpty) return
        val notDeleted = removeSuperfluous(packageName, outcome.delete)
        val saved = try {
            withContext(Dispatchers.IO) { installRecords.update(packageName) { outcome.applyTo(it, notDeleted) } }
            true
        } catch (e: IOException) {
            false
        }
        if (title == null) return
        val where = "Android/obb/$packageName"
        when {
            notDeleted.isNotEmpty() -> notices.show(
                "Game data placed for the unfinished update of $title could not all be removed from $where: " +
                    "${notDeleted.joinToString(", ")}. QuestShelf tries again later.",
            )
            outcome.kept.isNotEmpty() -> notices.show(
                "QuestShelf could not check which version of $title is installed, so the game data placed for its " +
                    "unfinished update stays in $where for now. It is removed later, once that check works. The " +
                    "installed game was not touched.",
            )
            !saved -> notices.show(
                "QuestShelf could not save its list of installed game files after cleaning up the unfinished update " +
                    "of $title. Nothing of the installed game was touched.",
            )
        }
    }

    /**
     * When Android says it last installed or updated [packageName], if that is the version [now]
     * says is installed; null if it is not installed, did not say, or names another version (then
     * nothing is deleted on it: `resolveAbandoned` keeps the data).
     */
    private suspend fun installedUpdatedAt(packageName: String, now: InstalledNow): Long? {
        val version = now.versionCode ?: return null
        return withContext(Dispatchers.IO) {
            try {
                packageFacts.installed(packageName)?.takeIf { it.versionCode == version }?.updatedAt
            } catch (e: RuntimeException) {
                // The package manager failed: no time known, which keeps the data.
                null
            }
        }
    }

    /**
     * Pending game data of every package whose update nobody can finish any more: no task is for
     * its entry and its download folder is gone or holds another entry (deleted while the app was
     * closed, replaced by a newer catalog entry, or the game left the catalog). Call on IO.
     */
    private suspend fun sweepPending() {
        val packages = installRecords.all().values.filter { it.pending.isNotEmpty() }.map { it.packageName }
        for (packageName in packages) {
            cleanUpPending(packageName, exceptTask = null, scan = true, title = null) { item -> folderHolds(item) }
        }
    }

    /**
     * Records what QuestShelf installed: [versionCode] (null: QuestShelf installed no app now, so the
     * version it last installed stays as recorded) and the game-data files of the entry now in
     * place, split into those QuestShelf placed (now or earlier) and those it only checked. Files it
     * placed earlier that are still there although the entry no longer lists them (removal failed,
     * or the entry lists no game data) stay in the record, so a later update can still remove them.
     * Files placed for this entry while its update was unfinished ([PendingUpdate]) are now the
     * installed version's: they count as placed, and the pending entry is closed.
     */
    private suspend fun saveInstallRecord(game: Game, contents: Game, placedNow: List<RemoteFile>, versionCode: Long?) {
        val disk = withContext(Dispatchers.IO) { obbInstaller.listFiles(game.packageName) }.associateBy { it.name.lowercase() }
        val entry = DownloadFolderRecord.recordFor(game)
        saveRecord(game) { previous ->
            val finished = previous.pending.filter { it.entry == entry && it.folder == game.safeId }
            val placedNames = (placedNow.map { it.fileName } + previous.placed.map { it.name } + finished.flatMap { it.files }.map { it.name })
                .map { it.lowercase() }
                .toSet()
            val listed = contents.obbs.associateBy { it.fileName.lowercase() }
            val known = (previous.placed + previous.checked + finished.flatMap { it.files }).groupBy { it.name.lowercase() }
            fun knownSha(file: dev.questshelf.update.DiskFile): String? = known[file.name.lowercase()].orEmpty()
                .firstOrNull { it.sha256 != null && it.size == file.size && (it.modifiedAt == 0L || it.modifiedAt == file.modifiedAt) }
                ?.sha256

            val placed = listed.mapNotNull { (key, obb) ->
                val file = disk[key] ?: return@mapNotNull null
                if (key !in placedNames) return@mapNotNull null
                RecordedFile(file.name, file.size, normalizeSha256(obb.sha256) ?: knownSha(file), file.modifiedAt)
            } + previous.placed.filter { old ->
                // Placed earlier, no longer listed, still there (not removable, or kept because the entry lists no game data).
                val key = old.name.lowercase()
                key !in listed && key in disk
            }
            val checked = listed.mapNotNull { (key, _) ->
                val file = disk[key] ?: return@mapNotNull null
                if (key in placedNames) return@mapNotNull null
                previous.checked.firstOrNull {
                    it.name.lowercase() == key && it.size == file.size && (it.modifiedAt == 0L || it.modifiedAt == file.modifiedAt)
                }
            }
            InstallRecord(
                game.packageName,
                versionCode ?: previous.versionCode,
                placed,
                checked,
                pending = previous.pending - finished.toSet(),
                installedAt = previous.installedAt,
            )
        }
    }

    @Volatile
    private var recordProblemShown = false

    /** Changes the install record of [game]'s package. A failure to save is a notice: only a future update's savings depend on it. */
    private suspend fun saveRecord(game: Game, change: (InstallRecord) -> InstallRecord) {
        try {
            withContext(Dispatchers.IO) { installRecords.update(game.packageName, change) }
        } catch (e: IOException) {
            if (!recordProblemShown) {
                recordProblemShown = true
                notices.show(
                    "QuestShelf could not save its list of installed game files (${e.message}). The next update of " +
                        "${game.title} may check or download its game data again.",
                )
            }
        }
    }

    /**
     * Refreshes Android's list of installed apps until it shows [packageName] at [expected] or newer
     * (any version when [expected] is null). True once it does; false after [installedListTimeoutMs].
     * With [waitForIt] false it refreshes once and returns true.
     */
    private suspend fun awaitInstalled(packageName: String, expected: Long?, waitForIt: Boolean): Boolean {
        if (!waitForIt) {
            installedApps.refreshNow()
            return true
        }
        val shown = withTimeoutOrNull(installedListTimeoutMs) {
            while (true) {
                installedApps.refreshNow()
                val version = installedApps.versions.value[packageName]
                if (version != null && (expected == null || version >= expected)) break
                delay(INSTALLED_POLL_MS)
            }
            true
        }
        return shown == true
    }

    /**
     * QuestShelf came back on screen. A download that finished while it was away waits for the
     * Install button (the system prompt needs the app on screen), so the user is told, once per
     * download, with a way to the Downloads page.
     */
    fun onAppVisible() {
        val canInstall = apkInstaller.canInstall()
        for (task in _tasks.value.values) {
            val state = task.state as? TaskState.ReadyToInstall ?: continue
            if (state.why != ReadyWhy.NotOnScreen && state.why != ReadyWhy.NoPermission) continue
            if (!announced.add(task.game.id)) continue
            notices.post(
                if (canInstall) {
                    "${task.game.title} finished downloading while QuestShelf was not on screen. Press Install when you are ready."
                } else {
                    "${task.game.title} is downloaded. QuestShelf needs to be allowed to install apps before it can install it."
                },
                NoticeKind.Info,
                NoticeAction.OpenDownloads,
            )
        }
    }

    /** True at most every [intervalMs], or when [force]d: keeps progress updates from flooding the screen. */
    private class Throttle(private val intervalMs: Long = 200) {
        private var last = 0L

        fun ready(force: Boolean): Boolean {
            val now = System.nanoTime()
            if (!force && last != 0L && now - last < intervalMs * 1_000_000) return false
            last = now
            return true
        }
    }

    /** Smoothed download speed. Returns a value a few times per second, null in between. */
    private class SpeedMeter {
        private var lastTime = 0L
        private var lastBytes = 0L
        private var speed = 0.0

        fun sample(totalBytes: Long): Long? {
            val now = System.nanoTime()
            if (lastTime == 0L) {
                lastTime = now
                lastBytes = totalBytes
                return 0
            }
            val elapsed = now - lastTime
            if (elapsed < SAMPLE_INTERVAL_NS) return null
            val instant = (totalBytes - lastBytes).coerceAtLeast(0) * 1e9 / elapsed
            speed = if (speed == 0.0) instant else speed * 0.7 + instant * 0.3
            lastTime = now
            lastBytes = totalBytes
            return speed.toLong()
        }
    }

    companion object {
        private const val NO_FILES = "This catalog entry has no files to download"
        const val MAX_RETRIES = 5
        private const val RETRY_DELAY_MS = 1500L
        private const val STALL_AFTER_MS = 5_000L

        /** How long a job waits before asking again whether the install prompt can be shown. */
        private const val INSTALL_WAIT_POLL_MS = 1_000L
        private const val STALL_POLL_MS = 1_000L
        private const val SAMPLE_INTERVAL_NS = 300_000_000L
        private const val INSTALLED_POLL_MS = 500L
    }
}
