package dev.questshelf.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.archivedStatusLabel
import dev.questshelf.data.Game
import dev.questshelf.search.SearchIndex
import dev.questshelf.tasks.TaskState
import dev.questshelf.util.formatBytes
import kotlinx.coroutines.delay

private enum class SortBy(val label: String) {
    Relevance("Best match"),
    Name("Name"),
    Size("Size"),
    Updated("Recently updated"),
}

@Composable
fun LibraryScreen(onOpen: (Game) -> Unit) {
    val container = LocalContainer.current
    val openTab = LocalOpenTab.current
    val state by container.catalog.state.collectAsStateWithLifecycle()
    val catalogUrl by container.settings.catalogUrl.collectAsStateWithLifecycle()
    val welcomeSeen by container.settings.welcomeSeen.collectAsStateWithLifecycle()
    val versions = rememberInstalledVersions()
    val archived = rememberArchivedVersions()
    val archivedRecords = rememberArchivedRecords()
    // Newer entries the job would refuse are not shown as updates (cards, the Updates filter).
    val notOffered = rememberNotOfferedUpdates().keys
    // Until a list of installed apps is known, cards and status filters do not guess "not installed".
    val ledger by container.installedApps.ledger.collectAsStateWithLifecycle()
    val unknownLabel = unknownInstallLabel(ledger)

    var query by rememberSaveable { mutableStateOf("") }
    var genre by rememberSaveable { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf<LibraryFilter?>(null) }
    var sort by rememberSaveable { mutableStateOf(SortBy.Relevance) }
    var askDemo by remember { mutableStateOf(false) }

    val games = state.catalog?.games.orEmpty()
    val index = remember(games) { SearchIndex(games) }
    val genres = remember(games) { games.flatMap { it.genres }.distinct().sorted() }

    val results = remember(index, query, genre, status, sort, versions, archived, notOffered) {
        var list = index.search(query)
        genre?.let { wanted -> list = list.filter { wanted in it.genres } }
        status?.let { wanted ->
            list = list.filter { game ->
                when (statusOf(game, versions, archived, notOffered)) {
                    // An archived title is not installed; its saves just wait on the headset.
                    InstallStatus.NotInstalled, InstallStatus.Archived, InstallStatus.ArchivedCatalogOlder ->
                        wanted == LibraryFilter.NotInstalled
                    InstallStatus.Installed -> wanted == LibraryFilter.Installed
                    InstallStatus.UpdateAvailable -> wanted == LibraryFilter.Updates || wanted == LibraryFilter.Installed
                }
            }
        }
        when (sort) {
            SortBy.Relevance -> if (query.isBlank()) list.sortedBy { it.title.lowercase() } else list
            SortBy.Name -> list.sortedBy { it.title.lowercase() }
            SortBy.Size -> list.sortedByDescending { it.totalBytes }
            SortBy.Updated -> list.sortedByDescending { it.updatedAt.orEmpty() }
        }
    }

    // After a reload that worked, say so for a moment: the press did something even if nothing changed.
    var wasLoading by remember { mutableStateOf(state.loading) }
    var justUpdated by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.loading, state.error) {
        if (state.loading) {
            justUpdated = null
            wasLoading = true
            return@LaunchedEffect
        }
        val finished = wasLoading && state.error == null && state.catalog != null
        wasLoading = false
        if (finished) {
            justUpdated = "Library updated: ${state.catalog?.games?.size ?: 0} titles"
            delay(3_000)
            justUpdated = null
        }
    }

    val view = libraryView(
        state, games.size, results.size, query, status, genre,
        ownCatalog = catalogUrl.isNotBlank(),
        filterNeedsList = filterNeedsListText(ledger),
    )

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text(if (games.isEmpty()) "Search" else "Search ${games.size} titles") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear search")
                        }
                    }
                },
                shape = RoundedCornerShape(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            // With nothing typed, "best match" is plain A to Z; say so.
            SortMenu(sort, shownAs = if (sort == SortBy.Relevance && query.isBlank()) "Name" else sort.label, onSelect = { sort = it })
            Spacer(Modifier.width(4.dp))
            Box(Modifier.size(TargetHeight), contentAlignment = Alignment.Center) {
                if (state.loading) {
                    Spinner(Modifier.size(24.dp).testTag("library-reloading"))
                } else {
                    IconButton(onClick = { container.catalog.refresh() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Reload catalog")
                    }
                }
            }
        }
        justUpdated?.let {
            Text(it, modifier = Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
        }

        Spacer(Modifier.height(8.dp))
        if (!welcomeSeen) {
            WelcomeCard(usingDemo = catalogUrl.isBlank())
            Spacer(Modifier.height(8.dp))
        } else {
            InstallPermissionBanner()
        }
        val error = state.error
        if (error != null && games.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Banner(
                text = error,
                isError = true,
                detail = savedCopyText(state, rememberNow()),
                actionLabel = if (state.loading) "Trying again" else "Try again",
                actionBusy = state.loading,
                onAction = { container.catalog.refresh() },
            )
        }

        if (games.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                items(LibraryFilter.entries) { item ->
                    FilterChip(
                        selected = status == item,
                        onClick = { status = if (status == item) null else item },
                        label = { Text(item.label) },
                        modifier = Modifier.height(40.dp),
                    )
                }
                items(genres) { item ->
                    FilterChip(
                        selected = genre == item,
                        onClick = { genre = if (genre == item) null else item },
                        label = { Text(item) },
                        modifier = Modifier.height(40.dp),
                    )
                }
            }
            // The status filters rest on the list of installed apps; say where it stands.
            if (status != null) InstalledScanLine(Modifier.padding(bottom = 8.dp))
        }

        when (view) {
            is LibraryView.Loading -> CenteredMessage {
                Spinner(Modifier.size(40.dp))
                Spacer(Modifier.height(16.dp))
                Text("Loading your library from ${view.from}…", style = MaterialTheme.typography.titleMedium)
                Quip(QuipSituation.LoadingLibrary, key = "library")
                if (catalogUrl.isNotBlank()) {
                    Spacer(Modifier.height(16.dp))
                    SecondaryButton(onClick = { askDemo = true }) { Text("Use the demo catalog instead") }
                }
            }
            is LibraryView.LoadFailed -> CenteredMessage {
                Text(
                    "Couldn't load your library from ${view.from}",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(6.dp))
                Text(view.reason, modifier = Modifier.widthIn(max = 780.dp), textAlign = TextAlign.Center)
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryButton(onClick = { container.catalog.refresh() }) { Text("Try again") }
                    SecondaryButton(onClick = { openTab(Tab.Settings) }) { Text("Open Settings") }
                }
            }
            is LibraryView.EmptyCatalog -> CenteredMessage {
                Text(
                    if (view.ownCatalog) "Your catalog file lists no titles" else "The demo catalog lists no titles",
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Either it has no entries, or none passed QuestShelf's checks (each needs an id, a title, a valid " +
                        "package name and http(s) file links).",
                    modifier = Modifier.widthIn(max = 620.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                SecondaryButton(onClick = { openTab(Tab.Settings) }) { Text("Open Settings") }
            }
            is LibraryView.NoMatch -> CenteredMessage {
                Text(view.text, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Quip(if (view.searched) QuipSituation.SearchEmpty else QuipSituation.FilterEmpty, key = view.text)
                Spacer(Modifier.height(16.dp))
                SecondaryButton(
                    onClick = {
                        if (view.searched) {
                            query = ""
                        } else {
                            status = null
                            genre = null
                        }
                    },
                ) { Text(view.clearLabel) }
            }
            // Plain only: it may be about a failed scan (rule 18).
            is LibraryView.FilterNeedsList -> CenteredMessage {
                Text(
                    view.text,
                    modifier = Modifier.widthIn(max = 720.dp),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                SecondaryButton(onClick = { status = null }) { Text("Show all titles") }
            }
            LibraryView.Grid -> LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 230.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(results, key = { it.id }) { game ->
                    GameCard(game, versions, archived, notOffered, archivedRecords[game.packageName], unknownLabel, onClick = { onOpen(game) })
                }
            }
        }
    }

    if (askDemo) {
        UseDemoCatalogDialog(
            url = catalogUrl,
            onDismiss = { askDemo = false },
            onConfirm = {
                askDemo = false
                container.settings.setCatalogUrl("")
                container.catalog.refresh()
            },
        )
    }
}

/**
 * Shown on the very first start: what QuestShelf is, that the library is a demo until the user sets
 * their own, where to do that, and the one permission installing needs.
 */
@Composable
private fun WelcomeCard(usingDemo: Boolean) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val openTab = LocalOpenTab.current
    val canInstall = rememberCanInstall()
    Card(
        modifier = Modifier.fillMaxWidth().testTag("welcome"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            Text("Welcome to QuestShelf", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                "QuestShelf downloads and installs the games and apps listed in a catalog file that you choose, and " +
                    "keeps them up to date.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (usingDemo) {
                Text(
                    "Right now it shows a demo library of free, open-source apps. To see your own, add your catalog's " +
                        "address in Settings.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Text(
                if (canInstall) {
                    "Installing is allowed. The headset still asks you to confirm each install."
                } else {
                    "To install anything, allow QuestShelf under \"Install unknown apps\". That is the one permission it " +
                        "needs; the headset still asks you to confirm each install."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!canInstall) {
                    PrimaryButton(onClick = { openSystemScreen(context, container, SystemScreen.InstallUnknownApps) }) {
                        Text("Allow installing")
                    }
                }
                SecondaryButton(onClick = { openTab(Tab.Settings) }) { Text("Open Settings") }
                QuietButton(onClick = { container.settings.setWelcomeSeen() }) { Text("Got it") }
            }
        }
    }
}

/** Asks before replacing the user's catalog address with the demo catalog. */
@Composable
internal fun UseDemoCatalogDialog(url: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Use the demo catalog?") },
        text = {
            Text(
                "QuestShelf forgets the address $url and shows the built-in demo catalog. Downloads of titles that are " +
                    "not in the demo stay on the Downloads page. You can type your address again in Settings.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = { PrimaryButton(onClick = onConfirm) { Text("Use demo catalog") } },
        dismissButton = { QuietButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CenteredMessage(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().padding(bottom = 48.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) { content() }
    }
}

@Composable
private fun SortMenu(current: SortBy, shownAs: String, onSelect: (SortBy) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        SecondaryButton(onClick = { open = true }) { Text("Sort: $shownAs") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SortBy.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onSelect(option)
                        open = false
                    },
                    modifier = Modifier.height(TargetHeight),
                )
            }
        }
    }
}

