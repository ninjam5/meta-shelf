package dev.questshelf.screenshots

import dev.questshelf.data.Catalog
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.install.InstalledApp
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.AvailableUpdate
import dev.questshelf.update.DiskFile
import dev.questshelf.update.InstallRecord
import dev.questshelf.update.NotOfferedUpdate
import dev.questshelf.update.RecordedFile
import dev.questshelf.update.UpdatesState
import dev.questshelf.update.availableUpdates
import dev.questshelf.update.gameDataRefusal
import dev.questshelf.update.needsApkStep
import dev.questshelf.update.differentPublisherText
import dev.questshelf.update.planUpdate

/**
 * A headset with four updates in different states, for the Updates page tests and screenshots:
 * - Starfall Racers: its 7.3 GB game data is unchanged and skipped; installed by QuestShelf.
 * - Echo Caverns: downloading; its renamed game data replaces the old file.
 * - Rhythm Forge: blocked, the downloaded file is from another publisher; installed by another app.
 * - Orbit Golf: app only; installed by another app.
 * Plans are worked out by the real planner from the files described here.
 */
object UpdatesWorld {
    private const val MB = 1024L * 1024
    private const val GB = 1024L * MB
    private const val HOST = "http://192.168.1.20:8080/games"

    private fun file(name: String, size: Long, sha: String? = null) = RemoteFile(url = "$HOST/$name", name = name, size = size, sha256 = sha)

    val starfall = Game(
        id = "starfall-racers", title = "Starfall Racers", packageName = "com.nebulaforge.starfall",
        versionCode = 151, versionName = "1.5.1", developer = "Nebula Forge",
        apks = listOf(file("starfall-1.5.1.apk", 1126 * MB)),
        obbs = listOf(file("main.140.com.nebulaforge.starfall.obb", 7838 * MB, sha = "a1")),
    )
    val echo = Game(
        id = "echo-caverns", title = "Echo Caverns", packageName = "com.deepwell.echocaverns",
        versionCode = 210, versionName = "2.1", developer = "Deepwell",
        apks = listOf(file("echo-caverns-2.1.apk", 389 * MB)),
        obbs = listOf(file("main.210.com.deepwell.echocaverns.obb", 3789 * MB, sha = "e2")),
    )
    val rhythm = Game(
        id = "rhythm-forge", title = "Rhythm Forge", packageName = "com.anvilbeat.rhythmforge",
        versionCode = 33, versionName = "3.3", developer = "Anvil Beat",
        apks = listOf(file("rhythm-forge-3.3.apk", 1229 * MB)),
    )
    val orbit = Game(
        id = "orbit-golf", title = "Orbit Golf", packageName = "com.tinyplanet.orbitgolf",
        versionCode = 11, versionName = "1.1", developer = "Tiny Planet",
        apks = listOf(file("orbit-golf-1.1.apk", 655 * MB)),
    )

    val games = listOf(starfall, echo, rhythm, orbit)

    /** Installed: version code and name. */
    private val installed = mapOf(
        starfall.packageName to (140L to "1.4"),
        echo.packageName to (200L to "2.0"),
        rhythm.packageName to (32L to "3.2"),
        orbit.packageName to (10L to "1.0"),
    )

    /** What each game's Android/obb folder holds, and what QuestShelf recorded. */
    private val folders = mapOf(
        starfall.packageName to listOf(DiskFile("main.140.com.nebulaforge.starfall.obb", 7838 * MB, 1)),
        echo.packageName to listOf(DiskFile("main.200.com.deepwell.echocaverns.obb", 3650 * MB, 1)),
    )
    private val records = mapOf(
        starfall.packageName to InstallRecord(
            starfall.packageName,
            140,
            placed = listOf(RecordedFile("main.140.com.nebulaforge.starfall.obb", 7838 * MB, "a1", 1)),
        ),
    )
    private val elsewhere = setOf(rhythm.packageName, orbit.packageName)

    val versions: Map<String, Long> = installed.mapValues { it.value.first }

    val apps: List<InstalledApp> = games.map { InstalledApp(it.packageName, it.title, installed.getValue(it.packageName).second, versions.getValue(it.packageName)) }

    fun items(only: List<Game> = games): List<AvailableUpdate> = availableUpdates(only, versions).map { game ->
        val (code, name) = installed.getValue(game.packageName)
        AvailableUpdate(
            game = game,
            installedVersionCode = code,
            installedVersionName = name,
            plan = planUpdate(game, code, records[game.packageName], folders[game.packageName].orEmpty()),
            installedByAnotherApp = game.packageName in elsewhere,
        )
    }

    val tasks: Map<String, GameTask> = mapOf(
        echo.id to GameTask(echo, TaskState.Downloading(doneBytes = 1650 * MB, totalBytes = (389 + 3789) * MB, bytesPerSecond = 38 * MB)),
        // As the job leaves it: the pre-install check blocked this exact entry.
        rhythm.id to GameTask(rhythm, TaskState.Failed(differentPublisherText(rhythm.title), blocked = true)),
    )

    /** Twenty minutes ago (and a few seconds, so a clock read a moment later still says 20). */
    fun checkedAt(): Long = System.currentTimeMillis() - 20 * 60_000 - 5_000

    fun services(
        only: List<Game> = games,
        tasks: Map<String, GameTask> = this.tasks,
        checking: Boolean = false,
    ): FakeServices = FakeServices(
        catalog = CatalogState(catalog = Catalog(name = "My games", games = games), sourceLabel = "$HOST/catalog.json"),
        versions = versions,
        apps = apps,
        tasks = tasks,
        updates = UpdatesState(items = items(only), checking = checking, lastCheckedAt = checkedAt()),
    )

    /**
     * A newer entry with game data and no app file, for a game another app installed: the job would
     * refuse it (dataOnlyRefusal), so it is not offered as an update.
     */
    val moon = Game(
        id = "moon-atlas", title = "Moon Atlas", packageName = "com.lunarforge.moonatlas",
        versionCode = 21, versionName = "2.1", developer = "Lunar Forge",
        obbs = listOf(file("main.21.com.lunarforge.moonatlas.obb", 2150 * MB)),
    )

    /** Orbit Golf has an update; Moon Atlas's newer entry is not offered ([moon]). Nothing is running. */
    fun notOfferedServices(): FakeServices {
        val all = listOf(orbit, moon)
        return FakeServices(
            catalog = CatalogState(catalog = Catalog(name = "My games", games = all), sourceLabel = "$HOST/catalog.json"),
            versions = mapOf(orbit.packageName to 10L, moon.packageName to 20L),
            apps = listOf(
                InstalledApp(orbit.packageName, orbit.title, "1.0", 10),
                InstalledApp(moon.packageName, moon.title, "2.0", 20),
            ),
            updates = UpdatesState(
                items = items(listOf(orbit)),
                lastCheckedAt = checkedAt(),
                // The same rule the update check uses (UpdateCenter): no record, and Android names no other installer.
                notOffered = listOfNotNull(
                    gameDataRefusal(moon, 20, needsApkStep(moon, 20), record = null, otherInstaller = false, installedUpdatedAt = null)
                        ?.let { NotOfferedUpdate(moon, it) },
                ),
            ),
        )
    }
}
