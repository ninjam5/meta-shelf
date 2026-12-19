package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [resolveAbandoned]: what happens to game data placed for an update that was abandoned. */
class PendingGameDataTest {

    private val pkg = "com.beat.game"
    private val main10 = "main.10.$pkg.obb"
    private val main11 = "main.11.$pkg.obb"

    private fun entry(version: Long, vararg obbs: String) = DownloadFolderRecord.recordFor(
        Game(
            id = "beat", title = "Beat", packageName = pkg, versionCode = version,
            apks = listOf(RemoteFile(url = "http://pc/beat-$version.apk", name = "beat.apk", size = 100)),
            obbs = obbs.map { RemoteFile(url = "http://pc/$it", name = it, size = 5) },
        ),
    )

    private val v11 = entry(11, main11, "levels.pak")
    private val v12 = entry(12, "main.12.$pkg.obb")

    private fun file(name: String, size: Long = 5, modified: Long = 70) = RecordedFile(name, size, "aa", modified)
    private fun disk(name: String, size: Long = 5, modified: Long = 70) = DiskFile(name, size, modified)

    /** Version 10 is installed with its own data; version 11's update placed main.11 and stopped. */
    private val record = InstallRecord(
        packageName = pkg,
        versionCode = 10,
        placed = listOf(file(main10, modified = 10)),
        checked = listOf(file("shared.pak", modified = 11)),
        pending = listOf(PendingUpdate(v11, "beat", installedVersion = 10, files = listOf(file(main11)))),
    )
    private val folder = listOf(disk(main10, modified = 10), disk("shared.pak", modified = 11), disk(main11))

    private val all: (PendingUpdate) -> Boolean = { true }

    private fun resolve(
        record: InstallRecord = this.record,
        installed: InstalledNow = InstalledNow.Version(10),
        fresh: Boolean = true,
        disk: List<DiskFile> = folder,
        abandoned: (PendingUpdate) -> Boolean = all,
        // Version 10 was installed long before the update's files were written (time 70).
        updatedAt: Long? = 5,
    ) = resolveAbandoned(record, abandoned, installed, fresh, disk, updatedAt)

    // ---- S3: the same version code does not prove the update never went in ----

    @Test
    fun theSameVersionInstalledAfterTheFilesWereWrittenKeepsThemAsTheInstalledGames() {
        // The accepted APK had the installed version code (an unreadable APK, a catalog that said 11).
        for (installedAt in listOf(70L, 71L, 10_000L)) {
            val outcome = resolve(updatedAt = installedAt)
            assertEquals("installed at $installedAt", emptyList<String>(), outcome.delete)
            val after = outcome.applyTo(record, emptyList())
            assertEquals(setOf(main10, main11), after.placed.map { it.name }.toSet())
            assertEquals(emptyList<PendingUpdate>(), after.pending)
        }
    }

    @Test
    fun theSameVersionWithoutATimeFromAndroidDecidesNothing() {
        val outcome = resolve(updatedAt = null)
        assertEquals(emptyList<String>(), outcome.delete)
        assertEquals(record.pending, outcome.kept)
        assertEquals(record, outcome.applyTo(record, emptyList()))
    }

    @Test
    fun theTimeOfTheEarliestFileCounts() {
        // Two files, written at 70 and 90; an install at 80 came after the first one was written.
        val two = record.copy(pending = listOf(PendingUpdate(v11, "beat", 10, listOf(file(main11), file("levels.pak", modified = 90)))))
        val disk = folder + disk("levels.pak", modified = 90)
        assertEquals(emptyList<String>(), resolve(record = two, disk = disk, updatedAt = 80).delete)
        assertEquals(setOf(main11, "levels.pak"), resolve(record = two, disk = disk, updatedAt = 69).delete.toSet())
    }

    @Test
    fun aGameThatIsNotInstalledLosesTheFilesWhateverTheTime() {
        assertEquals(listOf(main11), resolve(installed = InstalledNow.NotInstalled, updatedAt = null).delete)
        assertEquals(listOf(main11), resolve(installed = InstalledNow.NotInstalled, updatedAt = 10_000).delete)
    }

    @Test
    fun theUpdateNeverWentInSoItsFilesAreDeletedAndNothingElse() {
        val outcome = resolve()
        assertEquals(listOf(main11), outcome.delete)
        val after = outcome.applyTo(record, notDeleted = emptyList())
        assertEquals(emptyList<PendingUpdate>(), after.pending)
        assertEquals(record.placed, after.placed)
        assertEquals(record.checked, after.checked)
    }

    @Test
    fun aGameThatIsNotInstalledAnyMoreLosesTheFilesToo() {
        assertEquals(listOf(main11), resolve(installed = InstalledNow.NotInstalled).delete)
    }