@Composable
private fun GameCard(
    game: Game,
    versions: Map<String, Long>,
    archived: Map<String, Long>,
    /** Ids of newer entries that are not offered as updates ([statusOf]). */
    notOffered: Set<String>,
    /** This title's archive record, if it is archived. */
    record: ArchivedApp?,
    /** Shown instead of "Installed" / "Not installed" while no list of installed apps is known ([unknownInstallLabel]). */
    unknownLabel: String?,
    onClick: () -> Unit,
) {
    val container = LocalContainer.current
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val taskState = tasks[game.id]?.state

    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column {
            Box {
                GameArt(game, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                // A running task shows on the art's bottom edge, visible from a distance.
                if (taskState != null && taskState.isBusy) {
                    val fraction = measuredFraction(taskState)
                    val edge = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)
                    if (fraction != null) ProgressBar(fraction, edge, height = 6.dp) else BusyBar(edge, height = 6.dp)
                }
            }
            Column(Modifier.padding(12.dp)) {
                Text(
                    game.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOf(game.developer, if (game.totalBytes > 0) formatBytes(game.totalBytes) else "")
                        .filter { it.isNotBlank() }
                        .joinToString("  ·  "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                // From the task, not only its state: a stop waiting for Android's answer is not "Confirm install".
                val taskLabel = shortTaskLabel(tasks[game.id])
                val (label, color) = when {
                    taskState is TaskState.Failed -> taskLabel.orEmpty() to MaterialTheme.colorScheme.error
                    taskLabel != null -> taskLabel to MaterialTheme.colorScheme.primary
                    else -> {
                        val installStatus = statusOf(game, versions, archived, notOffered)
                        val archivedNow = installStatus == InstallStatus.Archived || installStatus == InstallStatus.ArchivedCatalogOlder
                        if (unknownLabel != null && !archivedNow) {
                            // No list of installed apps is known yet: say that rather than guess.
                            unknownLabel to MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            when (installStatus) {
                                InstallStatus.Installed -> "Installed" to MaterialTheme.colorScheme.secondary
                                InstallStatus.UpdateAvailable -> "Update available" to MaterialTheme.colorScheme.tertiary
                                InstallStatus.NotInstalled -> "Not installed" to MaterialTheme.colorScheme.onSurfaceVariant
                                InstallStatus.Archived, InstallStatus.ArchivedCatalogOlder ->
                                    // statusOf only says Archived when there is a record.
                                    (record?.let(::archivedStatusLabel) ?: "Archived") to MaterialTheme.colorScheme.primary
                            }
                        }
                    }
                }
                Text(label, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
