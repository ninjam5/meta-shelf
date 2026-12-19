package dev.questshelf.storage

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import dev.questshelf.AppInventory
import dev.questshelf.StorageController
import dev.questshelf.install.ObbInstaller
import dev.questshelf.update.DownloadFolderRecord
import dev.questshelf.util.SafePaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * How much space one installed app takes.
 *
 * With usage access the system reports exact numbers ([exact] is true) and [dataBytes]
 * covers saves and cache. Without it only the APK and the Android/obb folder can be
 * measured, so save data is not counted.
 */
data class AppSize(
    val appBytes: Long,
    val dataBytes: Long,
    val obbBytes: Long,
    val exact: Boolean,
) {
    val totalBytes: Long get() = appBytes + dataBytes + obbBytes
}

/** A folder of downloaded files that has not been installed (or cleaned up) yet. */
data class DownloadFolder(val name: String, val bytes: Long)

/** Game data left in Android/obb by an app that is no longer installed. */
data class LeftoverData(val packageName: String, val bytes: Long)

data class StorageSnapshot(
    val totalBytes: Long,
    val freeBytes: Long,
    val appSizes: Map<String, AppSize>,
    val downloads: List<DownloadFolder>,
    val leftovers: List<LeftoverData>,
    val exactSizes: Boolean,
    /**
     * Leftover game data was looked for in this measurement: it was made with the installed list of
     * a scan of this run. False: [leftovers] is empty because nobody looked, not because there are none.
     */
    val leftoversLookedFor: Boolean = false,
) {
    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0)
    val appsBytes: Long get() = appSizes.values.sumOf { it.totalBytes }
    val downloadsBytes: Long get() = downloads.sumOf { it.bytes }
    val otherBytes: Long get() = (usedBytes - appsBytes - downloadsBytes).coerceAtLeast(0)
}

/**
 * What the Storage page may ask of the task manager before it deletes game data: only whether a job
 * is working on a package's game. Implemented by `GameTaskManager`.
 */
fun interface GameDataJobs {
    /**
     * True while a job of [packageName]'s game runs, or finished in this run and Android's list may
     * not show the install yet: its game data in `Android/obb/<package>` is in use.
     */
    fun isUsingGameData(packageName: String): Boolean
}

