package dev.questshelf.ui

import dev.questshelf.data.Catalog
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.LedgerEntry
import dev.questshelf.install.LedgerSource
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** The loading, empty and error states of the pages, and their words. Pure. */
class ScreenTextTest {

    private val url = "http://192.168.1.20:8000/catalog.json"
    private val zone = ZoneId.of("UTC")

    // ---- Library (B12, B13) ----

    @Test
    fun aFilterThatFindsNothingIsNotCalledASearch() {
        val state = CatalogState(catalog = Catalog(games = emptyList()))
        val view = libraryView(state, titles = 5, matches = 0, query = "", filter = LibraryFilter.Installed, genre = null, ownCatalog = false)
        assertEquals(LibraryView.NoMatch("No titles are installed.", "Clear filters", searched = false), view)
        assertEquals("Every title in Puzzle is installed.", filterEmptyText(LibraryFilter.NotInstalled, "Puzzle"))
        assertEquals("No titles have an update.", filterEmptyText(LibraryFilter.Updates, null))
        assertEquals("No titles in Puzzle.", filterEmptyText(null, "Puzzle"))
    }

    @Test
    fun aSearchThatFindsNothingNamesWhatWasSearched() {
        val state = CatalogState(catalog = Catalog(games = emptyList()))
        val view = libraryView(state, 5, 0, " media ", null, null, ownCatalog = false) as LibraryView.NoMatch
        assertEquals("Nothing matches “media”.", view.text)
        assertEquals("Clear search", view.clearLabel)
        val filtered = libraryView(state, 5, 0, "media", LibraryFilter.Installed, null, ownCatalog = false) as LibraryView.NoMatch
        assertEquals("Nothing matches “media” with these filters.", filtered.text)
    }

    @Test
    fun aFailedFirstLoadNamesTheSourceAndTheReasonNotTheSettingsAdvice() {
        val state = CatalogState(error = "Can't reach 192.168.1.20. Is the PC server running?", sourceLabel = url)
        val view = libraryView(state, 0, 0, "", null, null, ownCatalog = true)
        assertEquals(LibraryView.LoadFailed("192.168.1.20", "Can't reach 192.168.1.20. Is the PC server running?"), view)
    }

    @Test
    fun loadingAndEmptyAreToldApart() {
        assertEquals(LibraryView.Loading("192.168.1.20"), libraryView(CatalogState(loading = true, sourceLabel = url), 0, 0, "", null, null, true))
        assertEquals(
            LibraryView.Loading("the built-in demo catalog"),
            libraryView(CatalogState(loading = true, sourceLabel = "the built-in demo catalog"), 0, 0, "", null, null, false),
        )
        assertEquals(LibraryView.EmptyCatalog(ownCatalog = true), libraryView(CatalogState(catalog = Catalog(games = emptyList())), 0, 0, "", null, null, true))
        // Nothing loaded and no error yet: the first load is about to start, not an empty library.
        assertEquals(LibraryView.Loading("your catalog"), libraryView(CatalogState(), 0, 0, "", null, null, false))
        assertEquals(LibraryView.Grid, libraryView(CatalogState(catalog = Catalog(games = emptyList())), 3, 3, "", null, null, false))
    }

    @Test
    fun withoutAKnownListOfInstalledAppsTheLibraryDoesNotGuess() {
        val entry = LedgerEntry("com.example.a", "A", 1, firstSeenAt = 0, versionChangedAt = 0)
        val firstScanFailed = InstalledLedger(source = LedgerSource.ScanFailed, error = "no answer")
        val notYet = InstalledLedger(source = LedgerSource.None, scanning = true)
        // Known: a scan of this run, or a saved or last good list with apps on it.
        for (known in listOf(
            InstalledLedger(source = LedgerSource.Fresh),
            InstalledLedger(listOf(entry), source = LedgerSource.Saved),
            InstalledLedger(listOf(entry), source = LedgerSource.ScanFailed),
        )) {
            assertNull(unknownInstallLabel(known))
            assertNull(filterNeedsListText(known))
        }
        assertEquals("Checking if installed…", unknownInstallLabel(notYet))
        assertEquals("Checking if installed…", unknownInstallLabel(InstalledLedger(source = LedgerSource.Saved)))
        assertEquals("Install status not known", unknownInstallLabel(firstScanFailed))
        assertEquals("Checking if installed…", unknownInstallLabel(firstScanFailed.copy(scanning = true)))

        val state = CatalogState(catalog = Catalog(games = emptyList()))
        val failedText = filterNeedsListText(firstScanFailed)!!
        assertTrue(failedText, failedText.contains("could not check which apps are installed"))
        assertTrue(filterNeedsListText(notYet)!!.contains("still checking"))
        assertEquals(
            LibraryView.FilterNeedsList(failedText),
            libraryView(state, 5, 0, "", LibraryFilter.Installed, null, false, filterNeedsList = failedText),
        )
        // Even when every title "matches" (nothing is listed as installed), the filter does not answer.
        assertEquals(
            LibraryView.FilterNeedsList(failedText),
            libraryView(state, 5, 5, "", LibraryFilter.NotInstalled, null, false, filterNeedsList = failedText),
        )
        // Without a status filter, the grid is shown as usual.
        assertEquals(LibraryView.Grid, libraryView(state, 5, 5, "", null, null, false, filterNeedsList = failedText))
    }

