package dev.questshelf.archive

import dev.questshelf.data.Game
import dev.questshelf.util.formatDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ArchiveTextTest {

    private val record = ArchivedApp(
        packageName = "com.deepwell.echocaverns",
        label = "Echo Caverns",
        versionCode = 42,
        archivedAt = 1_766_102_400_000, // 19 Dec 2025, 00:00 UTC
        freedBytes = 4L * 1024 * 1024 * 1024,
        finished = true,
        keptConfirmed = true,
        dataFolderBefore = Check.Yes,
        dataFolder = Check.Yes,
        obbRemoved = true,
    )

    @Test
    fun datesAreShortAndPlain() {
        assertEquals("19 Dec 2025", formatDate(1_766_102_400_000, ZoneOffset.UTC))
        assertEquals("1 Jan 1970", formatDate(0, ZoneOffset.UTC))
    }

    @Test
    fun theSummarySaysWhenAndHowMuch() {
        assertEquals("Archived 19 Dec 2025  ·  freed about 4.0 GB", archivedSummary(record, ZoneOffset.UTC))
        assertEquals("Archived 19 Dec 2025", archivedSummary(record.copy(freedBytes = 0), ZoneOffset.UTC))
    }

    @Test
    fun aCleanArchiveHasNoNotes() {
        assertEquals(emptyList<String>(), archivedNotes(record))
        // No data folder before and none after is normal: many games keep saves inside the app.
        assertEquals(emptyList<String>(), archivedNotes(record.copy(dataFolderBefore = Check.No, dataFolder = Check.No)))
        assertEquals(emptyList<String>(), archivedNotes(record.copy(dataFolderBefore = Check.No, dataFolder = Check.Unknown)))
    }

    @Test
    fun checksThatWereNotPositiveAreNoted() {
        assertEquals(
            listOf("QuestShelf could not confirm that its saves were kept."),
            archivedNotes(record.copy(keptConfirmed = false)),
        )
        val gone = archivedNotes(record.copy(dataFolderBefore = Check.Yes, dataFolder = Check.No)).single()
        assertTrue(gone, gone.contains("Android/data folder was gone"))
        val unknown = archivedNotes(record.copy(dataFolder = Check.Unknown)).single()
        assertTrue(unknown, unknown.contains("could not check"))
    }

    @Test
    fun dataAndroidStillHoldsIsTheOnlyNoteThatMattersThen() {
        val notes = archivedNotes(record.copy(internalDataRemains = true, keptConfirmed = false))
        assertEquals(1, notes.size)
        assertTrue(notes.single(), notes.single().contains("Android still holds some of its data"))
    }

    private fun game(versionCode: Long, id: String = "echo") =
        Game(id = id, title = "Echo Caverns", packageName = "com.deepwell.echocaverns", versionCode = versionCode)

    @Test
    fun restoreIsOfferedForTheSameOrANewerVersion() {
        assertEquals(RestoreOption.Available(game(42)), restoreOption(record, listOf(game(42))))
        assertEquals(RestoreOption.Available(game(50)), restoreOption(record, listOf(game(50))))
        // The catalog does not give a version: Android decides.
        assertEquals(RestoreOption.Available(game(0)), restoreOption(record, listOf(game(0))))
    }

    @Test
    fun anOlderCatalogVersionIsNotOffered() {
        assertEquals(RestoreOption.CatalogOlder(game(41), 41, 42), restoreOption(record, listOf(game(41))))
    }

    @Test
    fun theNewestOfSeveralEntriesIsOffered() {
        assertEquals(
            RestoreOption.Available(game(43, "echo-new")),
            restoreOption(record, listOf(game(41, "echo-old"), game(43, "echo-new"))),
        )
    }

    @Test
    fun anAppNotInTheCatalogCannotBeRestoredFromHere() {
        assertEquals(RestoreOption.NotInCatalog, restoreOption(record, emptyList()))
        val text = notInCatalogText(record)
        assertTrue(text, text.contains("cannot reinstall it"))
        assertTrue(text, text.contains("brings the saves back"))
    }

    // ---- confirmed and unconfirmed archives are described differently ----

    private val unconfirmed = record.copy(keptConfirmed = false)

    /** Words that state as fact that saves are kept. Not allowed for an unconfirmed record. */
    private fun assertDoesNotClaimSavesAreKept(text: String) {
        val lower = text.lowercase()
        for (claim in listOf("saves kept", "saves are kept", "brings the saves back", "brings them back")) {
            assertFalse("'$text' claims '$claim'", lower.contains(claim))
        }
        assertFalse(text, lower.contains("safe"))
    }

    @Test
    fun aConfirmedArchiveKeepsTodaysWording() {
        assertEquals("Archived, saves kept", archivedStatusLabel(record))
        assertEquals("Archived build 42, saves kept on the headset", archivedDetailLine(record))
        assertEquals(NOT_IN_CATALOG_TEXT, notInCatalogText(record))
    }

    @Test
    fun anUnconfirmedArchiveSaysItWasRemovedAndNothingMore() {
        val label = archivedStatusLabel(unconfirmed)
        assertEquals("Removed, saves not confirmed", label)
        assertDoesNotClaimSavesAreKept(label)

        val line = archivedDetailLine(unconfirmed)
        assertTrue(line, line.contains("Build 42 was removed"))
        assertTrue(line, line.contains("QuestShelf could not confirm that its saves were kept"))
        assertDoesNotClaimSavesAreKept(line)

        val notInCatalog = notInCatalogText(unconfirmed)
        assertTrue(notInCatalog, notInCatalog.contains("cannot reinstall it"))
        assertDoesNotClaimSavesAreKept(notInCatalog)

        // Its row under "Removed, saves not confirmed" says when it was removed, not "Archived".
        val summary = archivedSummary(unconfirmed, ZoneOffset.UTC)
        assertEquals("Removed 19 Dec 2025  ·  freed about 4.0 GB", summary)
        assertFalse(summary, summary.contains("Archived"))
        assertDoesNotClaimSavesAreKept(summary)
    }

    @Test
    fun theResultOfAnUncheckedArchiveSaysTheSame() {
        val text = removedUnconfirmedText("Echo Caverns")
        assertEquals("Echo Caverns was removed, but QuestShelf could not confirm that its saves were kept.", text)
        assertDoesNotClaimSavesAreKept(text)
    }

    @Test
    fun theStorageListSeparatesUnconfirmedArchives() {
        val other = record.copy(packageName = "com.other.game", label = "Other")
        val sections = archivedSections(listOf(unconfirmed, record, other))

        assertEquals(2, sections.size)
        val (kept, notConfirmed) = sections
        assertEquals("Archived, saves kept", kept.title)
        assertEquals(listOf(record, other), kept.records)
        assertTrue(kept.intro, kept.intro.contains("their saves are kept on the headset"))

        assertEquals("Removed, saves not confirmed", notConfirmed.title)
        assertEquals(listOf(unconfirmed), notConfirmed.records)
        assertTrue(notConfirmed.intro, notConfirmed.intro.contains("could not confirm that their saves were kept"))
        assertDoesNotClaimSavesAreKept(notConfirmed.title)
        assertDoesNotClaimSavesAreKept(notConfirmed.intro)
    }

    // ---- K2: Android listed the data as kept, but the Android/data folder seen before is gone ----

    private val folderGone = record.copy(dataFolder = Check.No)

    @Test
    fun aRecordWhoseDataFolderWentIsNotListedUnderSavesKept() {
        val sections = archivedSections(listOf(record, folderGone, unconfirmed))
        assertEquals(listOf("Archived, saves kept", "Removed, some saves may be lost", "Removed, saves not confirmed"), sections.map { it.title })
        assertEquals(listOf(record), sections[0].records)
        assertEquals(listOf(folderGone), sections[1].records)
        val intro = sections[1].intro
        assertTrue(intro, intro.contains("Android lists their data as kept"))
        assertTrue(intro, intro.contains("Android/data folder"))
        assertTrue(intro, intro.contains("may be lost"))
        assertDoesNotClaimSavesAreKept(sections[1].title)
        assertDoesNotClaimSavesAreKept(intro)
    }

    @Test
    fun everyTextAboutARecordWhoseDataFolderWentSaysBothFacts() {
        assertEquals("Removed, some saves may be lost", archivedStatusLabel(folderGone))
        assertEquals("Removed 19 Dec 2025  ·  freed about 4.0 GB", archivedSummary(folderGone, ZoneOffset.UTC))
        val detail = archivedDetailLine(folderGone)
        assertEquals(
            "Build 42 was removed. Android lists its data as kept, but its Android/data folder is gone, so some saves may be lost",
            detail,
        )
        val notes = archivedNotes(folderGone)
        assertEquals(
            listOf("Android lists its data as kept, but its Android/data folder was gone after archiving (it was there before), so saves the game kept there may be lost."),
            notes,
        )
        val notInCatalog = notInCatalogText(folderGone)
        assertTrue(notInCatalog, notInCatalog.contains("gives back what Android kept"))
        assertTrue(notInCatalog, notInCatalog.contains("may be lost"))
        val older = olderCatalogText(folderGone, 13)
        assertTrue(older, older.contains("older than the archived build 42"))
        assertTrue(older, older.contains("gives back what it kept"))
        for (text in listOf(archivedStatusLabel(folderGone), archivedSummary(folderGone, ZoneOffset.UTC), detail, notInCatalog, older) + notes) {
            assertDoesNotClaimSavesAreKept(text)
            assertFalse(text, text.contains("brings the saves back"))
        }
        // A record that checked out is worded as before.
        assertEquals("Archived, saves kept", archivedStatusLabel(record))
        assertEquals("Archived build 42, saves kept on the headset", archivedDetailLine(record))
        assertEquals(NOT_IN_CATALOG_TEXT, notInCatalogText(record))
    }

    @Test
    fun aListWithOnlyOneKindHasOnlyThatSection() {
        assertEquals(listOf("Archived, saves kept"), archivedSections(listOf(record)).map { it.title })
        assertEquals(listOf("Removed, saves not confirmed"), archivedSections(listOf(unconfirmed)).map { it.title })
        assertEquals(emptyList<ArchivedSection>(), archivedSections(emptyList()))
    }
}

