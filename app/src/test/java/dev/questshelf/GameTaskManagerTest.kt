package dev.questshelf

import android.app.Application
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.ApkInstaller
import dev.questshelf.install.InstalledApps
import dev.questshelf.install.ObbInstaller
import dev.questshelf.tasks.GameTaskManager
import dev.questshelf.tasks.TaskState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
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

    private val manager = GameTaskManager(
        context = app,
        scope = scope,
        downloader = FileDownloader(OkHttpClient()),
        apkInstaller = ApkInstaller(app),
        obbInstaller = ObbInstaller(obbRoot = { obbRoot }),
        installedApps = InstalledApps(app, scope),
        isAppInForeground = { false },
        headersFor = { emptyMap() },
        notices = NoticeBoard(),
        deleteTree = { dir -> if (deletesFail) false else dir.deleteRecursively() },
    )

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
        assertEquals(TaskState.ReadyToInstall, state)
    }

    @Test
    fun cancelReportsFilesThatCouldNotBeDeleted() {
        val apk = RemoteFile(url = "http://h/stuck.apk", name = "stuck.apk", size = 100)
        val game = Game(id = "stuck", title = "Stuck Game", packageName = "com.example.stuck", apks = listOf(apk))
        File(manager.downloadRoot, "${game.safeId}/stuck.apk.part").apply {
            parentFile!!.mkdirs()
            writeText("partial")
        }
        manager.restore(listOf(game))
        runBlocking { withTimeout(5_000) { manager.tasks.first { it.containsKey(game.id) } } }

        deletesFail = true
        manager.cancel(game.id)
        val state = runBlocking {
            withTimeout(5_000) { manager.tasks.first { it[game.id]?.state !is TaskState.Paused } }
        }[game.id]?.state
        assertTrue("state was $state", state is TaskState.Failed && state.message.startsWith("Could not delete"))
    }
}