    @Test
    fun aSavedCopySaysWhenItWasSaved() {
        val now = 1_766_150_000_000L
        assertNull(savedCopyText(CatalogState(), now, zone))
        assertEquals("Showing the copy saved 20 min ago.", savedCopyText(CatalogState(fromSavedCopy = true, checkedAt = now - 20 * 60_000), now, zone))
        assertEquals("Showing the copy saved earlier.", savedCopyText(CatalogState(fromSavedCopy = true), now, zone))
    }

    // ---- Updates (B10) ----

    @Test
    fun upToDateOnlyWhenItIsKnown() {
        assertEquals(UpdatesEmpty.LookingAtInstalled, updatesEmptyState(true, false, null, LedgerSource.None, 0))
        assertEquals(UpdatesEmpty.Checking, updatesEmptyState(false, true, null, LedgerSource.Fresh, 3))
        assertEquals(UpdatesEmpty.Checking, updatesEmptyState(true, true, null, LedgerSource.Fresh, 3))
        assertEquals(UpdatesEmpty.Checking, updatesEmptyState(false, false, null, LedgerSource.Saved, 3))
        assertEquals(UpdatesEmpty.CouldNotCheck, updatesEmptyState(false, false, "offline", LedgerSource.Fresh, 3))
        assertEquals(UpdatesEmpty.UpToDate, updatesEmptyState(true, false, null, LedgerSource.Fresh, 3))
        assertEquals(UpdatesEmpty.UpToDate, updatesEmptyState(true, false, null, LedgerSource.Saved, 3))
    }

    @Test
    fun aFailedFirstScanIsNeverUpToDate() {
        // The very first scan failed: nothing is known about what is installed.
        org.junit.Assert.assertNotEquals(UpdatesEmpty.UpToDate, updatesEmptyState(true, false, null, LedgerSource.ScanFailed, 0))
        assertEquals(UpdatesEmpty.CouldNotScan, updatesEmptyState(true, false, null, LedgerSource.ScanFailed, 0))
        assertEquals(UpdatesEmpty.LookingAtInstalled, updatesEmptyState(true, false, null, LedgerSource.Saved, 0))
        // A later scan failed, but the last good list is known: the answer rests on it.
        assertEquals(UpdatesEmpty.UpToDate, updatesEmptyState(true, false, null, LedgerSource.ScanFailed, 3))
        // A check that is running says so first.
        assertEquals(UpdatesEmpty.Checking, updatesEmptyState(true, true, null, LedgerSource.ScanFailed, 0))
        assertFalse(COULD_NOT_SCAN_TEXT.contains("up to date"))
    }

    // ---- Settings ----

    @Test
    fun aCatalogAddressIsCheckedBeforeItIsSaved() {
        assertNull(catalogUrlProblem(""))
        assertNull(catalogUrlProblem("  "))
        assertNull(catalogUrlProblem(url))
        assertNull(catalogUrlProblem("HTTPS://example.org/c.json"))
        assertTrue(catalogUrlProblem("192.168.1.20:8000/catalog.json")!!.startsWith("That isn't an http(s) address"))
        assertTrue(catalogUrlProblem("ftp://example.org/c.json")!!.startsWith("That isn't an http(s) address"))
        assertTrue(catalogUrlProblem("http://")!!.startsWith("That address can't be read"))
    }

    @Test
    fun theHelperPromptCountsDown() {
        assertEquals(120_000L, approvalTimeLeft(0))
        assertEquals(20_000L, approvalTimeLeft(100_000))
        assertEquals(0L, approvalTimeLeft(500_000))
        assertEquals("About 1 min 40 s left to answer the prompt in the headset.", approvalLeftText(100_000))
        assertEquals("About 9 s left to answer the prompt in the headset.", approvalLeftText(8_500))
        assertTrue(approvalLeftText(0).contains("press Connect again"))
    }

    // ---- Downloads ----

    @Test
    fun downloadsSortByWhatTheyNeed() {
        assertTrue(downloadGroup(TaskState.Installing) < downloadGroup(TaskState.Downloading(1, 2, 3)))
        assertTrue(downloadGroup(TaskState.Downloading(1, 2, 3)) < downloadGroup(TaskState.ReadyToInstall()))
        assertTrue(downloadGroup(TaskState.ReadyToInstall()) < downloadGroup(TaskState.Failed("x")))
        assertTrue(downloadGroup(TaskState.Failed("x")) < downloadGroup(TaskState.Paused(1, 2)))
        assertTrue(downloadGroup(TaskState.Paused(1, 2)) < downloadGroup(TaskState.Done))
    }

    @Test
    fun theDownloadsSummaryAddsUpWhatIsLeft() {
        val mb = 1024L * 1024
        fun game(id: String, size: Long = 0) = Game(id = id, title = id, packageName = "com.example.$id")
        val tasks = listOf(
            GameTask(game("a"), TaskState.Downloading(100 * mb, 400 * mb, 10 * mb)),
            GameTask(game("b"), TaskState.Paused(0, 200 * mb)),
            GameTask(game("c"), TaskState.Done),
        )
        assertEquals("2 tasks  ·  500 MB left  ·  about 50 s", downloadsSummary(tasks))
        assertNull(downloadsSummary(listOf(GameTask(game("c"), TaskState.Done))))
        assertEquals("1 task", downloadsSummary(listOf(GameTask(game("d"), TaskState.Downloading(1, -1, 0)))))
    }
}
