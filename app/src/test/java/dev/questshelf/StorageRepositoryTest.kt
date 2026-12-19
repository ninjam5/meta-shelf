package dev.questshelf

import kotlinx.coroutines.launch
import dev.questshelf.install.InstalledLedger
import android.app.Application
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.ObbInstaller
import dev.questshelf.storage.DownloadFolder
import dev.questshelf.storage.StorageRepository
import dev.questshelf.update.DownloadFolderRecord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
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
class StorageRepositoryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    /** temp/Android/obb, with a file next to it in temp/Android that must never be touched. */
    private val androidDir get() = File(temp.root, "Android")
    private val obbRoot get() = File(androidDir, "obb")
    private val sentinel get() = File(androidDir, "data/keep-me.txt")

    private fun leftover(packageName: String): File =
        File(obbRoot, "$packageName/main.1.$packageName.obb").apply {
            parentFile!!.mkdirs()
            writeText("game data")
        }

    /** Packages a QuestShelf job is working on right now. */
    private val inUse = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun repository(installed: Map<String, Long>, deletesFail: Boolean = false): StorageRepository {
        sentinel.parentFile!!.mkdirs()
        sentinel.writeText("other data")
        obbRoot.mkdirs()
        val inventory = object : AppInventory {
            override val versions: StateFlow<Map<String, Long>> = MutableStateFlow(installed)
            override val apps: StateFlow<List<InstalledApp>> = MutableStateFlow(emptyList())
            override val ledger: StateFlow<InstalledLedger> = MutableStateFlow(InstalledLedger())
            override fun refresh() = Unit
            override fun launch(packageName: String) = false
        }
        return StorageRepository(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            installedApps = inventory,
            obbInstaller = ObbInstaller(obbRoot = { obbRoot }),
            downloadRoot = { File(temp.root, "downloads") },
            gameJobs = { it in inUse },
            deleteTree = { dir -> if (deletesFail) false else dir.deleteRecursively() },
        )
    }

    // ---- J4: a measurement says whether it looked for leftover game data ----

    @Test
    fun aMeasurementSaysWhetherItLookedForLeftovers() {
        // A fresh list of only system apps: no app sizes, yet leftovers were looked for.
        val systemOnly = repository(installed = mapOf("android" to 34L))
        systemOnly.refresh()
        val looked = runBlocking { withTimeout(5_000) { systemOnly.snapshot.first { it != null } } }!!
        assertTrue(looked.appSizes.isEmpty())
        assertTrue(looked.leftoversLookedFor)

        // No installed list of this run: nobody looked, so an empty list of leftovers means nothing.
        val notLoaded = repository(installed = emptyMap())
        notLoaded.refresh()
        val notLooked = runBlocking { withTimeout(5_000) { notLoaded.snapshot.first { it != null } } }!!
        assertFalse(notLooked.leftoversLookedFor)
        assertTrue(notLooked.leftovers.isEmpty())
    }

    // ---- S5: a first install placing its data is not "leftover" before the next scan ----

    @Test
    fun refusesWhileAJobOfThatGameRunsOrJustFinished() {
        // Android installed it, its data is being placed, and no scan has listed it yet.
        val repo = repository(installed = mapOf("com.example.other" to 1L))
        val data = leftover("com.example.new")
        inUse += "com.example.new"

        val refusal = expectRefusal { repo.deleteLeftover("com.example.new") }

        assertTrue(data.isFile)
        assertTrue(refusal.message.orEmpty(), refusal.message.orEmpty().contains("nothing was deleted"))
        // Once the job is over and a scan shows the package gone, it is leftover again.
        inUse -= "com.example.new"
        runBlocking { repo.deleteLeftover("com.example.new") }
        assertFalse(data.parentFile!!.exists())
    }

    private fun expectRefusal(action: suspend () -> Unit): IOException {
        try {
            runBlocking { action() }
        } catch (e: IOException) {
            return e
        }
        fail("expected the delete to be refused")
        throw AssertionError()
    }

    @Test
    fun deletesLeftoverDataOfAnAppThatIsNotInstalled() {
        val repo = repository(installed = mapOf("com.example.installed" to 1L))
        val data = leftover("com.example.gone")
        runBlocking { repo.deleteLeftover("com.example.gone") }

        assertFalse(data.parentFile!!.exists())
        assertTrue(sentinel.isFile)
    }

    @Test
    fun neverDeletesOutsideTheObbFolder() {
        val repo = repository(installed = mapOf("com.example.installed" to 1L))
        for (name in listOf("..", ".", "", "../data", "com.example/..")) {
            expectRefusal { repo.deleteLeftover(name) }
            assertTrue("'$name' deleted files outside Android/obb", sentinel.isFile)
            assertTrue("'$name' deleted Android/obb itself", obbRoot.isDirectory)
        }
    }

    @Test
    fun refusesWhileTheInstalledAppListIsNotLoaded() {
        // An empty list means the package scan has not finished or failed: any game could be installed.
        val repo = repository(installed = emptyMap())
        val data = leftover("com.example.maybeinstalled")
        val refusal = expectRefusal { repo.deleteLeftover("com.example.maybeinstalled") }

        assertTrue(data.isFile)
        assertTrue(refusal.message.orEmpty(), refusal.message.orEmpty().contains("nothing was deleted"))
    }

    @Test
    fun reportsDataThatCouldNotBeDeleted() {
        val repo = repository(installed = mapOf("com.example.installed" to 1L), deletesFail = true)
        leftover("com.example.gone")
        val refusal = expectRefusal { repo.deleteLeftover("com.example.gone") }
        assertTrue(refusal.message.orEmpty(), refusal.message.orEmpty().contains("could not be deleted"))
    }

    @Test
    fun refusesDataOfAnInstalledApp() {
        val repo = repository(installed = mapOf("com.example.installed" to 1L))
        val data = leftover("com.example.installed")
        val refusal = expectRefusal { repo.deleteLeftover("com.example.installed") }

        assertTrue(data.isFile)
        assertTrue(refusal.message.orEmpty(), refusal.message.orEmpty().contains("installed"))
    }

    @Test
    fun theNoteOfWhichEntryAFolderBelongsToIsNotCountedAsADownload() {
        val downloads = File(temp.root, "downloads")
        File(downloads, "only-note/${DownloadFolderRecord.FILE_NAME}").apply { parentFile!!.mkdirs(); writeText("{}") }
        File(downloads, "real/${DownloadFolderRecord.FILE_NAME}").apply { parentFile!!.mkdirs(); writeText("{}") }
        File(downloads, "real/game.apk.part").writeText("12345")
        val repo = repository(installed = mapOf("com.example.x" to 1L))
        repo.refresh()
        val snapshot = runBlocking {
            withTimeout(5_000) { repo.snapshot.first { it != null } }
        }!!
        assertEquals(listOf(DownloadFolder("real", 5)), snapshot.downloads)
    }

    // ---- B16: a scan that publishes after the page measured is measured again ----

    @Test
    fun aScanThatArrivesLaterIsMeasuredWithoutBeingAsked() {
        val versions = MutableStateFlow<Map<String, Long>>(emptyMap())
        val apps = MutableStateFlow<List<InstalledApp>>(emptyList())
        val inventory = object : AppInventory {
            override val versions: StateFlow<Map<String, Long>> = versions
            override val apps: StateFlow<List<InstalledApp>> = apps
            override val ledger: StateFlow<InstalledLedger> = MutableStateFlow(InstalledLedger())
            override fun refresh() = Unit
            override fun launch(packageName: String) = false
        }
        obbRoot.mkdirs()
        val repo = StorageRepository(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            installedApps = inventory,
            obbInstaller = ObbInstaller(obbRoot = { obbRoot }),
            downloadRoot = { File(temp.root, "downloads") },
            gameJobs = { false },
        )
        repo.refresh()
        val first = runBlocking { withTimeout(5_000) { repo.snapshot.first { it != null } } }!!
        assertTrue(first.appSizes.isEmpty())

        // The first scan of this run publishes; nobody presses refresh.
        apps.value = listOf(InstalledApp("com.example.game", "Game", "1.0", 1))
        versions.value = mapOf("com.example.game" to 1L, "android" to 34L)
        val measured = runBlocking { withTimeout(5_000) { repo.snapshot.first { it?.appSizes?.containsKey("com.example.game") == true } } }
        assertTrue(measured!!.appSizes.containsKey("com.example.game"))
    }

    @Test
    fun measuringIsShownWhileItRuns() {
        val repo = repository(installed = mapOf("com.example.installed" to 1L))
        val seen = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val watcher = scope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { repo.measuringNow.collect { seen += it } }
        repo.refresh()
        runBlocking { withTimeout(5_000) { repo.snapshot.first { it != null } } }
        runBlocking { withTimeout(5_000) { repo.measuringNow.first { !it } } }
        watcher.cancel()
        assertTrue("$seen", seen.contains(true))
        assertFalse(repo.measuringNow.value)
    }
}
