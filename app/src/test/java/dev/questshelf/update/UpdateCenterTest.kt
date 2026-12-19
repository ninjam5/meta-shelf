package dev.questshelf.update

import dev.questshelf.AppInventory
import dev.questshelf.CatalogStore
import dev.questshelf.data.Catalog
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.LedgerEntry
import dev.questshelf.install.LedgerSource
import dev.questshelf.install.ObbInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateCenterTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hour = 60 * 60 * 1000L
    private val now = 1_000 * hour

    private val pkg = "com.beat.game"
    private val obbName = "main.10.$pkg.obb"
    private val beat = Game(
        id = "beat", title = "Beat", packageName = pkg, versionCode = 11,
        apks = listOf(RemoteFile(url = "http://pc/beat.apk", name = "beat.apk", size = 100)),
        obbs = listOf(RemoteFile(url = "http://pc/$obbName", name = obbName, size = 5, sha256 = "aa")),
    )
    private val archived = Game(id = "puzzle", title = "Puzzle", packageName = "com.puzzle", versionCode = 40)
    private val unknownVersion = Game(id = "nover", title = "No version", packageName = "com.nover", versionCode = 0)

    private val catalogState = MutableStateFlow(
        CatalogState(catalog = Catalog(games = listOf(beat, archived, unknownVersion)), checkedAt = now - 4 * hour),
    )
    private var refreshes = 0

    private val catalog = object : CatalogStore {
        override val state: StateFlow<CatalogState> = catalogState
        override fun refresh() {
            refreshes++
        }
    }

    private var scans = 0

    /** A saved ledger from an earlier run: the Updates list is for display, so it may use it. */
    private val inventory = object : AppInventory {
        override val versions: StateFlow<Map<String, Long>> = MutableStateFlow(emptyMap())
        override val apps: StateFlow<List<InstalledApp>> = MutableStateFlow(emptyList())
        override val ledger: StateFlow<InstalledLedger> = MutableStateFlow(
            InstalledLedger(
                entries = listOf(
                    LedgerEntry(pkg, "Beat", 10, "1.0", null, 0, 0),
                    LedgerEntry("com.nover", "No version", 3, "", null, 0, 0),
                ),
                scannedAt = now - 30 * hour,
                source = LedgerSource.Saved,
            ),
        )
        override fun refresh() {
            scans++
        }
        override fun launch(packageName: String) = true
    }

    /** The installer Android names, by package; "com.android.shell" (a PC) for any other. */
    private val installers = mutableMapOf<String, String>()

    private val facts = object : PackageFacts {
        override fun readApk(apk: File): ApkFacts? = null
        override fun installed(packageName: String): InstalledFacts? = null
        override fun installerOf(packageName: String): String? = installers[packageName] ?: "com.android.shell"
        override fun isInstalled(packageName: String): Boolean? = true
    }

    private fun center(): UpdateCenter {
        val obbRoot = File(temp.root, "Android/obb")
        File(obbRoot, "$pkg/$obbName").apply { parentFile!!.mkdirs(); writeText("12345") }
        val records = InstallRecordStore(File(temp.root, "installed.json"), report = {})
        records.put(InstallRecord(pkg, 10, placed = listOf(RecordedFile(obbName, 5, "aa", File(obbRoot, "$pkg/$obbName").lastModified()))))
        return UpdateCenter(scope, catalog, inventory, records, ObbInstaller(obbRoot = { obbRoot }), facts, "dev.questshelf", clock = { now })
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun listsInstalledGamesWithANewerCatalogVersionAndWhatUpdatingTakes() {
        val center = center()
        val state = runBlocking { withTimeout(5_000) { center.state.first { it.items.isNotEmpty() } } }
        // Not the archived (not installed) title, not the one whose catalog gives no version.
        assertEquals(listOf("beat"), state.items.map { it.game.id })
        val item = state.items.single()
        assertEquals(10L, item.installedVersionCode)
        assertEquals("1.0", item.installedVersionName)
        assertEquals(listOf(obbName), item.plan.skipped.map { it.fileName })
        assertTrue("installed from a PC", item.installedByAnotherApp)
        assertEquals(now - 4 * hour, state.lastCheckedAt)
    }

    @Test
    fun gameDataWithoutAnAppFileIsNotOfferedForAGameQuestShelfDidNotInstall() {
        // "Beat" was installed by QuestShelf (its record says version 10, and Android names QuestShelf
        // as its installer); "No version" was not.
        installers[pkg] = "dev.questshelf"
        val beatData = beat.copy(id = "beat-data", apks = emptyList(), versionCode = 12)
        val otherData = Game(
            id = "other-data", title = "Other data", packageName = "com.nover", versionCode = 4,
            obbs = listOf(RemoteFile(url = "http://pc/main.4.com.nover.obb", name = "main.4.com.nover.obb", size = 5)),
        )
        catalogState.value = catalogState.value.copy(catalog = Catalog(games = listOf(beatData, otherData)))
        val center = center()

        val state = runBlocking { withTimeout(5_000) { center.state.first { it.items.isNotEmpty() } } }

        assertEquals(listOf("beat-data"), state.items.map { it.game.id })
        // The page can say why the other one is not offered.
        assertEquals(listOf("other-data"), state.notOffered.map { it.game.id })
        assertTrue(state.notOffered.single().reason.contains("has no record that it installed the Other data that is on the headset now"))
    }

    @Test
    fun gameDataWithoutAnAppFileIsNotOfferedWhenAndroidSaysAnotherAppInstalledTheGame() {
        // QuestShelf's record says it installed version 10, but Android names the store as the
        // installer: the game was installed again from there. The job would refuse the data.
        installers[pkg] = "com.oculus.store"
        val beatData = beat.copy(id = "beat-data", apks = emptyList(), versionCode = 12)
        catalogState.value = catalogState.value.copy(catalog = Catalog(games = listOf(beatData)))
        val center = center()

        val state = runBlocking { withTimeout(5_000) { center.state.first { it.notOffered.isNotEmpty() } } }

        assertTrue(state.items.isEmpty())
        assertEquals(listOf("beat-data"), state.notOffered.map { it.game.id })
        assertEquals(gameDataRefusal(beatData, 10, installsApk = false, record = InstallRecord(pkg, 10), otherInstaller = true, installedUpdatedAt = null), state.notOffered.single().reason)
    }

    @Test
    fun checkNowLoadsTheCatalogAndScansTheInstalledApps() {
        center().checkNow()
        assertEquals(1, refreshes)
        assertEquals(1, scans)
    }

    @Test
    fun theCatalogIsCheckedAgainOnlyWhenTheLastCheckIsOlderThanThreeHours() {
        val center = center()
        center.refreshIfDue()
        assertEquals(1, refreshes)
        catalogState.value = catalogState.value.copy(checkedAt = now - hour)
        center.refreshIfDue()
        assertEquals(1, refreshes)
        catalogState.value = catalogState.value.copy(checkedAt = null, loading = true)
        center.refreshIfDue()
        assertFalse(refreshes > 1)
    }
}