/** The step text of a running archive or "Delete kept data": plain, every step named, nothing promised (rule 10). */
class ArchiveProgressTextTest {

    @Test
    fun everyStepIsNamedAndNothingIsPromised() {
        val archiving = (1..8).map { archiveProgressText(ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", it, 8)) }
        val deleting = (1..4).map { archiveProgressText(ArchiveProgress(ArchiveWork.DeletingKept, "Echo Caverns", it, 4)) }
        assertEquals("Archiving Echo Caverns: checking what Android kept (step 6 of 8)", archiving[5])
        assertEquals("Deleting the kept data of Echo Caverns: deleting its files on shared storage (step 3 of 4)", deleting[2])
        assertEquals(8, archiving.toSet().size)
        assertEquals(4, deleting.toSet().size)
        for (text in archiving + deleting) {
            for (word in listOf("safe", "guarantee", "always", "saves are kept", "restored")) {
                assertFalse("'$word' in: $text", text.lowercase().contains(word))
            }
        }
    }

    @Test
    fun theBarCountsOnlyFinishedSteps() {
        assertEquals(0f, archiveProgressFraction(ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 1, 8)), 0f)
        assertEquals(0.75f, archiveProgressFraction(ArchiveProgress(ArchiveWork.DeletingKept, "Echo Caverns", 4, 4)), 0f)
        assertEquals(0.625f, archiveProgressFraction(ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 6, 8)), 0f)
        // Never outside the bar, whatever a report says.
        assertEquals(0f, archiveProgressFraction(ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 0, 8)), 0f)
        assertEquals(1f, archiveProgressFraction(ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 12, 8)), 0f)
        assertEquals(0f, archiveProgressFraction(ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 1, 0)), 0f)
    }
}