    @Test
    fun theInstalledGamesOwnDataIsNeverDeleted() {
        // A broken or hostile record lists the installed version's files as pending as well.
        val tangled = record.copy(
            pending = listOf(
                PendingUpdate(v11, "beat", 10, listOf(file(main10, modified = 10), file("shared.pak", modified = 11), file(main11))),
            ),
        )
        val outcome = resolve(record = tangled)
        assertEquals(listOf(main11), outcome.delete)
        // Case does not hide them either.
        val shouted = tangled.copy(pending = listOf(PendingUpdate(v11, "beat", 10, listOf(file(main10.uppercase(), modified = 10)))))
        val folderShouted = folder + disk(main10.uppercase(), modified = 10)
        assertEquals(emptyList<String>(), resolve(record = shouted, disk = folderShouted).delete)
    }

    @Test
    fun aFileThatChangedSinceItWasPlacedIsNotDeleted() {
        assertEquals("other size", emptyList<String>(), resolve(disk = listOf(disk(main10, modified = 10), disk(main11, size = 6))).delete)
        assertEquals("other time", emptyList<String>(), resolve(disk = listOf(disk(main10, modified = 10), disk(main11, modified = 71))).delete)
        // A record without a modified time cannot prove it is the same file.
        val noTime = record.copy(pending = listOf(PendingUpdate(v11, "beat", 10, listOf(file(main11, modified = 0)))))
        assertEquals(emptyList<String>(), resolve(record = noTime, disk = listOf(disk(main11, modified = 0))).delete)
        // Gone already: nothing to do, and no longer tracked.
        val gone = resolve(disk = listOf(disk(main10, modified = 10)))
        assertEquals(emptyList<String>(), gone.delete)
        assertEquals(emptyList<PendingUpdate>(), gone.applyTo(record, emptyList()).pending)
    }

    @Test
    fun hostileNamesAreNeverDeleted() {
        val names = listOf("../$main10", "sub/file.obb", "..", ".", "", "a\\b")
        val hostile = record.copy(pending = listOf(PendingUpdate(v11, "beat", 10, names.map { file(it) })))
        val outcome = resolve(record = hostile, disk = names.map { disk(it) })
        assertEquals(emptyList<String>(), outcome.delete)
    }

    @Test
    fun withoutAFreshScanNothingIsDeleted() {
        // Android, asked about the one package, says version 10: not enough to delete on.
        val outcome = resolve(fresh = false)
        assertEquals(emptyList<String>(), outcome.delete)
        assertEquals(record.pending, outcome.kept)
        assertEquals(record, outcome.applyTo(record, emptyList()))
        // Nothing known at all: the same.
        val unknown = resolve(installed = InstalledNow.Unknown)
        assertEquals(emptyList<String>(), unknown.delete)
        assertEquals(record, unknown.applyTo(record, emptyList()))
    }

    @Test
    fun ifTheInstalledVersionChangedTheFilesAreAdoptedNotDeleted() {
        for (fresh in listOf(true, false)) {
            val outcome = resolve(installed = InstalledNow.Version(11), fresh = fresh)
            assertEquals(emptyList<String>(), outcome.delete)
            val after = outcome.applyTo(record, emptyList())
            assertEquals(setOf(main10, main11), after.placed.map { it.name }.toSet())
            assertEquals(emptyList<PendingUpdate>(), after.pending)
        }
    }

    @Test
    fun onlyTheAbandonedEntryIsResolved() {
        val two = record.copy(
            pending = record.pending + PendingUpdate(v12, "beat", 10, listOf(file("main.12.$pkg.obb"))),
        )
        val outcome = resolve(record = two, disk = folder + disk("main.12.$pkg.obb"), abandoned = { it.entry == v11 })
        assertEquals(listOf(main11), outcome.delete)
        assertEquals(listOf(v12), outcome.applyTo(two, emptyList()).pending.map { it.entry })
        // A name another, live, update placed is not deleted for the abandoned one.
        val shared = two.copy(pending = listOf(record.pending.single(), PendingUpdate(v12, "beat", 10, listOf(file(main11)))))
        assertEquals(emptyList<String>(), resolve(record = shared, abandoned = { it.entry == v11 }).delete)
    }

    @Test
    fun aFileThatCouldNotBeDeletedStaysPendingForALaterTry() {
        val outcome = resolve()
        val after = outcome.applyTo(record, notDeleted = listOf(main11))
        assertEquals(1, after.pending.size)
        assertEquals(listOf(main11), after.pending.single().files.map { it.name })
        assertEquals(v11, after.pending.single().entry)
        assertTrue(after.placed.none { it.name == main11 })
    }

    @Test
    fun theCurrentRecordIsWhatIsChanged() {
        // Saved between deciding and writing (another file checked): kept.
        val outcome = resolve()
        val current = record.copy(checked = record.checked + file("new.pak"))
        val after = outcome.applyTo(current, emptyList())
        assertEquals(current.checked, after.checked)
        assertEquals(emptyList<PendingUpdate>(), after.pending)
    }
}
