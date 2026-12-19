package dev.questshelf.update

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
}