/** What an archive's result and an older catalog version say about the record (rules 10 and 11). */
class ArchiveResultTextTest {

    private val record = ArchivedApp(
        packageName = "com.deepwell.echocaverns",
        label = "Echo Caverns",
        versionCode = 42,
        archivedAt = 1_766_102_400_000,
        freedBytes = 4L * 1024 * 1024 * 1024,
        finished = true,
        keptConfirmed = true,
        dataFolderBefore = Check.Yes,
        dataFolder = Check.Yes,
        obbRemoved = true,
    )

    // ---- the result of an archive (rule 10: say what was checked) ----

    @Test
    fun anArchiveThatCheckedOutSaysItsSavesAreKept() {
        assertFalse(dataFolderLost(record))
        assertEquals("Echo Caverns is archived. Its saves are kept on the headset. About 4.0 GB freed.", archivedResultText(record, gameFilesLeft = false))
        assertTrue(archivedResultText(record, gameFilesLeft = true).endsWith("they are listed under Leftover game data."))
        assertEquals("Echo Caverns is archived. Its saves are kept on the headset.", archivedResultText(record.copy(freedBytes = 0), false))
    }

    @Test
    fun anArchiveWhoseDataFolderWentSaysWhatWasFoundNotThatSavesAreKept() {
        val gone = record.copy(dataFolder = Check.No)
        assertTrue(dataFolderLost(gone))
        val text = archivedResultText(gone, gameFilesLeft = false)
        assertEquals(
            "Echo Caverns was removed, and Android lists its data as kept. But its folder " +
                "Android/data/com.deepwell.echocaverns, which was there before archiving, is not there now, so saves the " +
                "game kept in that folder may be lost. About 4.0 GB freed.",
            text,
        )
        assertFalse(text, text.contains("saves are kept", ignoreCase = true))
        assertFalse(text, text.contains("is archived"))
        for (word in listOf("safe", "guarantee", "always")) assertFalse(text, text.lowercase().contains(word))
        // Only a folder seen before and gone after counts: one never seen, or not checked, is not "lost".
        assertFalse(dataFolderLost(record.copy(dataFolderBefore = Check.No, dataFolder = Check.No)))
        assertFalse(dataFolderLost(record.copy(dataFolderBefore = Check.Unknown, dataFolder = Check.No)))
        assertFalse(dataFolderLost(record.copy(dataFolder = Check.Unknown)))
    }

    // ---- an older catalog version (rule 11: worded from the record) ----

    @Test
    fun anOlderCatalogVersionIsWordedByWhetherTheSavesWereConfirmed() {
        val confirmed = olderCatalogText(record, 13)
        assertEquals(
            "Your library has build 13, older than the archived build 42. Android only brings saves back with the " +
                "same or a newer version, so it cannot be restored from here yet.",
            confirmed,
        )
        val unconfirmed = olderCatalogText(record.copy(keptConfirmed = false), 13)
        assertTrue(unconfirmed, unconfirmed.contains("removed build 42"))
        assertTrue(unconfirmed, unconfirmed.contains("If its saves were kept"))
        assertFalse(unconfirmed, unconfirmed.contains("archived build"))
        assertFalse(confirmed == unconfirmed)
    }
}