/** Measures what is using the headset's storage and deletes the parts this app may delete. */
class StorageRepository(
    private val context: Context,
    private val scope: CoroutineScope,
    private val installedApps: AppInventory,
    private val obbInstaller: ObbInstaller,
    private val downloadRoot: () -> File,
    /** Jobs that may be placing game data right now; their package's data is never deleted as leftover. */
    private val gameJobs: GameDataJobs,
    /** Deletes a folder and everything in it; false if anything is left. Replaced in tests. */
    private val deleteTree: (File) -> Boolean = { it.deleteRecursively() },
) : StorageController {
    private val _snapshot = MutableStateFlow<StorageSnapshot?>(null)
    override val snapshot: StateFlow<StorageSnapshot?> = _snapshot.asStateFlow()

    private val measuring = Mutex()

    /** Measurements running or waiting to run; [measuringNow] is true while there are any. */
    private val measurements = AtomicInteger(0)
    private val _measuringNow = MutableStateFlow(false)
    override val measuringNow: StateFlow<Boolean> = _measuringNow.asStateFlow()

    private val obbRoot: File get() = obbInstaller.root

    init {
        // Sizes are measured for the apps of the latest scan; a scan that publishes a new list
        // (the first one after start, an install, an uninstall) is measured again, even when the
        // screen's list of apps looks the same.
        scope.launch {
            installedApps.versions.drop(1).collect { refresh() }
        }
    }

    /** True if the user granted "usage access", which unlocks exact per-app sizes. */
    override fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    override fun usageAccessIntent(): Intent =
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override fun refresh() {
        scope.launch(Dispatchers.IO) { measureCounted() }
    }

    /** Measures (one at a time) and publishes the result, with [measuringNow] true meanwhile. */
    private suspend fun measureCounted() {
        if (measurements.incrementAndGet() == 1) _measuringNow.value = true
        try {
            measuring.withLock { _snapshot.value = measure() }
        } finally {
            if (measurements.decrementAndGet() == 0) _measuringNow.value = false
        }
    }

    /**
     * Deletes `Android/obb/<packageName>`. Only ever a direct child of Android/obb, and only once
     * the installed-app list has loaded and does not contain [packageName], and no job of that
     * game is running or just finished ([GameDataJobs]: between Android installing a game and the
     * next scan the list does not show it yet, while its data is already in place). Anything else is
     * refused with an [IOException] whose message tells the user why nothing (or not
     * everything) was deleted; it is written to follow "Could not delete ...: ". The storage
     * figures are measured again either way.
     */
    override suspend fun deleteLeftover(packageName: String) = withContext(Dispatchers.IO) {
        try {
            val dir = SafePaths.childOf(obbRoot, packageName)
            val installed = installedApps.versions.value
            // Empty means the package scan has not finished or failed (InstalledApps turns a
            // failure into an empty list). Then any game could still be installed.
            if (installed.isEmpty()) {
                throw IOException(
                    "the list of installed apps could not be read yet, so nothing was deleted. Try again in a moment.",
                )
            }
            if (installed.containsKey(packageName)) {
                throw IOException("$packageName is installed, so its game data is in use and nothing was deleted.")
            }
            if (gameJobs.isUsingGameData(packageName)) {
                throw IOException(
                    "QuestShelf is installing $packageName right now (or has just finished), so its game data is in " +
                        "use and nothing was deleted.",
                )
            }
            if (!deleteTree(dir)) {
                throw IOException("some files in Android/obb/$packageName could not be deleted. Try again.")
            }
        } finally {
            measureCounted()
        }
    }

    private fun measure(): StorageSnapshot {
        val (total, free) = deviceSpace()
        val exact = hasUsageAccess()
        val stats = context.getSystemService(StorageStatsManager::class.java)
        val pm = context.packageManager

        val sizes = installedApps.apps.value.associate { app ->
            app.packageName to sizeOf(app.packageName, exact, stats, pm)
        }

        val downloads = downloadRoot().listFiles().orEmpty()
            .filter { it.isDirectory }
            .map { DownloadFolder(it.name, downloadedBytes(it)) }
            .filter { it.bytes > 0 }
            .sortedByDescending { it.bytes }

        // Only trust "not installed" once the package list has actually loaded.
        val installed = installedApps.versions.value
        val leftovers = if (installed.isEmpty()) emptyList() else obbRoot.listFiles().orEmpty()
            .filter { it.isDirectory && it.name !in installed }
            .map { LeftoverData(it.name, folderSize(it)) }
            .filter { it.bytes > 0 }
            .sortedByDescending { it.bytes }

        return StorageSnapshot(
            totalBytes = total,
            freeBytes = free,
            appSizes = sizes,
            downloads = downloads,
            leftovers = leftovers,
            exactSizes = exact && sizes.values.all { it.exact },
            leftoversLookedFor = installed.isNotEmpty(),
        )
    }

    private fun deviceSpace(): Pair<Long, Long> = try {
        val stats = context.getSystemService(StorageStatsManager::class.java)
        stats.getTotalBytes(StorageManager.UUID_DEFAULT) to stats.getFreeBytes(StorageManager.UUID_DEFAULT)
    } catch (e: Exception) {
        val fs = StatFs(Environment.getDataDirectory().path)
        fs.totalBytes to fs.availableBytes
    }

    private fun sizeOf(packageName: String, exact: Boolean, stats: StorageStatsManager, pm: PackageManager): AppSize {
        if (exact) {
            try {
                // The system's figure for the app already includes its Android/obb files.
                val s = stats.queryStatsForPackage(StorageManager.UUID_DEFAULT, packageName, Process.myUserHandle())
                return AppSize(appBytes = s.appBytes, dataBytes = s.dataBytes, obbBytes = 0, exact = true)
            } catch (e: Exception) {
                // Fall through to the estimate.
            }
        }
        val apkBytes = try {
            val info = pm.getApplicationInfo(packageName, 0)
            File(info.sourceDir).length() + info.splitSourceDirs.orEmpty().sumOf { File(it).length() }
        } catch (e: Exception) {
            0L
        }
        return AppSize(
            appBytes = apkBytes,
            dataBytes = 0,
            obbBytes = folderSize(obbInstaller.dirFor(packageName)),
            exact = false,
        )
    }

    private fun folderSize(dir: File): Long =
        runCatching { dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)

    /**
     * Bytes downloaded into a game's folder, leaving out the small note of which catalog entry it
     * belongs to, so a folder holding only that note is not listed as a download.
     */
    private fun downloadedBytes(dir: File): Long =
        folderSize(dir) - listOf(DownloadFolderRecord.FILE_NAME, DownloadFolderRecord.TEMP_NAME)
            .sumOf { File(dir, it).let { note -> if (note.isFile) note.length() else 0L } }
}
