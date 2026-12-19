package dev.questshelf

import android.app.Application
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.ObbInstaller
import dev.questshelf.storage.StorageRepository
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

    private fun repository(installed: Map<String, Long>, deletesFail: Boolean = false): StorageRepository {
        sentinel.parentFile!!.mkdirs()
        sentinel.writeText("other data")
        obbRoot.mkdirs()
        val inventory = object : AppInventory {
            override val versions: StateFlow<Map<String, Long>> = MutableStateFlow(installed)
            override val apps: StateFlow<List<InstalledApp>> = MutableStateFlow(emptyList())
            override fun launch(packageName: String) = false
        }
        return StorageRepository(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            installedApps = inventory,
            obbInstaller = ObbInstaller(obbRoot = { obbRoot }),
            downloadRoot = { File(temp.root, "downloads") },
            deleteTree = { dir -> if (deletesFail) false else dir.deleteRecursively() },
        )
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
}
