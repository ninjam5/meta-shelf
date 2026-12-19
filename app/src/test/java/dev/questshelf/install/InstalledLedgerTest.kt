package dev.questshelf.install

import dev.questshelf.util.UnreadableCopies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneOffset

class InstalledLedgerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun scanned(pkg: String, version: Long, label: String = pkg, installer: String? = "dev.questshelf") =
        ScannedApp(pkg, label, version, "v$version", installer)

    private fun entry(pkg: String, version: Long, first: Long = 100, changed: Long = 100, label: String = pkg) =
        LedgerEntry(pkg, label, version, "v$version", "dev.questshelf", first, changed)

    // ---- acting on a row of the list on screen ----

    @Test
    fun actionsOnTheListWaitForAScanOfThisRunAndSayWhy() {
        val rows = listOf(entry("com.a", 1))
        assertNull(listNotCheckedProblem(InstalledLedger(rows, 5, LedgerSource.Fresh), "archive A"))
        assertNull("a rescan of a fresh list is no reason to wait", listNotCheckedProblem(InstalledLedger(rows, 5, LedgerSource.Fresh, scanning = true), "archive A"))

        for (source in listOf(LedgerSource.Saved, LedgerSource.None)) {
            val text = listNotCheckedProblem(InstalledLedger(rows, 5, source, scanning = true), "archive Echo Caverns")!!
            assertTrue(text, text.contains("still checking which apps are installed"))
            assertTrue(text, text.contains("cannot archive Echo Caverns yet"))
            assertFalse(text, text.contains("can only archive"))
        }

        val failed = listNotCheckedProblem(InstalledLedger(rows, 5, LedgerSource.ScanFailed, error = "no answer"), "uninstall these apps")!!
        assertTrue(failed, failed.contains("could not check which apps are installed (no answer)"))
        assertTrue(failed, failed.contains("will not uninstall these apps"))
        assertTrue(failed, failed.contains("refresh button at the top of the Storage page"))

        val noReason = listNotCheckedProblem(InstalledLedger(rows, 5, LedgerSource.ScanFailed), "archive A")!!
        assertTrue(noReason, noReason.contains("(unknown reason)"))
    }

    // ---- scan versus ledger ----

    @Test
    fun theFirstScanAddsEverythingSeenNow() {
        val change = mergeScan(emptyList(), listOf(scanned("com.b", 1, "Bravo"), scanned("com.a", 2, "Alpha")), now = 500)
        assertEquals(listOf("com.b", "com.a"), change.added)
        assertEquals(listOf("Alpha", "Bravo"), change.entries.map { it.label })
        assertTrue(change.entries.all { it.firstSeenAt == 500L && it.versionChangedAt == 500L })
        assertTrue(change.updated.isEmpty() && change.removed.isEmpty())
    }

    @Test
    fun aNewVersionIsRecordedWithTheTimeAndTheFirstSightingIsKept() {
        val change = mergeScan(listOf(entry("com.a", 1)), listOf(scanned("com.a", 2)), now = 900)
        assertEquals(listOf("com.a"), change.updated)
        val e = change.entries.single()
        assertEquals(2L, e.versionCode)
        assertEquals("v2", e.versionName)
        assertEquals(100L, e.firstSeenAt)
        assertEquals(900L, e.versionChangedAt)
    }

    @Test
    fun anUnchangedAppKeepsItsTimesButTakesTheNewNameAndInstaller() {
        val change = mergeScan(
            listOf(entry("com.a", 1, label = "Old name")),
            listOf(scanned("com.a", 1, label = "New name", installer = null)),
            now = 900,
        )
        assertTrue(change.added.isEmpty() && change.updated.isEmpty() && change.removed.isEmpty())
        val e = change.entries.single()
        assertEquals("New name", e.label)
        assertNull(e.installer)
        assertEquals(100L, e.versionChangedAt)
    }

    @Test
    fun anAppThatIsGoneIsRemoved() {
        val change = mergeScan(listOf(entry("com.a", 1), entry("com.gone", 3)), listOf(scanned("com.a", 1)), now = 900)
        assertEquals(listOf("com.gone"), change.removed)
        assertEquals(listOf("com.a"), change.entries.map { it.packageName })
    }

    // ---- what decisions may rest on ----

    private val scan = ScanResult(mapOf("com.a" to 1L, "android" to 34L), listOf(scanned("com.a", 1)))

    @Test
    fun onlyAFreshScanOfThisRunMayBeUsedForDecisions() {
        assertSame(scan, installedForDecisions(LedgerSource.Fresh, scan))
        for (source in listOf(LedgerSource.None, LedgerSource.Saved, LedgerSource.ScanFailed)) {
            assertNull("$source", installedForDecisions(source, scan))
        }
        assertNull(installedForDecisions(LedgerSource.Fresh, null))
    }

    // ---- when to scan again ----

    @Test
    fun aRefreshIsDueAfterThreeHoursAndNotWhileOneRuns() {
        val hour = 3_600_000L
        val now = 50 * hour
        assertFalse(refreshDue(now - hour, now, running = false))
        assertTrue(refreshDue(now - 3 * hour - 1, now, running = false))
        assertTrue(refreshDue(null, now, running = false))
        assertFalse(refreshDue(null, now, running = true))
    }

    // ---- the line on screen ----

    private val zone = ZoneOffset.UTC
    private val now = LocalDateTime.of(2026, 12, 19, 15, 30).toInstant(zone).toEpochMilli()

    @Test
    fun theScanLineSaysWhereTheListComesFrom() {
        val earlier = LocalDateTime.of(2026, 12, 18, 21, 0).toInstant(zone).toEpochMilli()
        assertEquals(
            ScanStatus("Looking for installed apps…", false),
            scanStatus(InstalledLedger(), now, zone),
        )
        assertEquals(
            ScanStatus("Installed apps: the saved list from 18 Dec 2026 at 21:00, scanning again…", false),
            scanStatus(InstalledLedger(scannedAt = earlier, source = LedgerSource.Saved), now, zone),
        )
        assertEquals(
            ScanStatus("Installed apps scanned 5 min ago", false),
            scanStatus(InstalledLedger(scannedAt = now - 5 * 60_000, source = LedgerSource.Fresh), now, zone),
        )
        val failed = scanStatus(InstalledLedger(scannedAt = earlier, source = LedgerSource.ScanFailed, error = "boom"), now, zone)
        assertTrue(failed.isProblem)
        assertTrue(failed.text, failed.text.contains("Could not scan"))
        assertTrue(failed.text, failed.text.contains("boom"))
        assertTrue(failed.text, failed.text.contains("from 18 Dec 2026 at 21:00"))
        assertTrue(failed.text, failed.text.contains("nothing is deleted or installed based on it"))
    }

    // ---- the store ----

    private val reports = mutableListOf<String>()
    private fun file() = File(temp.root, "installed/ledger.json")
    private fun store() = InstalledLedgerStore(file(), report = { reports += it })

    @Test
    fun aMissingFileIsAnEmptyLedger() {
        assertEquals(emptyList<LedgerEntry>() to null, store().load())
        assertTrue(reports.isEmpty())
    }

    @Test
    fun theLedgerSurvivesARestart() {
        val entries = listOf(entry("com.a", 1), entry("com.b", 2))
        store().save(entries, 777)
        assertEquals(entries to 777L, store().load())
        assertFalse(File(file().path + ".tmp").exists())
        assertTrue(reports.isEmpty())
    }

    @Test
    fun aCorruptFileIsSetAsideAndReportedOnce() {
        file().apply { parentFile!!.mkdirs(); writeText("[[[ not a ledger") }
        assertEquals(emptyList<LedgerEntry>() to null, store().load())
        assertEquals(1, reports.size)
        assertTrue(File(file().path + ".unreadable").isFile)
        reports.clear()
        store().load()
        assertTrue(reports.isEmpty())
    }

    @Test
    fun aSecondUnreadableFileDoesNotReplaceTheFirstCopy() {
        val damaged = listOf(
            "[[[ first damage",
            """{"entries": [{"packageName": "../../x", "label": "X", "versionCode": 1, "firstSeenAt": 1, "versionChangedAt": 1}]}""",
            "[[[ third damage",
        )
        for (text in damaged) {
            file().apply { parentFile!!.mkdirs(); writeText(text) }
            store().load()
        }

        val copies = file().parentFile!!.listFiles()!!.filter { it.name.startsWith("ledger.json.unreadable") }
        assertEquals(damaged.toSet(), copies.map { it.readText() }.toSet())
        assertEquals(3, reports.size)
        reports.zip(damaged).forEach { (message, text) ->
            assertEquals(message, text, copies.single { message.contains(it.name + ".") }.readText())
        }
    }

    @Test
    fun entriesWithHostilePackageNamesAreDroppedAndReportedOnce() {
        file().apply {
            parentFile!!.mkdirs()
            writeText(
                """{"scannedAt": 5, "entries": [
                    {"packageName": "com.a", "label": "A", "versionCode": 1, "firstSeenAt": 1, "versionChangedAt": 1},
                    {"packageName": "../../x", "label": "X", "versionCode": 1, "firstSeenAt": 1, "versionChangedAt": 1}
                ]}""",
            )
        }
        assertEquals(listOf("com.a"), store().load().first.map { it.packageName })
        assertEquals(1, reports.size)
        reports.clear()
        assertEquals(listOf("com.a") to 5L, store().load().let { (e, at) -> e.map { it.packageName } to at })
        assertTrue(reports.isEmpty())
    }

    @Test
    fun aLedgerThatCouldNotBeReadIsKeptAsACopyBeforeANewOneIsSaved() {
        val old = listOf(entry("com.a", 1, first = 10), entry("com.b", 2, first = 20))
        store().save(old, 777)
        val before = file().readText()
        val store = InstalledLedgerStore(file(), report = { reports += it }, read = { throw IOException("I/O error") })

        assertEquals(emptyList<LedgerEntry>() to null, store.load())
        assertEquals(1, reports.size)
        // The scan that follows saves what it found; the list it could not read is not lost.
        store.save(listOf(entry("com.a", 1, first = 900)), 900)

        assertEquals(listOf(entry("com.a", 1, first = 900)) to 900L, store().load())
        val copy = File(file().path + ".unreadable")
        assertEquals(before, copy.readText())
    }

    @Test
    fun aDamagedLedgerThatCannotBeSetAsideIsNeverSavedOver() {
        file().apply { parentFile!!.mkdirs(); writeText("[[[ damaged") }
        // Every copy name is taken, so the damaged file cannot be moved aside.
        while (true) UnreadableCopies.nextFor(file())?.createNewFile() ?: break
        val store = store()
        store.load()

        try {
            store.save(listOf(entry("com.a", 1)), 900)
            fail("saved over a file that could not be read or kept")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("could not be read"))
        }
        assertEquals("[[[ damaged", file().readText())
    }

    private val withADroppedEntry = """{"scannedAt": 5, "entries": [
        {"packageName": "com.a", "label": "A", "versionCode": 1, "firstSeenAt": 1, "versionChangedAt": 1},
        {"packageName": "bad name!", "label": "Lost", "versionCode": 1, "firstSeenAt": 1, "versionChangedAt": 1}
    ]}"""

    @Test
    fun aLedgerWithADroppedEntryIsNotSavedOverWithoutACopy() {
        file().parentFile!!.mkdirs()
        while (true) UnreadableCopies.nextFor(file())?.writeText("x") ?: break
        file().writeText(withADroppedEntry)
        val store = store()

        assertEquals(listOf("com.a"), store.load().first.map { it.packageName })
        assertEquals(1, reports.size)
        assertTrue(reports[0], reports[0].contains("No copy of the list could be kept"))
        try {
            store.save(listOf(entry("com.a", 1, first = 900)), 900)
            fail("saved over a list with a dropped entry without a copy")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("not replaced"))
        }
        assertEquals(withADroppedEntry, file().readText())

        // Room for a copy again: the next save keeps the original first.
        val freed = File(file().path + ".unreadable-3").apply { delete() }
        store.save(listOf(entry("com.a", 1, first = 900)), 900)
        assertEquals(withADroppedEntry, freed.readText())
        assertEquals(listOf(entry("com.a", 1, first = 900)) to 900L, store().load())
    }

    @Test
    fun aSaveThatKeepsFailingIsThrownOncePerStreak() {
        file().apply { parentFile!!.mkdirs(); writeText("[[[ damaged") }
        while (true) UnreadableCopies.nextFor(file())?.createNewFile() ?: break
        val store = store()
        store.load()
        val saves = { store.save(listOf(entry("com.a", 1)), 900) }

        // The first failure is thrown (the caller tells the user); the same failure at every later scan is not.
        val first = runCatching(saves).exceptionOrNull()
        assertTrue("the first failure was not thrown", first is IOException)
        repeat(3) { assertNull("a repeated failure was thrown again", runCatching(saves).exceptionOrNull()) }
        assertEquals("nothing was saved over the damaged file", "[[[ damaged", file().readText())

        // A save that works ends the streak.
        File(file().path + ".unreadable-9").delete()
        saves()
        assertEquals(listOf(entry("com.a", 1)) to 900L, store().load())

        // A new failure is a new streak, thrown again, once.
        val blocker = File(file().path + ".tmp").apply { mkdirs() }
        assertTrue(runCatching(saves).exceptionOrNull() is IOException)
        assertNull(runCatching(saves).exceptionOrNull())
        blocker.delete()
        assertEquals(listOf(entry("com.a", 1)) to 900L, store().load())
    }
}
