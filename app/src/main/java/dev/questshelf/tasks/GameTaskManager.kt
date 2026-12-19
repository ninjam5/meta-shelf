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
import dev.questshelf.install.AppInstaller
import dev.questshelf.install.InstallProgress
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledVersions
import dev.questshelf.install.ObbInstaller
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
import dev.questshelf.update.normalizeSha256
import dev.questshelf.update.planUpdate
import dev.questshelf.update.resolveAbandoned
import dev.questshelf.util.SafePaths
import dev.questshelf.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

/** Not enough free space for a download; the message says how much is needed and how much is free. */
class NotEnoughSpaceException(message: String) : IOException(message)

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
) : TaskController {
    private val _tasks = MutableStateFlow<Map<String, GameTask>>(emptyMap())
    override val tasks: StateFlow<Map<String, GameTask>> = _tasks.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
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

    init {
        // Keep the foreground service running exactly while something is downloading or being checked.
        scope.launch {
            tasks
                .map { all -> all.values.any { it.state.keepsServiceRunning } }
                .distinctUntilChanged()
                .collect { downloading ->
                    if (downloading) DownloadService.start(context) else DownloadService.stop(context)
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

    /** Starts, resumes or retries the job for [game]. Finished files of this exact entry are not downloaded again. */
    override fun start(game: Game) {
        if (_tasks.value[game.id]?.state?.isBusy == true) return
        announced -= game.id
        stepsOf.remove(game.id)
        setState(game, TaskState.Preparing(PrepStep.CheckingInstalled))
        jobs[game.id] = scope.launch {
            try {
                runPipeline(game)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotEnoughSpaceException) {
                setState(game, TaskState.Failed(e.message.orEmpty(), kind = FailureKind.NotEnoughSpace))
            } catch (e: Exception) {
                setState(game, TaskState.Failed(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /**
     * Stops the job but keeps what was fetched so far. During the download it becomes Paused (or
     * ready to install, if everything is there); while it waits for another install, hands the APK
     * to Android or waits for the system prompt, it becomes ready to install again (the prompt's
     * session is abandoned, as when the user closes the prompt). The task says it is stopping at
     * once. Nothing is stopped once Android has installed the app ([TaskState.Finishing]).
     */
    override fun pause(id: String) {
        val task = _tasks.value[id] ?: return
        val state = task.state
        if (!state.canStop || !stopping.add(id)) return
        _tasks.update { all -> all[id]?.let { all + (id to it.copy(stopping = true)) } ?: all }
        scope.launch {
            jobs.remove(id)?.cancelAndJoin()
            val now = _tasks.value[id]?.state
            stopping -= id
            // The job ended on its own while it was being stopped (installed, or failed): keep that.
            if (now == null || now == TaskState.Done || now is TaskState.Failed) {
                _tasks.update { all -> all[id]?.let { all + (id to it.copy(stopping = false)) } ?: all }
                return@launch
            }
            val next = if (state.stopsBeforeInstall || now.stopsBeforeInstall) {
                TaskState.ReadyToInstall(ReadyWhy.Stopped)
            } else {
                try {
                    when (val fromDisk = withContext(Dispatchers.IO) { stateFromDisk(task.game) }) {
                        is TaskState.ReadyToInstall -> TaskState.ReadyToInstall(ReadyWhy.Stopped)
                        else -> fromDisk
                    }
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
     * ([abandonUpdate]).
     */
    override fun cancel(id: String) {
        val task = _tasks.value[id] ?: return
        scope.launch {
            jobs.remove(id)?.cancelAndJoin()
            val problem = try {
                val deleted = withContext(Dispatchers.IO) { deleteTree(dirFor(task.game)) }
                if (deleted) null else "Could not delete all downloaded files of ${task.game.title}. Try again."
            } catch (e: IOException) {
                "Could not delete the downloaded files of ${task.game.title}: ${e.message}"
            }
            if (problem == null) {
                abandonUpdate(task)
                _tasks.update { it - id }
            } else {
                setState(task.game, TaskState.Failed(problem))
            }
        }
    }

    /**
     * [task]'s download is gone and its update will not finish: clean up the game data it placed
     * (see [cleanUpPending]). Not while the system install prompt may still be open (handing over,
     * [TaskState.Installing]) or the app was just installed ([TaskState.Finishing]):
     * if the user still confirms it, those files are the new version's. A later sweep ([restore])
     * handles them then.
     */
    private suspend fun abandonUpdate(task: GameTask) {
        val state = task.state
        if (state is TaskState.HandingOver || state == TaskState.Installing || state is TaskState.Finishing) return
        val entry = DownloadFolderRecord.recordFor(task.game)
        cleanUpPending(task.game.packageName, exceptTask = task.game.id, scan = true, title = task.game.title) { item ->
            item.entry != entry
        }
    }

    /** Removes a finished task from the list. */
    override fun dismiss(id: String) {
        if (_tasks.value[id]?.state is TaskState.Done) _tasks.update { it - id }
    }

    /**
     * Run for every published catalog. Brings back unfinished downloads that are still on disk,
     * but only those whose folder belongs to the entry the catalog lists now; a folder from another
     * version is deleted instead, never offered for install. A task whose game changed in the
     * catalog follows it (see [followCatalog]). Last, game data placed for updates that can no
     * longer finish (no task, no folder of their entry) is cleaned up ([sweepPending]).
     */
    fun restore(games: List<Game>) {
        scope.launch(Dispatchers.IO) {
            val folders = downloadRoot.list()?.toSet().orEmpty()
            for (game in games) {
                val task = _tasks.value[game.id]
                if (task != null) {
                    followCatalog(task, game)
                    continue
                }
                if (game.safeId in folders) restoreFromDisk(game)
            }
            sweepPending()
        }
    }

    private suspend fun restoreFromDisk(game: Game) = folderLock.withLock {
        if (_tasks.value.containsKey(game.id)) return@withLock
        val state = try {
            if (discardIfStale(game)) {
                notices.show(
                    "An unfinished download of ${game.title} was for a different version than your library lists " +
                        "now, so it was deleted. Download it again from the Library.",
                )
                return@withLock
            }
            // Nobody pressed Pause: QuestShelf closed while it downloaded.
            when (val fromDisk = stateFromDisk(game)) {
                is TaskState.Paused -> fromDisk.copy(byUser = false)
                else -> fromDisk
            }
        } catch (e: IOException) {
            TaskState.Failed(e.message ?: "Could not read the downloaded files")
        }
        if (state is TaskState.Paused && state.doneBytes == 0L) return@withLock
        _tasks.update { if (it.containsKey(game.id)) it else it + (game.id to GameTask(game, state)) }
    }

    /**
     * The catalog now lists [game] differently from the entry [task] was started for (another
     * version, other files). Its download no longer fits:
     * - still downloading or checking: stopped, its folder emptied, and started again with the new entry
     *   (which cleans up game data the old entry placed, when it starts);
     * - paused, ready to install or failed: its folder is deleted, game data the old entry's update
     *   placed is cleaned up ([abandonUpdate]), and the task removed;
     * - installing, copying data or done: left alone (the install is under way or over).
     */
    private suspend fun followCatalog(task: GameTask, game: Game) {
        if (DownloadFolderRecord.recordFor(task.game) == DownloadFolderRecord.recordFor(game)) return
        when (task.state) {
            // The install is under way or over.
            is TaskState.HandingOver, TaskState.Installing, is TaskState.PlacingData, is TaskState.Finishing,
            TaskState.Done -> return
            is TaskState.Preparing, is TaskState.WaitingForDownload, is TaskState.Downloading, is TaskState.Verifying,
            is TaskState.Checking, is TaskState.WaitingForInstall -> {
                jobs.remove(game.id)?.cancelAndJoin()
                _tasks.update { it - game.id }
                notices.show(
                    "Your library now lists a different version of ${game.title}, so its download started again " +
                        "with that version.",
                )
                start(game)
            }
            is TaskState.Paused, is TaskState.ReadyToInstall, is TaskState.Failed -> {
                val deleted = try {
                    folderLock.withLock { withContext(Dispatchers.IO) { deleteTree(dirFor(game)) } }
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
                if (_tasks.value[game.id] == task) abandonUpdate(task)
                val removed = _tasks.value[game.id] == task
                _tasks.update { if (it[game.id] == task) it - game.id else it }
                if (removed && task.state !is TaskState.Failed) {
                    notices.show(
                        "Your library now lists a different version of ${game.title}, so its earlier download was " +
                            "deleted. Download it again from the Library.",
                    )
                }
            }
        }
    }

    /**
     * Deletes one folder of downloaded files, stopping its task first if there is one.
     * Throws an [IOException] if [folder] is not a plain folder name directly inside
     * [downloadRoot] (nothing is touched then), or if not everything could be deleted. The
     * message is written to follow "Could not delete ...: ".
     */
    override suspend fun deleteDownloadFolder(folder: String) {
        val dir = SafePaths.childOf(downloadRoot, folder)
        val task = _tasks.value.values.firstOrNull { it.game.safeId == folder }
        if (task != null) {
            jobs.remove(task.game.id)?.cancelAndJoin()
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
        // The update of that entry is abandoned: game data it placed in Android/obb is cleaned up.
        if (task != null) {
            abandonUpdate(task)
        } else if (record != null && PackageNames.isValid(record.packageName)) {
            cleanUpPending(record.packageName, exceptTask = null, scan = true, title = folder) { item ->
                item.entry != record || item.folder != folder
            }
        }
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
    }

    /** Sets [state] only if [game]'s task is still in a state [current] accepts (a stop may have replaced it). */
    private fun replaceState(game: Game, current: (TaskState) -> Boolean, state: (TaskState) -> TaskState) {
        _tasks.update { all ->
            val task = all[game.id]
            if (task != null && current(task.state)) all + (game.id to task.copy(state = state(task.state))) else all
        }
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

    /** The plan for [game] as things are on disk now. [extra] are hashes just computed, used even if they could not be saved. */
    private suspend fun currentPlan(game: Game, extra: List<RecordedFile> = emptyList()): UpdatePlan {
        val installed = installedKnowledge(game.packageName)
        return withContext(Dispatchers.IO) {
            val record = installRecords.find(game.packageName) ?: InstallRecord(game.packageName)
            planUpdate(
                game = game,
                installedVersion = installed.version,
                record = record.copy(checked = record.checked + extra),
                obbFolder = obbInstaller.listFiles(game.packageName),
                installedVersionConfirmed = installed.fresh,
            )
        }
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
        val sizesKnown = plan.download.all { it.size > 0 }
        val total = if (sizesKnown) plan.download.sumOf { it.size } else -1L
        val toCheck = plan.toCheck.sumOf { it.size.coerceAtLeast(0) }
        val entries = dir.list()?.toList().orEmpty()
        if (DownloadFolderRecord.isStale(readFolderRecord(dir), game, entries)) return TaskState.Paused(0, total, toCheck)
        if (files.all { fileIn(dir, it).isFile }) return TaskState.ReadyToInstall()
        val done = files.sumOf { FileDownloader.bytesOnDisk(fileIn(dir, it)) }
        return TaskState.Paused(done, total, toCheck)
    }

    // ---- the job ----

    private suspend fun runPipeline(game: Game) {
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
        val checked = withDownloadSlot(game) { downloadAll(game, dir, installedAtStart) }

        // Skip the APK step if this exact version is already installed (a retry after the
        // data copy failed, for example).
        val needsApk = game.apks.isNotEmpty() &&
            !(game.versionCode > 0 && installedKnowledge(game.packageName).version == game.versionCode)
        stepsOf[game.id]?.let { steps ->
            if ((JobStep.CheckApp in steps) != needsApk) {
                stepsOf[game.id] = jobSteps(JobStep.CheckData in steps, JobStep.Download in steps, needsApk)
            }
        }

        var apkVersion: Long? = null
        if (needsApk) {
            // Before anything reaches the system: is this the right app, and can it go over the installed one?
            setState(game, TaskState.Checking(0, -1, CheckKind.App))
            val verdict = runInterruptible(Dispatchers.IO) {
                checkDownloadedApk(
                    game,
                    packageFacts.readApk(fileIn(dir, game.apks.first())),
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

        if (needsApk && (!isAppInForeground() || !apkInstaller.canInstall())) {
            // The system prompt can only be shown while the app is on screen.
            setState(game, TaskState.ReadyToInstall(if (!isAppInForeground()) ReadyWhy.NotOnScreen else ReadyWhy.NoPermission))
            return
        }
        withInstallLock(game) { installAll(game, dir, needsApk, apkVersion, checked) }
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
     * Makes the folder belong to [game]'s entry, checks game data already in place, and downloads
     * the rest. Returns the hashes it computed, so the install step can use them even if they could
     * not be saved. [installed] is the version installed when the job started, for the job's steps.
     */
    private suspend fun downloadAll(game: Game, dir: File, installed: Long?): List<RecordedFile> {
        setState(game, TaskState.Preparing(PrepStep.Planning))
        prepareFolder(game, dir)

        var plan = currentPlan(game)
        val needsApk = game.apks.isNotEmpty() && !(game.versionCode > 0 && installed == game.versionCode)
        stepsOf[game.id] = jobSteps(
            checksData = plan.toCheck.isNotEmpty(),
            downloads = plan.download.isNotEmpty(),
            checksApp = needsApk,
        )
        var checked = emptyList<RecordedFile>()
        if (plan.toCheck.isNotEmpty()) {
            checked = checkInPlace(game, plan.toCheck)
            plan = currentPlan(game, checked)
        }
        // Anything that changed while it was being checked is downloaded again.
        val files = plan.download + plan.toCheck
        if (files.isNotEmpty() && stepsOf[game.id]?.contains(JobStep.Download) == false) {
            stepsOf[game.id] = jobSteps(checksData = true, downloads = true, checksApp = needsApk)
        }
        val sizesKnown = files.all { it.size > 0 }
        val total = if (sizesKnown) files.sumOf { it.size } else -1L

        withContext(Dispatchers.IO) {
            val onDisk = files.sumOf { FileDownloader.bytesOnDisk(fileIn(dir, it)) }
            val needed = plan.freeSpaceNeeded(onDisk)
            if (needed != null) {
                val free = dir.usableSpace
                if (free < needed) {
                    throw NotEnoughSpaceException(
                        "Not enough storage: ${formatBytes(needed)} must be free, ${formatBytes(free)} is",
                    )
                }
            }
        }

        var finishedBytes = 0L
        // The last amount shown, so a failed attempt does not make the bar jump back.
        var shown = 0L
        val meter = SpeedMeter()
        for (file in files) {
            val dest = fileIn(dir, file)
            var failures = 0
            while (true) {
                var startedAt = -1L
                var reached = -1L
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
                            downloader.download(
                                file,
                                dest,
                                headersFor(file.url),
                                onVerify = { done, size ->
                                    lastByteAt.set(System.nanoTime())
                                    setState(game, TaskState.Verifying(done, size, file.fileName))
                                },
                            ) { done, _ ->
                                if (startedAt < 0) startedAt = done
                                if (done > reached) lastByteAt.set(System.nanoTime())
                                reached = done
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
                    throw e
                } catch (e: IOException) {
                    // A dropped connection: wait a little and continue from where it stopped. Only an
                    // attempt that received bytes starts the count again; one that failed before its
                    // first byte (server off, refused, answering 5xx) counts towards giving up.
                    if (startedAt >= 0 && reached > startedAt) failures = 0
                    failures++
                    if (failures > MAX_RETRIES) {
                        throw IOException("The download kept failing: ${e.message}", e)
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
        return checked
    }

    /** No byte arrived for a while: the download is shown as waiting for the server, without an old speed. */
    private fun markStalled(game: Game) {
        replaceState(game, { it is TaskState.Downloading && it.retry == null && !it.stalled }) {
            (it as TaskState.Downloading).copy(bytesPerSecond = 0, stalled = true)
        }
    }

    /**
     * Hashes game data that is already in place but whose checksum is not known yet, once, and
     * records the result so it is not hashed again. Returns what was found.
     */
    private suspend fun checkInPlace(game: Game, files: List<RemoteFile>): List<RecordedFile> {
        val total = files.sumOf { it.size.coerceAtLeast(0) }
        var before = 0L
        val meter = SpeedMeter()
        val results = mutableListOf<RecordedFile>()
        setState(game, TaskState.Checking(0, total, CheckKind.GameData))
        for (file in files) {
            val found = withContext(Dispatchers.IO) {
                val target = obbInstaller.fileFor(game.packageName, file.fileName)
                val size = target.length()
                val modifiedAt = target.lastModified()
                val sha = hash(target) { done ->
                    ensureActive()
                    meter.sample(before + done)?.let { setState(game, TaskState.Checking(before + done, total, CheckKind.GameData)) }
                }
                RecordedFile(file.fileName, size, sha, modifiedAt)
            }
            results += found
            before += found.size
        }
        saveRecord(game) { record ->
            val names = results.map { it.name.lowercase() }.toSet()
            record.copy(checked = record.checked.filterNot { it.name.lowercase() in names } + results)
        }
        return results
    }

    /**
     * Installs what [downloadAll] fetched. The order keeps a working game at every step:
     * 1. game-data files with names the installed version does not have are placed (update only;
     *    the old files stay, so a cancelled update leaves the game as it was);
     * 2. the APK is handed to the system;
     * 3. game-data files replacing one of the same name are swapped in (for a first install, all of them);
     * 4. game data the new version no longer uses is removed (a failure is a notice, not a failed update);
     * 5. the install record is saved, the download folder deleted, and the task is Done once
     *    Android's list of installed apps shows the new version.
     */
    private suspend fun installAll(
        game: Game,
        dir: File,
        needsApk: Boolean,
        apkVersion: Long?,
        checked: List<RecordedFile>,
    ) {
        // The download may have taken long; decide the order and the clean-up on a scan made now.
        installedApps.refreshNow()
        cleanUpPending(game.packageName, exceptTask = game.id, scan = false, title = null) { item ->
            item.entry == DownloadFolderRecord.recordFor(game)
        }
        val plan = currentPlan(game, checked)
        if (plan.toCheck.isNotEmpty()) {
            throw IOException("The game data of ${game.title} on the headset changed while it downloaded. Try again.")
        }
        val installedBefore = installedKnowledge(game.packageName).version
        val placed = mutableListOf<RemoteFile>()

        val newNamesFirst = needsApk && plan.isUpdate
        if (newNamesFirst && plan.placeBeforeApk.isNotEmpty()) {
            // Recorded as pending, not as the installed version's: until the update finishes they
            // are not used by what is installed, and they are removed if the update is abandoned.
            placeObbs(game, dir, plan.placeBeforeApk, placed, pendingSince = installedBefore)
        }
        if (needsApk) {
            val apks = game.apks.map { fileIn(dir, it) }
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
            }
            when (val result = apkInstaller.install(game.packageName, apks, progress)) {
                InstallResult.Success -> Unit
                InstallResult.Cancelled -> {
                    setState(game, TaskState.ReadyToInstall(ReadyWhy.PromptClosed))
                    return
                }
                is InstallResult.Failure -> {
                    val facts = InstallFacts(
                        installedVersion = installedBefore,
                        newVersion = apkVersion ?: game.versionCode.takeIf { it > 0 },
                        archivedVersion = archivedVersion(game.packageName),
                    )
                    setState(
                        game,
                        TaskState.Failed(installFailureMessage(result, game.title, facts), blocked = isRefusedForGood(result, facts)),
                    )
                    return
                }
            }
        }
        val rest = if (newNamesFirst) plan.placeAfterApk else plan.placeBeforeApk + plan.placeAfterApk
        if (rest.isNotEmpty()) {
            placeObbs(game, dir, rest, placed)
        }
        // From here on the game is installed: nothing may cut this short before the record is saved
        // and the task says Done (a Pause or Delete pressed now waits for it).
        withContext(NonCancellable) { finish(game, dir, needsApk, apkVersion, plan.superfluous, placed) }
    }

    /** Removes old game data, deletes the download, waits for Android's list, saves the record, then Done. */
    private suspend fun finish(
        game: Game,
        dir: File,
        needsApk: Boolean,
        apkVersion: Long?,
        superfluous: List<String>,
        placed: List<RemoteFile>,
    ) {
        setState(game, TaskState.Finishing(FinishStep.RemovingOldData))
        val notRemoved = removeSuperfluous(game.packageName, superfluous)

        setState(game, TaskState.Finishing(FinishStep.CleaningUp))
        val cleanedUp = withContext(Dispatchers.IO) { deleteTree(dir) }
        val expected = if (needsApk) apkVersion ?: game.versionCode.takeIf { it > 0 } else null
        setState(game, TaskState.Finishing(FinishStep.ConfirmingInstall))
        val listed = awaitInstalled(game.packageName, expected, waitForIt = needsApk)
        val versionCode = installedApps.versions.value[game.packageName] ?: expected ?: game.versionCode
        saveInstallRecord(game, placed, versionCode)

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
     * an update that has not finished (see [PendingUpdate]).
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
            setState(game, TaskState.PlacingData(index + 1, files.size, before, total))
            withContext(Dispatchers.IO) {
                obbInstaller.install(game.packageName, listOf(file to fileIn(dir, file))) { _, done ->
                    if (throttle.ready(force = false)) {
                        setState(game, TaskState.PlacingData(index + 1, files.size, (before + done).coerceAtMost(total), total))
                    }
                }
            }
            before += file.size.coerceAtLeast(0)
            placed += file
            val onDisk = withContext(Dispatchers.IO) {
                obbInstaller.listFiles(game.packageName).firstOrNull { it.name.equals(file.fileName, ignoreCase = true) }
            } ?: continue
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
     * [scan] the installed apps are scanned first. [title] names the game in a notice when the
     * user asked for this (null: quietly; a later attempt tries again). Never throws but for a
     * cancellation.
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
     * Records what QuestShelf installed: [versionCode] and the game-data files of the entry now in
     * place, split into those QuestShelf placed (now or earlier) and those it only checked. Files it
     * placed earlier that are still there although the entry no longer lists them (removal failed,
     * or the entry lists no game data) stay in the record, so a later update can still remove them.
     * Files placed for this entry while its update was unfinished ([PendingUpdate]) are now the
     * installed version's: they count as placed, and the pending entry is closed.
     */
    private suspend fun saveInstallRecord(game: Game, placedNow: List<RemoteFile>, versionCode: Long) {
        val disk = withContext(Dispatchers.IO) { obbInstaller.listFiles(game.packageName) }.associateBy { it.name.lowercase() }
        val entry = DownloadFolderRecord.recordFor(game)
        saveRecord(game) { previous ->
            val finished = previous.pending.filter { it.entry == entry && it.folder == game.safeId }
            val placedNames = (placedNow.map { it.fileName } + previous.placed.map { it.name } + finished.flatMap { it.files }.map { it.name })
                .map { it.lowercase() }
                .toSet()
            val listed = game.obbs.associateBy { it.fileName.lowercase() }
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
            InstallRecord(game.packageName, versionCode, placed, checked, pending = previous.pending - finished.toSet())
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
        private const val STALL_POLL_MS = 1_000L
        private const val SAMPLE_INTERVAL_NS = 300_000_000L
        private const val INSTALLED_POLL_MS = 500L
    }
}
