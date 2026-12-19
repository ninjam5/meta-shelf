package dev.questshelf.tasks

import android.content.Context
import dev.questshelf.Notices
import dev.questshelf.TaskController
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.DownloadService
import dev.questshelf.download.FatalDownloadException
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.ApkInstaller
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApps
import dev.questshelf.install.ObbInstaller
import dev.questshelf.util.SafePaths
import dev.questshelf.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

sealed interface TaskState {
    /** Waiting for another download to finish. */
    data object Queued : TaskState

    /** [totalBytes] is -1 when the catalog does not give sizes. */
    data class Downloading(val doneBytes: Long, val totalBytes: Long, val bytesPerSecond: Long) : TaskState

    data class Paused(val doneBytes: Long, val totalBytes: Long) : TaskState

    /** Everything is downloaded; waiting for the user to start the install. */
    data object ReadyToInstall : TaskState

    /** Handed to the system; usually waiting for the user to confirm. */
    data object Installing : TaskState

    data object CopyingData : TaskState

    data object Done : TaskState

    data class Failed(val message: String) : TaskState

    /** A job is running for this task right now. */
    val isBusy: Boolean
        get() = this is Queued || this is Downloading || this is Installing || this is CopyingData

    /** The task still needs time or attention. */
    val isActive: Boolean get() = isBusy || this is ReadyToInstall
}

data class GameTask(val game: Game, val state: TaskState)

/**
 * Runs the whole job for a game: download every file, install the APK, then move the
 * data files into place. One download runs at a time, and one install at a time.
 */
class GameTaskManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val downloader: FileDownloader,
    private val apkInstaller: ApkInstaller,
    private val obbInstaller: ObbInstaller,
    private val installedApps: InstalledApps,
    private val isAppInForeground: () -> Boolean,
    private val headersFor: (String) -> Map<String, String>,
    private val notices: Notices,
    /** Deletes a folder and everything in it; false if anything is left. Replaced in tests. */
    private val deleteTree: (File) -> Boolean = { it.deleteRecursively() },
    /** True if the package is archived (uninstalled with its data kept); changes some failure messages. */
    private val isArchived: (packageName: String) -> Boolean = { false },
) : TaskController {
    private val _tasks = MutableStateFlow<Map<String, GameTask>>(emptyMap())
    override val tasks: StateFlow<Map<String, GameTask>> = _tasks.asStateFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val downloadSlot = Semaphore(1)
    private val installLock = Mutex()

    init {
        // Keep the foreground service running exactly while something is downloading.
        scope.launch {
            tasks
                .map { all -> all.values.any { it.state is TaskState.Queued || it.state is TaskState.Downloading } }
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

    /** Starts, resumes or retries the job for [game]. Finished files are not downloaded again. */
    override fun start(game: Game) {
        if (_tasks.value[game.id]?.state?.isBusy == true) return
        setState(game, TaskState.Queued)
        jobs[game.id] = scope.launch {
            try {
                runPipeline(game)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setState(game, TaskState.Failed(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    /** Stops a download but keeps what was fetched so far. */
    override fun pause(id: String) {
        val task = _tasks.value[id] ?: return
        if (task.state !is TaskState.Queued && task.state !is TaskState.Downloading) return
        scope.launch {
            jobs.remove(id)?.cancelAndJoin()
            val state = try {
                withContext(Dispatchers.IO) { stateFromDisk(task.game) }
            } catch (e: IOException) {
                TaskState.Failed(e.message ?: "Could not read the downloaded files")
            }
            setState(task.game, state)
        }
    }

    /**
     * Stops the job and deletes its downloaded files. If they cannot all be deleted, the task
     * stays, as [TaskState.Failed] with the reason, so the user sees it and can try again.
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
            if (problem == null) _tasks.update { it - id } else setState(task.game, TaskState.Failed(problem))
        }
    }

    /** Removes a finished task from the list. */
    override fun dismiss(id: String) {
        if (_tasks.value[id]?.state is TaskState.Done) _tasks.update { it - id }
    }

    /** After a restart: bring back unfinished downloads that are still on disk. */
    fun restore(games: List<Game>) {
        scope.launch(Dispatchers.IO) {
            val folders = downloadRoot.list()?.toSet().orEmpty()
            for (game in games) {
                if (game.safeId !in folders || _tasks.value.containsKey(game.id)) continue
                val state = try {
                    stateFromDisk(game)
                } catch (e: IOException) {
                    TaskState.Failed(e.message ?: "Could not read the downloaded files")
                }
                if (state is TaskState.Paused && state.doneBytes == 0L) continue
                _tasks.update { if (it.containsKey(game.id)) it else it + (game.id to GameTask(game, state)) }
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
        val deleted = withContext(Dispatchers.IO) { deleteTree(dir) }
        if (!deleted) throw IOException("some files in $folder could not be deleted. Try again.")
    }

    private fun setState(game: Game, state: TaskState) {
        _tasks.update { it + (game.id to GameTask(game, state)) }
    }

    private fun pendingFiles(game: Game): List<RemoteFile> =
        game.apks + game.obbs.filterNot { obbInstaller.isInPlace(game.packageName, it) }

    /**
     * What the files on disk say about [game]'s job. Everything that still has to be downloaded
     * is complete (or nothing is left to download, for example a data-only entry whose files
     * are already in Android/obb): [TaskState.ReadyToInstall], since Install finishes the job
     * without downloading anything. An entry without any files cannot be finished at all.
     */
    @Throws(IOException::class)
    private fun stateFromDisk(game: Game): TaskState {
        if (game.apks.isEmpty() && game.obbs.isEmpty()) return TaskState.Failed(NO_FILES)
        val dir = dirFor(game)
        val files = pendingFiles(game)
        val sizesKnown = files.all { it.size > 0 }
        val total = if (sizesKnown) files.sumOf { it.size } else -1L
        if (files.all { fileIn(dir, it).isFile }) return TaskState.ReadyToInstall
        val done = files.sumOf { FileDownloader.bytesOnDisk(fileIn(dir, it)) }
        return TaskState.Paused(done, total)
    }

    private suspend fun runPipeline(game: Game) {
        if (game.apks.isEmpty() && game.obbs.isEmpty()) throw IOException(NO_FILES)
        val dir = dirFor(game)
        downloadSlot.withPermit { downloadAll(game, dir) }

        // Skip the APK step if this exact version is already installed (a retry after the
        // data copy failed, for example).
        val needsApk = game.apks.isNotEmpty() &&
            !(game.versionCode > 0 && installedApps.versions.value[game.packageName] == game.versionCode)

        if (needsApk && (!isAppInForeground() || !apkInstaller.canInstall())) {
            // The system prompt can only be shown while the app is on screen.
            setState(game, TaskState.ReadyToInstall)
            return
        }
        installLock.withLock { installAll(game, dir, needsApk) }
    }

    private suspend fun downloadAll(game: Game, dir: File) {
        val files = pendingFiles(game)
        val sizesKnown = files.all { it.size > 0 }
        val total = if (sizesKnown) files.sumOf { it.size } else -1L

        withContext(Dispatchers.IO) {
            dir.mkdirs()
            if (sizesKnown) {
                val onDisk = files.sumOf { FileDownloader.bytesOnDisk(fileIn(dir, it)) }
                // The download itself, a second copy of the APK while it installs, and some headroom.
                val needed = (total - onDisk) + game.apks.sumOf { it.size } + STORAGE_RESERVE
                val free = dir.usableSpace
                if (free < needed) {
                    throw IOException(
                        "Not enough storage: ${formatBytes(needed)} must be free, ${formatBytes(free)} is",
                    )
                }
            }
        }

        var finishedBytes = 0L
        val meter = SpeedMeter()
        for (file in files) {
            val dest = fileIn(dir, file)
            var failures = 0
            while (true) {
                var startedAt = -1L
                var reached = 0L
                try {
                    downloader.download(file, dest, headersFor(file.url)) { done, _ ->
                        if (startedAt < 0) startedAt = done
                        reached = done
                        meter.sample(finishedBytes + done)?.let { speed ->
                            setState(game, TaskState.Downloading(finishedBytes + done, total, speed))
                        }
                    }
                    break
                } catch (e: FatalDownloadException) {
                    throw e
                } catch (e: IOException) {
                    // A dropped connection: wait a little and continue from where it stopped.
                    if (reached > startedAt) failures = 0
                    failures++
                    if (failures > MAX_RETRIES) {
                        throw IOException("The download kept failing: ${e.message}", e)
                    }
                    setState(game, TaskState.Downloading(finishedBytes + reached, total, 0))
                    delay(RETRY_DELAY_MS * failures)
                }
            }
            finishedBytes += dest.length()
            setState(game, TaskState.Downloading(finishedBytes, total, 0))
        }
    }

    private suspend fun installAll(game: Game, dir: File, needsApk: Boolean) {
        if (needsApk) {
            setState(game, TaskState.Installing)
            when (val result = apkInstaller.install(game.packageName, game.apks.map { fileIn(dir, it) })) {
                InstallResult.Success -> Unit
                InstallResult.Cancelled -> {
                    setState(game, TaskState.ReadyToInstall)
                    return
                }
                is InstallResult.Failure -> {
                    val archived = isArchived(game.packageName)
                    setState(game, TaskState.Failed(installFailureMessage(result, game.title, archived)))
                    return
                }
            }
        }
        if (game.obbs.isNotEmpty()) {
            setState(game, TaskState.CopyingData)
            withContext(Dispatchers.IO) {
                obbInstaller.install(game.packageName, game.obbs.map { it to fileIn(dir, it) })
            }
        }
        val cleanedUp = withContext(Dispatchers.IO) { deleteTree(dir) }
        installedApps.refresh()
        setState(game, TaskState.Done)
        if (!cleanedUp) {
            // The game itself is installed; only the leftover download is in the way.
            notices.show(
                "${game.title} is installed, but some of its downloaded files could not be deleted. " +
                    "You can delete them on the Storage page.",
            )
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

    private companion object {
        const val NO_FILES = "This catalog entry has no files to download"
        const val MAX_RETRIES = 5
        const val RETRY_DELAY_MS = 1500L
        const val SAMPLE_INTERVAL_NS = 300_000_000L
        const val STORAGE_RESERVE = 256L * 1024 * 1024
    }
}
