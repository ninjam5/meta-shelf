package dev.questshelf.ui

import dev.questshelf.data.CatalogState
import dev.questshelf.data.catalogHost
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.LedgerSource
import dev.questshelf.util.formatWhen
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.ZoneId

/*
 * What the pages say in their loading, empty and error states. Pure, so each wording is tested
 * (ScreenTextTest), and so no page can say "up to date", "no apps" or "installed" before it knows.
 */

/** The Library's status filters. */
internal enum class LibraryFilter(val label: String) {
    Installed("Installed"),
    NotInstalled("Not installed"),
    Updates("Updates"),
}

/** What the Library shows instead of (or above) the grid. */
internal sealed interface LibraryView {
    /** The first load is running and nothing is shown yet. [from] names the source. */
    data class Loading(val from: String) : LibraryView

    /** The load failed and there is no saved copy: [from] and the plain [reason]. */
    data class LoadFailed(val from: String, val reason: String) : LibraryView

    /** The catalog loaded but lists no titles. [ownCatalog]: it is the user's file, not the demo. */
    data class EmptyCatalog(val ownCatalog: Boolean) : LibraryView

    /** Titles exist, but none matches: [text] says why, [clearLabel] what clears it. */
    data class NoMatch(val text: String, val clearLabel: String, val searched: Boolean) : LibraryView

    /**
     * A status filter is set, but no list of installed apps is known yet: [text] says why, plainly
     * (no playful line: it may be about a failed scan).
     */
    data class FilterNeedsList(val text: String) : LibraryView

    data object Grid : LibraryView
}

/**
 * Whether a list of installed apps is known to show statuses from: a scan of this run, or a saved
 * or last good list with apps on it. (A scan of this run never has an empty answer: that counts as
 * a failure.) Without one, "Not installed" would be a guess.
 */
internal fun installedListKnown(ledger: InstalledLedger): Boolean =
    ledger.source == LedgerSource.Fresh || ledger.entries.isNotEmpty()

/** A Library card's status while no list of installed apps is known; null when one is. */
internal fun unknownInstallLabel(ledger: InstalledLedger): String? = when {
    installedListKnown(ledger) -> null
    ledger.scanning || ledger.source != LedgerSource.ScanFailed -> "Checking if installed…"
    else -> "Install status not known"
}

/** Why a status filter cannot be applied while no list of installed apps is known; null when one is. */
internal fun filterNeedsListText(ledger: InstalledLedger): String? = when {
    installedListKnown(ledger) -> null
    ledger.scanning || ledger.source != LedgerSource.ScanFailed ->
        "QuestShelf is still checking which apps are installed. This filter works once that is done."
    else -> "QuestShelf could not check which apps are installed, so it cannot filter by that yet. The line above says why."
}

/** Where the catalog comes from, for sentences: "192.168.1.20", or "the built-in demo catalog". */
internal fun catalogFrom(state: CatalogState): String =
    if (state.sourceLabel.toHttpUrlOrNull() != null) catalogHost(state.sourceLabel) else state.sourceLabel.ifBlank { "your catalog" }

/**
 * What the Library shows for [state], with [titles] in the catalog and [matches] after search and
 * filters. [filterNeedsList] ([filterNeedsListText]) is set while no list of installed apps is known:
 * then a status filter does not answer at all, rather than with a guess.
 */
internal fun libraryView(
    state: CatalogState,
    titles: Int,
    matches: Int,
    query: String,
    filter: LibraryFilter?,
    genre: String?,
    ownCatalog: Boolean,
    filterNeedsList: String? = null,
): LibraryView = when {
    titles == 0 && state.loading -> LibraryView.Loading(catalogFrom(state))
    titles == 0 && state.error != null -> LibraryView.LoadFailed(catalogFrom(state), state.error)
    // Nothing loaded yet and no error: the first load has not started; it is about to.
    titles == 0 && state.catalog == null -> LibraryView.Loading(catalogFrom(state))
    titles == 0 -> LibraryView.EmptyCatalog(ownCatalog)
    filter != null && filterNeedsList != null -> LibraryView.FilterNeedsList(filterNeedsList)
    matches == 0 && query.isNotBlank() -> LibraryView.NoMatch(
        "Nothing matches “${query.trim()}”" + (if (filter != null || genre != null) " with these filters." else "."),
        "Clear search",
        searched = true,
    )
    matches == 0 -> LibraryView.NoMatch(filterEmptyText(filter, genre), "Clear filters", searched = false)
    else -> LibraryView.Grid
}

