package dev.questshelf

import android.app.Application
import dev.questshelf.install.InstalledApps
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.InstalledLedgerStore
import dev.questshelf.install.LedgerEntry
import dev.questshelf.install.LedgerSource
import dev.questshelf.install.ObbInstaller
import dev.questshelf.install.ScanResult
import dev.questshelf.install.ScannedApp
import dev.questshelf.storage.StorageRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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

/**
 * The ledger of installed apps and the rule that only a fresh scan of this run may be used for
 * decisions. The package manager is replaced by [scanner]; PC tests only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InstalledAppsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notices = NoticeBoard()

    @Volatile
    private var now = 1_000L

    /** What the next scan answers; throws to fail. */
    @Volatile
    private var answer: () -> ScanResult = { scanOf("com.a" to 1L) }

    /** When set, scans wait for it to open. */
    @Volatile
    private var gate: CountDownLatch? = null

    private val ledgerFile get() = File(temp.root, "installed/ledger.json")
    private fun store() = InstalledLedgerStore(ledgerFile, report = notices::show)

    private fun scanOf(vararg apps: Pair<String, Long>) = ScanResult(
        all = mapOf("android" to 34L) + apps,
        userApps = apps.map { (pkg, v) -> ScannedApp(pkg, pkg.substringAfterLast('.').uppercase(), v, "v$v", null) },
    )

    private fun inventory() = InstalledApps(
        context = app,
        scope = scope,
        store = store(),
        notices = notices,
        clock = { now },
        scanner = {
            gate?.await(10, TimeUnit.SECONDS)
            answer()
        },
        listenForChanges = false,
    )

    private fun saved(vararg entries: LedgerEntry, at: Long = 500) = store().save(entries.toList(), at)

    private fun entry(pkg: String, version: Long) = LedgerEntry(pkg, pkg.uppercase(), version, "v$version", null, 10, 10)

    private fun InstalledApps.settled(source: LedgerSource): InstalledLedger = runBlocking {
        withTimeout(5_000) { ledger.first { it.source == source && !it.scanning } }
    }

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun theFirstLaunchScansAndCreatesTheLedger() {
        val apps = inventory()
        val ledger = apps.settled(LedgerSource.Fresh)
        assertEquals(listOf("com.a"), ledger.entries.map { it.packageName })
        assertEquals(1_000L, ledger.scannedAt)
        assertEquals(mapOf("android" to 34L, "com.a" to 1L), apps.versions.value)
        assertEquals(listOf("com.a") to 1_000L, store().load().let { (e, at) -> e.map { it.packageName } to at })
    }

    @Test
    fun theSavedListIsShownAtOnceButNotUsedForDecisions() {
        saved(entry("com.saved", 3))
        gate = CountDownLatch(1)
        val apps = inventory()
        val shown = runBlocking { withTimeout(5_000) { apps.ledger.first { it.source == LedgerSource.Saved } } }
        assertEquals(listOf("com.saved"), shown.entries.map { it.packageName })
        assertEquals(500L, shown.scannedAt)
        assertTrue("a saved list is not a scan of this run", apps.versions.value.isEmpty())
        assertTrue(apps.apps.value.isEmpty())

        answer = { scanOf("com.saved" to 4L, "com.new" to 1L) }
        gate!!.countDown()
        val fresh = apps.settled(LedgerSource.Fresh)
        val saved = fresh.entries.first { it.packageName == "com.saved" }
        assertEquals(4L, saved.versionCode)
        assertEquals("first seen is kept from the saved list", 10L, saved.firstSeenAt)
        assertEquals(1_000L, saved.versionChangedAt)
        assertEquals(4L, apps.versions.value["com.saved"])
    }

    @Test
    fun aFailedScanNeverShrinksTheLedgerAndStopsDecisions() {
        saved(entry("com.one", 1), entry("com.two", 2))
        answer = { throw IllegalStateException("package service is not answering") }
        val apps = inventory()
        val ledger = apps.settled(LedgerSource.ScanFailed)
        assertEquals(listOf("com.one", "com.two"), ledger.entries.map { it.packageName })
        assertEquals(500L, ledger.scannedAt)
        assertTrue(ledger.error.orEmpty().contains("not answering"))
        assertTrue(apps.versions.value.isEmpty())
        assertEquals("the saved file is untouched", 2, store().load().first.size)
        val messages = notices.pending.value.map { it.message }
        assertEquals(1, messages.size)
        assertTrue(messages.single(), messages.single().contains("nothing is deleted or installed"))
        // A second failure does not repeat the message.
        runBlocking { apps.refreshNow() }
        assertEquals(1, notices.pending.value.size)
    }

    @Test
    fun aNewFailureAfterAScanWorkedAgainIsToldAgain() {
        answer = { throw IllegalStateException("first trouble") }
        val apps = inventory()
        apps.settled(LedgerSource.ScanFailed)
        assertEquals(1, notices.pending.value.size)

        answer = { scanOf("com.a" to 1L) }
        runBlocking { apps.refreshNow() }
        assertEquals(LedgerSource.Fresh, apps.ledger.value.source)

        answer = { throw IllegalStateException("second trouble") }
        runBlocking { apps.refreshNow() }
        runBlocking { apps.refreshNow() }

        val messages = notices.pending.value.map { it.message }
        assertEquals(messages.toString(), 2, messages.size)
        assertTrue(messages[1], messages[1].contains("second trouble"))
    }

    @Test
    fun anEmptyAnswerFromAndroidIsAFailedScanNotAnEmptyHeadset() {
        saved(entry("com.one", 1))
        answer = { ScanResult(emptyMap(), emptyList()) }
        val ledger = inventory().settled(LedgerSource.ScanFailed)
        assertEquals(listOf("com.one"), ledger.entries.map { it.packageName })
    }

    @Test
    fun aFailureAfterAGoodScanWithdrawsTheListFromDecisions() {
        val apps = inventory()
        apps.settled(LedgerSource.Fresh)
        assertTrue(apps.versions.value.isNotEmpty())
        answer = { throw IOException("gone") }
        runBlocking { apps.refreshNow() }
        assertEquals(LedgerSource.ScanFailed, apps.ledger.value.source)
        assertEquals(listOf("com.a"), apps.ledger.value.entries.map { it.packageName })
        assertTrue(apps.versions.value.isEmpty())
        assertTrue(apps.apps.value.isEmpty())
    }

    @Test
    fun aRescanRecordsAddedUpdatedAndRemovedApps() {
        val apps = inventory()
        apps.settled(LedgerSource.Fresh)
        now = 2_000
        answer = { scanOf("com.a" to 2L, "com.b" to 1L) }
        runBlocking { apps.refreshNow() }
        val entries = apps.ledger.value.entries.associateBy { it.packageName }
        assertEquals(2_000L, entries.getValue("com.a").versionChangedAt)
        assertEquals(1_000L, entries.getValue("com.a").firstSeenAt)
        assertEquals(2_000L, entries.getValue("com.b").firstSeenAt)
        now = 3_000
        answer = { scanOf("com.b" to 1L) }
        runBlocking { apps.refreshNow() }
        assertEquals(listOf("com.b"), apps.ledger.value.entries.map { it.packageName })
        assertEquals(listOf("com.b") to 3_000L, store().load().let { (e, at) -> e.map { it.packageName } to at })
    }

    // ---- a stale ledger never makes game data deletable ----

    private val obbRoot get() = File(temp.root, "Android/obb")

    private fun storage(inventory: InstalledApps) = StorageRepository(
        context = app,
        scope = scope,
        installedApps = inventory,
        obbInstaller = ObbInstaller(obbRoot = { obbRoot }),
        downloadRoot = { File(temp.root, "downloads") },
        gameJobs = { false },
    )

    @Test
    fun aStaleLedgerThatSaysAPackageIsGoneDoesNotMakeItsGameDataDeletable() {
        // The saved list no longer has com.game, but the game is installed: only a scan would tell.
        saved(entry("com.other", 1))
        val data = File(obbRoot, "com.game/main.1.com.game.obb").apply { parentFile!!.mkdirs(); writeText("data") }
        gate = CountDownLatch(1)
        answer = { scanOf("com.game" to 1L) }
        val apps = inventory()
        runBlocking { withTimeout(5_000) { apps.ledger.first { it.source == LedgerSource.Saved } } }
        val repo = storage(apps)

        repo.refresh()
        val snapshot = runBlocking { withTimeout(5_000) { repo.snapshot.first { it != null } } }!!
        assertTrue("leftovers listed from a saved list: ${snapshot.leftovers}", snapshot.leftovers.isEmpty())
        try {
            runBlocking { repo.deleteLeftover("com.game") }
            fail("game data was deleted on the word of a saved list")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("nothing was deleted"))
        }
        assertTrue(data.isFile)
        gate!!.countDown()
    }

    @Test
    fun aFailedScanDoesNotMakeGameDataDeletableEither() {
        saved(entry("com.other", 1))
        val data = File(obbRoot, "com.game/main.1.com.game.obb").apply { parentFile!!.mkdirs(); writeText("data") }
        answer = { throw IOException("no answer") }
        val apps = inventory()
        apps.settled(LedgerSource.ScanFailed)
        try {
            runBlocking { storage(apps).deleteLeftover("com.game") }
            fail("game data was deleted after a failed scan")
        } catch (e: IOException) {
            // Expected.
        }
        assertTrue(data.isFile)
    }

    @Test
    fun aFreshScanThatDoesNotListThePackageAllowsTheDelete() {
        val data = File(obbRoot, "com.game/main.1.com.game.obb").apply { parentFile!!.mkdirs(); writeText("data") }
        answer = { scanOf("com.other" to 1L) }
        val apps = inventory()
        apps.settled(LedgerSource.Fresh)
        runBlocking { storage(apps).deleteLeftover("com.game") }
        assertTrue(!data.exists())
    }

    // ---- B27: one scan ending does not hide another that still runs ----

    @Test
    fun theListSaysScanningUntilTheLastScanEnds() {
        val slow = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val apps = InstalledApps(
            context = app,
            scope = scope,
            store = store(),
            notices = notices,
            clock = { now },
            scanner = {
                // The first scan (at start) is slow; the next one is quick.
                if (calls.incrementAndGet() == 1) slow.await(10, TimeUnit.SECONDS)
                scanOf("com.a" to 1L)
            },
            listenForChanges = false,
        )
        // Wait until the slow scan has started.
        runBlocking { withTimeout(5_000) { while (calls.get() < 1) kotlinx.coroutines.delay(10) } }
        runBlocking { apps.refreshNow() }

        val ledger = apps.ledger.value
        assertEquals(LedgerSource.Fresh, ledger.source)
        assertTrue("the slow scan still runs, so the list is still being scanned", ledger.scanning)

        slow.countDown()
        runBlocking { withTimeout(5_000) { apps.ledger.first { !it.scanning } } }
    }
}
