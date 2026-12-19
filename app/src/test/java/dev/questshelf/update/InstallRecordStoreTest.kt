package dev.questshelf.update

import dev.questshelf.util.UnreadableCopies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class InstallRecordStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val reports = mutableListOf<String>()

    private fun file() = File(temp.root, "updates/installed.json")

    private fun store() = InstallRecordStore(file(), report = { reports += it })

    private val record = InstallRecord(
        packageName = "com.beat.game",
        versionCode = 10,
        placed = listOf(RecordedFile("main.10.com.beat.game.obb", 5000, "ab12", modifiedAt = 1234)),
        checked = listOf(RecordedFile("extra.bin", 9, "cd34", modifiedAt = 99)),
    )

    @Test
    fun aMissingFileIsAnEmptyListWithoutAMessage() {
        assertTrue(store().all().isEmpty())
        assertTrue(reports.isEmpty())
    }

    @Test
    fun recordsSurviveARestart() {
        store().put(record)
        val again = store()
        assertEquals(record, again.find("com.beat.game"))
        assertEquals(mapOf("com.beat.game" to record), again.records.value)
        assertTrue(reports.isEmpty())
        assertFalse("the temporary file is left behind", File(file().path + ".tmp").exists())
    }

    @Test
    fun updateChangesOrCreatesARecord() {
        val store = store()
        store.update("com.new.game") { it.copy(checked = listOf(RecordedFile("a.obb", 1, "ff"))) }
        assertEquals(InstallRecord("com.new.game", 0, emptyList(), listOf(RecordedFile("a.obb", 1, "ff"))), store.find("com.new.game"))
        store.update("com.new.game") { it.copy(versionCode = 3) }
        assertEquals(3L, store().find("com.new.game")!!.versionCode)
    }

    @Test
    fun removeForgetsARecord() {
        store().put(record)
        store().remove("com.beat.game")
        assertNull(store().find("com.beat.game"))
    }

    @Test
    fun aCorruptFileIsSetAsideAndReportedOnce() {
        file().apply { parentFile!!.mkdirs(); writeText("{ this is not json") }
        val store = store()
        assertTrue(store.all().isEmpty())
        store.find("x.y")
        assertEquals(1, reports.size)
        assertTrue(reports[0], reports[0].contains("could not be read"))
        assertTrue(File(file().path + ".unreadable").isFile)
        // The next start finds no broken file and says nothing.
        reports.clear()
        assertTrue(store().all().isEmpty())
        assertTrue(reports.isEmpty())
    }

    @Test
    fun aSecondUnreadableFileDoesNotReplaceTheFirstCopy() {
        val damaged = listOf(
            "{ first damage",
            """{"records": [{"packageName": "com.beat.game"}, {"packageName": "../../data"}]}""",
            "{ third damage",
        )
        for (text in damaged) {
            file().apply { parentFile!!.mkdirs(); writeText(text) }
            store().all()
        }

        val copies = file().parentFile!!.listFiles()!!.filter { it.name.startsWith("installed.json.unreadable") }
        assertEquals(damaged.toSet(), copies.map { it.readText() }.toSet())
        assertEquals(3, reports.size)
        // Each message names its own copy.
        reports.zip(damaged).forEach { (message, text) ->
            assertEquals(message, text, copies.single { message.contains(it.name + ".") }.readText())
        }
    }

    @Test
    fun recordsWithAHostilePackageNameAreDroppedAndReportedOnce() {
        file().apply {
            parentFile!!.mkdirs()
            writeText(
                """{"records": [
                    {"packageName": "com.beat.game", "versionCode": 10},
                    {"packageName": "../../data", "versionCode": 1},
                    {"packageName": "com.x; rm -rf /", "versionCode": 1}
                ]}""",
            )
        }
        assertEquals(setOf("com.beat.game"), store().all().keys)
        assertEquals(1, reports.size)
        assertTrue(File(file().path + ".unreadable").isFile)
        reports.clear()
        assertEquals(setOf("com.beat.game"), store().all().keys)
        assertTrue("reported again", reports.isEmpty())
    }

    @Test
    fun aHostilePackageNameIsNeverSaved() {
        try {
            store().put(InstallRecord("../evil"))
            fail("saved")
        } catch (e: IOException) {
            // Expected.
        }
        assertTrue(store().all().isEmpty())
    }

    @Test
    fun uninstalledPackagesLoseTheirRecordOnlyWhenAndroidConfirms() {
        val store = store()
        store.put(record)
        store.put(InstallRecord("com.still.there", versionCode = 2))
        store.put(InstallRecord("com.unknown.state", versionCode = 2))
        store.put(InstallRecord("com.only.checked", versionCode = 0, checked = listOf(RecordedFile("a", 1, "ff"))))
        val answers = mapOf("com.beat.game" to false, "com.unknown.state" to null, "com.only.checked" to false)

        // An empty list means "not loaded yet": nothing is dropped.
        store.forgetUninstalled(emptyMap()) { answers[it] }
        assertEquals(4, store.all().size)

        store.forgetUninstalled(mapOf("com.still.there" to 2L)) { answers[it] }
        assertNull("uninstalled", store.find("com.beat.game"))
        assertTrue("installed", store.find("com.still.there") != null)
        assertTrue("Android could not tell", store.find("com.unknown.state") != null)
        assertTrue("never installed by QuestShelf, only checked", store.find("com.only.checked") != null)
    }

    // ---- a file that cannot be read is never saved over ----

    private val other = InstallRecord("com.other.game", versionCode = 3)

    /** Writes a file with two records, the way an earlier run would have. */
    private fun twoSaved(): String {
        store().put(record)
        store().put(other)
        return file().readText()
    }

    /** A reader that fails [times] times, then reads normally. */
    private fun failing(times: Int): (File) -> String {
        var left = times
        return { f -> if (left-- > 0) throw IOException("I/O error") else f.readText() }
    }

    private fun assertRefused(what: String, change: () -> Unit) {
        try {
            change()
            fail("$what saved over a file that could not be read")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("could not be read"))
        }
    }

    @Test
    fun aReadErrorNeverLeadsToTheFileBeingSavedOverWithFewerRecords() {
        val before = twoSaved()
        val store = InstallRecordStore(file(), report = { reports += it }, read = failing(Int.MAX_VALUE))

        assertTrue(store.all().isEmpty())
        assertNull(store.find("com.beat.game"))
        assertRefused("put") { store.put(InstallRecord("com.new.game", 1)) }
        assertRefused("update") { store.update("com.new.game") { it.copy(versionCode = 2) } }

        assertEquals(before, file().readText())
        assertEquals(setOf("com.beat.game", "com.other.game"), store().all().keys)
        assertEquals("told once, not at every look", 1, reports.size)
        assertFalse("a read error is not a damaged file", File(file().path + ".unreadable").exists())
    }

    @Test
    fun aReadErrorThatClearsIsReadAgainBeforeAChange() {
        twoSaved()
        val store = InstallRecordStore(file(), report = { reports += it }, read = failing(1))

        assertTrue(store.all().isEmpty())
        store.put(InstallRecord("com.new.game", 1))

        assertEquals(setOf("com.beat.game", "com.other.game", "com.new.game"), store().all().keys)
        assertEquals(record, store.find("com.beat.game"))
    }

    @Test
    fun aDamagedFileThatCannotBeSetAsideIsNeverSavedOver() {
        file().apply { parentFile!!.mkdirs(); writeText("{ damaged") }
        // Every copy name is taken, so the damaged file cannot be moved aside.
        while (true) UnreadableCopies.nextFor(file())?.createNewFile() ?: break
        val store = store()

        assertTrue(store.all().isEmpty())
        assertRefused("put") { store.put(InstallRecord("com.new.game", 1)) }

        assertEquals("{ damaged", file().readText())
        assertEquals(1, reports.size)
    }

    // ---- a file with dropped records is never saved over unless its original was kept aside ----

    /** Takes every `.unreadable` copy name, so no copy of the file can be written. */
    private fun fillCopyNames() {
        file().parentFile!!.mkdirs()
        while (true) UnreadableCopies.nextFor(file())?.writeText("x") ?: break
    }

    private val withADroppedRecord =
        """{"version":1,"records":[{"packageName":"bad name!","versionCode":7},{"packageName":"com.ok.app","versionCode":1}]}"""

    @Test
    fun anInstallRecordFileWithADroppedRecordIsNotSavedOverWithoutACopy() {
        fillCopyNames()
        file().writeText(withADroppedRecord)
        val store = store()

        // What could be read is still there to read.
        assertEquals(setOf("com.ok.app"), store.all().keys)
        assertRefused("put") { store.put(InstallRecord("com.other.app", versionCode = 2)) }
        assertRefused("remove") { store.remove("com.ok.app") }
        assertRefused("forgetUninstalled") { store.forgetUninstalled(mapOf("com.something.else" to 1L)) { false } }

        assertEquals("the original was saved over without a copy", withADroppedRecord, file().readText())
        val stillSomewhere = file().parentFile!!.listFiles()!!.any { it.isFile && it.readText().contains("bad name!") }
        assertTrue("the dropped record was saved over without a copy", stillSomewhere)
        assertEquals("told once, not at every look: $reports", 1, reports.size)
        assertTrue(reports[0], reports[0].contains("No copy of the list could be kept"))
    }

    @Test
    fun aDroppedRecordIsKeptAsideOnceACopyCanBeWrittenAndThenTheChangeGoesAhead() {
        fillCopyNames()
        file().writeText(withADroppedRecord)
        val store = store()
        assertRefused("put") { store.put(InstallRecord("com.other.app", versionCode = 2)) }

        // Room for a copy again (for example space was freed): the next change keeps the original first.
        val freed = File(file().path + ".unreadable-500").apply { delete() }
        store.put(InstallRecord("com.other.app", versionCode = 2))

        assertEquals(withADroppedRecord, freed.readText())
        assertEquals(setOf("com.ok.app", "com.other.app"), store().all().keys)
        assertEquals(reports.toString(), 2, reports.size)
        assertTrue(reports[1], reports[1].contains("A copy of the list was kept as installed.json.unreadable-500."))
    }

    // ---- forgetting uninstalled packages never removes a record written meanwhile ----

    @Test
    fun aRecordSavedWhileForgetUninstalledAsksAndroidIsNotWiped() {
        val store = store()
        val pkg = "com.ok.app"
        store.put(InstallRecord(pkg, versionCode = 5))
        val fresh = InstallRecord(pkg, versionCode = 0, placed = listOf(RecordedFile("main.6.$pkg.obb", 10, null, 1)))
        store.forgetUninstalled(mapOf("com.something.else" to 1L)) { _ ->
            // Meanwhile a job places game data for a reinstall and records it.
            store.put(fresh)
            false
        }
        assertEquals(fresh, store.find(pkg))
        assertEquals(fresh, store().find(pkg))
    }

    @Test
    fun aRecordRewrittenWithTheSameContentWhileAndroidIsAskedIsNotWiped() {
        val store = store()
        val pkg = "com.ok.app"
        val looked = InstallRecord(pkg, versionCode = 5)
        store.put(looked)
        store.forgetUninstalled(mapOf("com.something.else" to 1L)) { _ ->
            // Written after the question: it is not the record that was looked at, even if it reads the same.
            store.put(looked.copy())
            false
        }
        assertEquals(looked, store().find(pkg))
    }

    @Test
    fun forgetUninstalledDoesNotHoldTheStoreWhileAndroidIsAsked() {
        val store = store()
        store.put(InstallRecord("com.gone.app", versionCode = 5))
        val asked = CountDownLatch(1)
        val written = CountDownLatch(1)
        val writer = Thread {
            asked.await()
            store.put(InstallRecord("com.other.app", versionCode = 1))
            written.countDown()
        }.apply { start() }
        store.forgetUninstalled(mapOf("com.something.else" to 1L)) { _ ->
            asked.countDown()
            // Another thread can save while Android is being asked.
            assertTrue("the store was held while Android was asked", written.await(5, TimeUnit.SECONDS))
            false
        }
        writer.join()
        assertNull("an unchanged record of a confirmed-gone package is forgotten", store.find("com.gone.app"))
        assertEquals(setOf("com.other.app"), store().all().keys)
    }
}