/** Why a filter (and no search) left nothing: said about the filter, never "your search". */
internal fun filterEmptyText(filter: LibraryFilter?, genre: String?): String {
    val inGenre = genre?.let { " in $it" }.orEmpty()
    return when (filter) {
        LibraryFilter.Installed -> "No titles$inGenre are installed."
        LibraryFilter.NotInstalled -> "Every title$inGenre is installed."
        LibraryFilter.Updates -> "No titles$inGenre have an update."
        null -> "No titles$inGenre."
    }
}

/** "Showing the copy saved today at 09:05" for a catalog shown from its saved copy; null if it is not one. */
internal fun savedCopyText(state: CatalogState, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
    if (!state.fromSavedCopy) return null
    val at = state.checkedAt ?: return "Showing the copy saved earlier."
    return "Showing the copy saved ${formatWhen(at, now, zone)}."
}

/** What the Updates page shows when its list is empty. */
internal enum class UpdatesEmpty {
    /** The installed apps were never scanned: nothing can be said yet. */
    LookingAtInstalled,

    /** The catalog is loading (and no answer is known yet), or a check is running. */
    Checking,

    /** The check failed and there is no catalog to compare with. */
    CouldNotCheck,

    /** The installed apps could not be read, and no earlier list of them is known. */
    CouldNotScan,

    /** Checked: nothing installed has a newer version in the catalog. */
    UpToDate,
}

/**
 * Which empty state the Updates page shows. "Up to date" only when a catalog is loaded, no check
 * is running and a list of installed apps is known ([listed] apps on it, from a scan of this run or
 * an earlier one). A failed scan with nothing listed knows nothing about what is installed.
 */
internal fun updatesEmptyState(
    catalogLoaded: Boolean,
    checking: Boolean,
    error: String?,
    ledger: LedgerSource,
    listed: Int,
): UpdatesEmpty = when {
    ledger == LedgerSource.None -> UpdatesEmpty.LookingAtInstalled
    checking -> UpdatesEmpty.Checking
    !catalogLoaded && error != null -> UpdatesEmpty.CouldNotCheck
    !catalogLoaded -> UpdatesEmpty.Checking
    listed == 0 && ledger == LedgerSource.ScanFailed -> UpdatesEmpty.CouldNotScan
    // A saved list that is empty says nothing yet; the scan that replaces it is on its way.
    listed == 0 && ledger == LedgerSource.Saved -> UpdatesEmpty.LookingAtInstalled
    else -> UpdatesEmpty.UpToDate
}

/** What the Updates page says when the installed apps could not be read ([UpdatesEmpty.CouldNotScan]). */
internal const val COULD_NOT_SCAN_TEXT =
    "QuestShelf could not read which apps are installed, so it cannot tell whether any has an update. The line " +
        "at the top says why. Press Check for updates to try again."

/**
 * Whether [text] can be saved as a catalog address: blank (the demo catalog) or an http(s) address.
 * Null if it can, otherwise what is wrong, in plain words.
 */
internal fun catalogUrlProblem(text: String): String? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
        return "That isn't an http(s) address. It should start with http:// or https://"
    }
    if (trimmed.toHttpUrlOrNull() == null) return "That address can't be read. Check it for typos."
    return null
}

/** One line under the Storage page's "used" figure while it measures. */
internal const val MEASURING_TEXT = "Measuring storage…"
