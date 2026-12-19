package dev.questshelf.archive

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

class ArchiveStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val file get() = File(temp.root, "archive/archived.json")

    private fun record(pkg: String = "com.deepwell.echocaverns", finished: Boolean = true) = ArchivedApp(
        packageName = pkg,
        label = "Echo Caverns",
        versionCode = 42,
        versionName = "1.4.2",
        archivedAt = 1_766_000_000_000,
        freedBytes = 4_400_000_000,
        hasIcon = true,
        finished = finished,
        keptConfirmed = true,
        dataFolderBefore = Check.Yes,
        dataFolder = Check.Yes,
        obbRemoved = true,
    )

    @Test
    fun recordsSurviveARoundTrip() {
        val store = ArchiveStore(file)
        assertNull(store.load())
        store.put(record())
        store.put(record("com.tinyplanet.orbitgolf", finished = false))

        val again = ArchiveStore(file)
        assertNull(again.load())
        assertEquals(listOf(record(), record("com.tinyplanet.orbitgolf", finished = false)), again.records.value)
    }

    @Test
    fun putReplacesTheRecordOfTheSamePackage() {
        val store = ArchiveStore(file)
        store.put(record(finished = false))
        store.put(record(finished = true))
        assertEquals(listOf(record(finished = true)), store.records.value)
    }

    @Test
    fun removeDropsTheRecordAndItsIcon() {
        val store = ArchiveStore(file)
        store.put(record())
        val icon = store.iconFile("com.deepwell.echocaverns")!!.apply {
            parentFile!!.mkdirs()
            writeText("png")
        }
        store.remove("com.deepwell.echocaverns")
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
        assertFalse(icon.exists())

        val again = ArchiveStore(file)
        again.load()
        assertEquals(emptyList<ArchivedApp>(), again.records.value)
    }

    @Test
    fun aMissingFileIsAnEmptyList() {
        val store = ArchiveStore(file)
        assertNull(store.load())
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
    }

    @Test
    fun aCorruptFileIsReportedAndKeptAside() {
        file.parentFile!!.mkdirs()
        file.writeText("{\"apps\": [ {\"packageName\": ")
        val store = ArchiveStore(file)
        val problem = store.load()

        assertTrue(problem.orEmpty(), problem.orEmpty().contains("could not be read"))
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
        val aside = File(file.parentFile, "archived.json.unreadable")
        assertTrue("the unreadable file was not kept", aside.isFile)
        assertEquals("{\"apps\": [ {\"packageName\": ", aside.readText())

        // The store keeps working.
        store.put(record())
        val again = ArchiveStore(file)
        assertNull(again.load())
        assertEquals(listOf(record()), again.records.value)
    }

    @Test
    fun aSecondUnreadableFileDoesNotReplaceTheFirstCopy() {
        file.parentFile!!.mkdirs()
        file.writeText("first damage")
        ArchiveStore(file).load()
        file.writeText(withOneInvalidName)
        val second = ArchiveStore(file).load()
        file.writeText("third damage")
        val third = ArchiveStore(file).load()

        val copies = file.parentFile!!.listFiles()!!.filter { it.name.startsWith("archived.json.unreadable") }
        assertEquals(setOf("first damage", withOneInvalidName, "third damage"), copies.map { it.readText() }.toSet())
        assertEquals(3, copies.size)
        // Each message names the copy it made.
        val named = listOf(second, third).map { message -> copies.single { message.orEmpty().contains(it.name + ".") } }
        assertEquals(withOneInvalidName, named[0].readText())
        assertEquals("third damage", named[1].readText())
    }

    private val withOneInvalidName ="""{"version":1,"apps":[
        {"packageName":"com.ok.game","label":"Ok","versionCode":1,"archivedAt":1,"finished":true},
        {"packageName":"com.bad; rm -rf /sdcard","label":"Bad","versionCode":1,"archivedAt":1,"finished":true}
    ]}"""

    @Test
    fun aRecordWithAnInvalidPackageNameIsDropped() {
        file.parentFile!!.mkdirs()
        file.writeText(withOneInvalidName)
        val store = ArchiveStore(file)
        store.load()
        // The name never reaches a command, a path or the list.
        assertEquals(listOf("com.ok.game"), store.records.value.map { it.packageName })
        assertNull(store.iconFile("com.bad; rm -rf /sdcard"))
    }

    @Test
    fun aDroppedRecordIsReportedOnceAndTheFileIsKeptAside() {
        file.parentFile!!.mkdirs()
        file.writeText(withOneInvalidName)

        val problem = ArchiveStore(file).load()
        assertTrue(problem.orEmpty(), problem.orEmpty().contains("One archived game could not be read"))
        assertTrue(problem.orEmpty(), problem.orEmpty().contains("archived.json.unreadable"))
        val aside = File(file.parentFile, "archived.json.unreadable")
        assertEquals("the original was not kept", withOneInvalidName, aside.readText())

        // Told once: the next start reads a clean list and has nothing to say.
        val again = ArchiveStore(file)
        assertNull(again.load())
        assertEquals(listOf("com.ok.game"), again.records.value.map { it.packageName })
        assertFalse(file.readText().contains("com.bad"))
    }

    @Test
    fun severalDroppedRecordsAreCounted() {
        file.parentFile!!.mkdirs()
        file.writeText(
            """{"version":1,"apps":[
                {"packageName":"../evil","label":"A","versionCode":1,"archivedAt":1,"finished":true},
                {"packageName":"com.bad`id`","label":"B","versionCode":1,"archivedAt":1,"finished":true}
            ]}""",
        )
        val problem = ArchiveStore(file).load()
        assertTrue(problem.orEmpty(), problem.orEmpty().contains("2 archived games could not be read"))
    }

    @Test
    fun unknownFieldsFromANewerVersionAreIgnored() {
        file.parentFile!!.mkdirs()
        file.writeText("""{"version":2,"apps":[{"packageName":"com.ok.game","label":"Ok","versionCode":3,"archivedAt":5,"somethingNew":true}]}""")
        val store = ArchiveStore(file)
        assertNull(store.load())
        assertEquals(3L, store.records.value.single().versionCode)
    }

    @Test
    fun theWriteIsAtomic() {
        val store = ArchiveStore(file)
        store.put(record())
        // Only the finished file is left; the temporary name is moved over it.
        assertEquals(setOf("archived.json"), file.parentFile!!.list()!!.toSet())

        // A write that cannot finish leaves the old file whole and the list unchanged.
        val blocker = File(file.parentFile, "archived.json.tmp").apply { mkdirs() }
        try {
            store.put(record("com.tinyplanet.orbitgolf"))
            fail("a write that could not happen was not reported")
        } catch (e: IOException) {
            // Expected.
        }
        blocker.delete()
        assertEquals(listOf(record()), store.records.value)
        val again = ArchiveStore(file)
        assertNull(again.load())
        assertEquals(listOf(record()), again.records.value)
    }

    // ---- a file that cannot be read is never saved over: it holds the only names and icons ----

    /** Writes a file with two records, the way an earlier run would have; returns its text. */
    private fun twoSaved(): String {
        val store = ArchiveStore(file)
        store.load()
        store.put(record())
        store.put(record("com.tinyplanet.orbitgolf"))
        return file.readText()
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

    private fun packagesOnDisk() = ArchiveStore(file).let { it.load(); it.records.value.map { r -> r.packageName } }

    @Test
    fun aReadErrorNeverLeadsToTheFileBeingSavedOver() {
        val before = twoSaved()
        val store = ArchiveStore(file, read = failing(Int.MAX_VALUE))

        val problem = store.load()
        assertTrue(problem.orEmpty(), problem.orEmpty().contains("could not be read"))
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
        assertRefused("put") { store.put(record("com.new.game")) }

        assertEquals(before, file.readText())
        assertEquals(listOf("com.deepwell.echocaverns", "com.tinyplanet.orbitgolf"), packagesOnDisk())
        assertFalse("a read error is not a damaged file", File(file.parentFile, "archived.json.unreadable").exists())
    }

    @Test
    fun aReadErrorThatClearsIsReadAgainBeforeAChange() {
        twoSaved()
        val store = ArchiveStore(file, read = failing(1))
        store.load()

        store.put(record("com.new.game"))

        assertEquals(listOf("com.deepwell.echocaverns", "com.tinyplanet.orbitgolf", "com.new.game"), packagesOnDisk())
        assertEquals(3, store.records.value.size)
    }

    @Test
    fun aChangeBeforeTheFirstLoadKeepsTheRecordsOnDisk() {
        twoSaved()
        val store = ArchiveStore(file)

        store.put(record("com.new.game"))

        assertEquals(listOf("com.deepwell.echocaverns", "com.tinyplanet.orbitgolf", "com.new.game"), packagesOnDisk())
    }

    @Test
    fun aDamagedFileThatCannotBeSetAsideIsNeverSavedOver() {
        file.parentFile!!.mkdirs()
        file.writeText("{ damaged")
        // Every copy name is taken, so the damaged file cannot be moved aside.
        while (true) UnreadableCopies.nextFor(file)?.createNewFile() ?: break
        val store = ArchiveStore(file)

        assertTrue(store.load().orEmpty().contains("could not be read"))
        assertRefused("put") { store.put(record()) }

        assertEquals("{ damaged", file.readText())
    }

    // ---- a file with dropped records is never saved over unless its original was kept aside ----

    /** Takes every `.unreadable` copy name, so no copy of the file can be written. */
    private fun fillCopyNames() {
        file.parentFile!!.mkdirs()
        while (true) UnreadableCopies.nextFor(file)?.writeText("x") ?: break
    }

    private val lostAndOk = """{"version":1,"apps":[{"packageName":"bad name!","label":"Lost Game","versionCode":1,"archivedAt":1},""" +
        """{"packageName":"com.ok.app","label":"Ok","versionCode":1,"archivedAt":1,"finished":true}]}"""

    @Test
    fun anArchiveFileWithADroppedRecordIsNotSavedOverWithoutACopy() {
        fillCopyNames()
        file.writeText(lostAndOk)
        val store = ArchiveStore(file)

        val problem = store.load().orEmpty()
        assertTrue(problem, problem.contains("One archived game could not be read"))
        assertTrue(problem, problem.contains("No copy of the list could be kept"))
        // What could be read is still shown.
        assertEquals(listOf("com.ok.app"), store.records.value.map { it.packageName })
        assertRefused("put") { store.put(store.records.value.single().copy(label = "Ok again")) }
        assertRefused("remove") { store.remove("com.ok.app") }

        assertEquals("the original was saved over without a copy", lostAndOk, file.readText())
        val stillSomewhere = file.parentFile!!.listFiles()!!.any { it.isFile && it.readText().contains("Lost Game") }
        assertTrue("the dropped record was saved over without a copy", stillSomewhere)
        assertEquals(listOf("com.ok.app"), store.records.value.map { it.packageName })
    }

    @Test
    fun aDroppedRecordIsKeptAsideOnceACopyCanBeWrittenAndThenTheChangeGoesAhead() {
        fillCopyNames()
        file.writeText(lostAndOk)
        val store = ArchiveStore(file)
        store.load()
        assertRefused("put") { store.put(record()) }

        // Room for a copy again: the next change keeps the original first and says so, once.
        val freed = File(file.path + ".unreadable-7").apply { delete() }
        try {
            store.put(record())
            fail("the copy made by this change was not told")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("A copy of the list was kept as archived.json.unreadable-7."))
        }
        assertEquals(lostAndOk, freed.readText())
        store.put(record())

        assertEquals(listOf("com.ok.app", "com.deepwell.echocaverns"), packagesOnDisk())
    }

    @Test
    fun iconFilesOnlyForValidNames() {
        val store = ArchiveStore(file)
        assertEquals(File(file.parentFile, "icons/com.ok.game.png"), store.iconFile("com.ok.game"))
        assertNull(store.iconFile("../../evil"))
        assertNull(store.iconFile("com.ok/../../x"))
    }
}
