package dev.questshelf

import android.app.Application
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.ApkInstaller
import dev.questshelf.install.InstalledApps
import dev.questshelf.install.InstalledLedgerStore
import dev.questshelf.install.ObbInstaller
import dev.questshelf.tasks.GameTaskManager
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.ApkFacts
import dev.questshelf.update.DownloadFolderRecord
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.InstalledFacts
import dev.questshelf.update.PackageFacts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GameTaskManagerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val app = RuntimeEnvironment.getApplication()
    private val obbRoot get() = File(temp.root, "Android/obb")

    /** When true, deleting a folder fails the way it does when a file cannot be removed. */
    @Volatile
    private var deletesFail = false

    // Built on first use, after the temporary folder exists.
    private val manager by lazy {
        GameTaskManager(
        context = app,
        scope = scope,
        downloader = FileDownloader(OkHttpClient()),
        apkInstaller = ApkInstaller(app),
        obbInstaller = ObbInstaller(obbRoot = { obbRoot }),
        installedApps = InstalledApps(app, scope, InstalledLedgerStore(File(temp.root, "ledger.json"), report = {}), NoticeBoard()),
        isAppInForeground = { false },
        headersFor = { emptyMap() },
        notices = NoticeBoard(),
        installRecords = InstallRecordStore(File(temp.root, "records/installed.json"), report = {}),
        packageFacts = NoPackageFacts,
        deleteTree = { dir -> if (deletesFail) false else dir.deleteRecursively() },
        )
    }

    /** Nothing is installed and no APK can be read; these tests never get that far. */
    private object NoPackageFacts : PackageFacts {
        override fun readApk(apk: File): ApkFacts? = null
        override fun installed(packageName: String): InstalledFacts? = null
        override fun installerOf(packageName: String): String? = null
        override fun isInstalled(packageName: String): Boolean? = false
    }

    @After
    fun tearDown() = scope.cancel()

    /** A file next to the download root, which no delete may ever reach. */
    private fun sentinel(): File =
        File(manager.downloadRoot.parentFile, "keep-me.txt").apply {
            parentFile!!.mkdirs()
            writeText("other data")
        }

    private fun folder(name: String): File =
        File(manager.downloadRoot, name).apply {
            mkdirs()
            File(this, "file.apk.part").writeText("partial")
        }

    @Test
    fun deletesADownloadFolder() {
        val dir = folder("some-game")
        runBlocking { manager.deleteDownloadFolder("some-game") }
        assertFalse(dir.exists())
    }

    @Test
    fun neverDeletesOutsideTheDownloadRoot() {
        val keep = sentinel()
        val other = folder("another-game")
        for (name in listOf("..", ".", "", " ", "../keep-me.txt", "another-game/..")) {
            try {
                runBlocking { manager.deleteDownloadFolder(name) }
                fail("'$name' was accepted")
            } catch (e: IOException) {
                // Expected: refused.
            }
            assertTrue("'$name' deleted a file outside the download root", keep.isFile)
            assertTrue("'$name' deleted another game's folder", other.isDirectory)
        }
    }

    @Test
    fun reportsAFolderThatCouldNotBeDeleted() {
        folder("stuck-game")
        deletesFail = true
        try {
            runBlocking { manager.deleteDownloadFolder("stuck-game") }
            fail("a failed delete was not reported")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("could not be deleted"))
        }
    }

    @Test
    fun aDataOnlyEntryWhoseFilesAreInPlaceIsReadyToFinish() {
        // Only an OBB, and it is already in Android/obb: nothing is left to download.
        val obb = RemoteFile(url = "http://h/main.1.com.example.data.obb", name = "main.1.com.example.data.obb", size = 4)
        val game = Game(id = "data-pack", title = "Data pack", packageName = "com.example.data", obbs = listOf(obb))
        File(obbRoot, "com.example.data/${obb.name}").apply { parentFile!!.mkdirs(); writeText("data") }
        File(manager.downloadRoot, game.safeId).mkdirs()

        manager.restore(listOf(game))
        val state = runBlocking {
            withTimeout(5_000) { manager.tasks.first { it.containsKey(game.id) } }[game.id]!!.state
        }
        assertEquals(TaskState.ReadyToInstall(), state)
    }

    @Test
    fun aFolderLeftFromAnOlderVersionIsNeverRestoredAsReady() {
        // Version 1 was downloaded completely; the catalog now lists version 2 under the same file name.
        val old = RemoteFile(url = "http://h/v1/game.apk", name = "game.apk", size = 3)
        val v1 = Game(id = "stale", title = "Stale Game", packageName = "com.example.stale", versionCode = 1, apks = listOf(old))
        val v2 = v1.copy(versionCode = 2, apks = listOf(RemoteFile(url = "http://h/v2/game.apk", name = "game.apk", size = 3)))
        val dir = File(manager.downloadRoot, v1.safeId).apply { mkdirs() }
        File(dir, "game.apk").writeText("old")

        runBlocking { manager.restore(listOf(v2)).join() }
        // The restore has run: it must neither offer the old file nor keep it.
        val state = manager.tasks.value[v2.id]?.state
        assertTrue("the old version's file was offered as $state", state !is TaskState.ReadyToInstall)
        assertFalse("the old version's file was kept", File(dir, "game.apk").exists())
    }

    @Test
    fun gameDataOfTheRightSizeButUnknownContentIsNotTakenAsInPlace() {
        // The catalog gives a checksum; a file of the same name and size is there, but nobody checked it.
        val obb = RemoteFile(
            url = "http://h/main.2.com.example.data.obb",
            name = "main.2.com.example.data.obb",
            size = 4,
            sha256 = "0000000000000000000000000000000000000000000000000000000000000000",
        )
        val game = Game(id = "data-pack", title = "Data pack", packageName = "com.example.data", obbs = listOf(obb))
        File(obbRoot, "com.example.data/${obb.name}").apply { parentFile!!.mkdirs(); writeText("old!") }
        File(manager.downloadRoot, game.safeId).mkdirs()

        runBlocking { manager.restore(listOf(game)).join() }
        val state = manager.tasks.value[game.id]?.state
        assertTrue("unchecked game data counted as in place: $state", state !is TaskState.ReadyToInstall)
    }

    @Test
    fun cancelReportsFilesThatCouldNotBeDeleted() {
        val apk = RemoteFile(url = "http://h/stuck.apk", name = "stuck.apk", size = 100)
        val game = Game(id = "stuck", title = "Stuck Game", packageName = "com.example.stuck", apks = listOf(apk))
        File(manager.downloadRoot, "${game.safeId}/stuck.apk.part").apply {
            parentFile!!.mkdirs()
            writeText("partial")
        }
        // A folder this version of the app started: it records which entry it belongs to.
        File(manager.downloadRoot, "${game.safeId}/${DownloadFolderRecord.FILE_NAME}")
            .writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(game)))
        manager.restore(listOf(game))
        runBlocking { withTimeout(5_000) { manager.tasks.first { it.containsKey(game.id) } } }

        deletesFail = true
        manager.cancel(game.id)
        val state = runBlocking {
            withTimeout(5_000) { manager.tasks.first { it[game.id]?.state !is TaskState.Paused } }
        }[game.id]?.state
        assertTrue("state was $state", state is TaskState.Failed && state.message.startsWith("Could not delete"))
    }

    // ---- B20, B21: what a restored download says ----

    @Test
    fun aDownloadFoundAfterARestartSaysItWasInterruptedAndCountsGameDataToCheckApart() {
        // The APK (10 bytes) is half downloaded; the game data (4 bytes) is already on the headset, unchecked.
        val apk = RemoteFile(url = "http://h/game.apk", name = "game.apk", size = 10)
        val obb = RemoteFile(
            url = "http://h/main.1.com.example.half.obb",
            name = "main.1.com.example.half.obb",
            size = 4,
            sha256 = "0000000000000000000000000000000000000000000000000000000000000000",
        )
        val game = Game(id = "half", title = "Half Game", packageName = "com.example.half", apks = listOf(apk), obbs = listOf(obb))
        File(obbRoot, "com.example.half/${obb.name}").apply { parentFile!!.mkdirs(); writeText("data") }
        File(manager.downloadRoot, "${game.safeId}/game.apk.part").apply { parentFile!!.mkdirs(); writeText("half!") }
        File(manager.downloadRoot, "${game.safeId}/${DownloadFolderRecord.FILE_NAME}")
            .writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(game)))

        manager.restore(listOf(game))
        val state = runBlocking { withTimeout(5_000) { manager.tasks.first { it.containsKey(game.id) } } }[game.id]!!.state

        // Nobody pressed Pause; and the total is what is left to download, not the data to check.
        assertEquals(TaskState.Paused(doneBytes = 5, totalBytes = 10, toCheckBytes = 4, byUser = false), state)
    }

    @Test
    fun pauseIsShownAtOnceAndEndsPausedByTheUser() {
        // A server that has been asked for the file and has not answered yet: the download is under way.
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.countDown()
                release.await(30, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(503)
            }
        }
        server.start()
        try {
            val apk = RemoteFile(url = server.url("/slow.apk").toString(), name = "slow.apk", size = 100)
            val game = Game(id = "slow", title = "Slow Game", packageName = "com.example.slow", apks = listOf(apk))
            File(manager.downloadRoot, "${game.safeId}/slow.apk.part").apply { parentFile!!.mkdirs(); writeText("partial") }
            File(manager.downloadRoot, "${game.safeId}/${DownloadFolderRecord.FILE_NAME}")
                .writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(game)))
            runBlocking { manager.restore(listOf(game)).join() }

            manager.start(game)
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            manager.pause(game.id)
            // Shown at once, before the job has stopped.
            assertTrue(manager.tasks.value[game.id]!!.stopping)
            val state = runBlocking { withTimeout(5_000) { manager.tasks.first { it[game.id]?.state?.isBusy == false } } }[game.id]!!
            assertTrue("${state.state}", state.state is TaskState.Paused && (state.state as TaskState.Paused).byUser)
            assertFalse(state.stopping)
        } finally {
            release.countDown()
            server.shutdown()
        }
    }
}
