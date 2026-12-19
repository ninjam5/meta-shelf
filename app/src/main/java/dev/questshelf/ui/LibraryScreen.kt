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
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.archivedStatusLabel
import dev.questshelf.data.Game
import dev.questshelf.search.SearchIndex
import dev.questshelf.tasks.TaskState
import dev.questshelf.util.formatBytes

private enum class SortBy(val label: String) {
    Relevance("Best match"),
    Name("Name"),
    Size("Size"),
    Updated("Recently updated"),
}

private enum class StatusFilter(val label: String) {
    Installed("Installed"),
    NotInstalled("Not installed"),
    Updates("Updates"),
}

@Composable
fun LibraryScreen(onOpen: (Game) -> Unit) {
    val container = LocalContainer.current
    val state by container.catalog.state.collectAsStateWithLifecycle()
    val versions by container.installedApps.versions.collectAsStateWithLifecycle()
    val archived = rememberArchivedVersions()
    val archivedRecords = rememberArchivedRecords()

    var query by rememberSaveable { mutableStateOf("") }
    var genre by rememberSaveable { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf<StatusFilter?>(null) }
    var sort by rememberSaveable { mutableStateOf(SortBy.Relevance) }

    val games = state.catalog?.games.orEmpty()
    val index = remember(games) { SearchIndex(games) }
    val genres = remember(games) { games.flatMap { it.genres }.distinct().sorted() }

    val results = remember(index, query, genre, status, sort, versions, archived) {
        var list = index.search(query)
        genre?.let { wanted -> list = list.filter { wanted in it.genres } }
        status?.let { wanted ->
            list = list.filter { game ->
                when (statusOf(game, versions, archived)) {
                    // An archived title is not installed; its saves just wait on the headset.
                    InstallStatus.NotInstalled, InstallStatus.Archived, InstallStatus.ArchivedCatalogOlder ->
                        wanted == StatusFilter.NotInstalled
                    InstallStatus.Installed -> wanted == StatusFilter.Installed
                    InstallStatus.UpdateAvailable -> wanted == StatusFilter.Updates || wanted == StatusFilter.Installed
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

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("Search ${games.size} titles") },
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
            SortMenu(sort, onSelect = { sort = it })
            IconButton(onClick = { container.catalog.refresh() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "Reload catalog")
            }
        }

        Spacer(Modifier.height(8.dp))
        InstallPermissionBanner()
        state.error?.let {
            Spacer(Modifier.height(8.dp))
            Banner(text = it, isError = true)
        }

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            items(StatusFilter.entries) { item ->
                FilterChip(
                    selected = status == item,
                    onClick = { status = if (status == item) null else item },
                    label = { Text(item.label) },
                )
            }
            items(genres) { item ->
                FilterChip(
                    selected = genre == item,
                    onClick = { genre = if (genre == item) null else item },
                    label = { Text(item) },
                )
            }
        }

        when {
            state.loading && games.isEmpty() -> CenteredMessage { CircularProgressIndicator() }
            games.isEmpty() -> CenteredMessage {
                Text(
                    "The library is empty. Set a catalog address in Settings.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            results.isEmpty() -> CenteredMessage {
                Text("Nothing matches your search.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 230.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(results, key = { it.id }) { game ->
                    GameCard(game, versions, archived, archivedRecords[game.packageName], onClick = { onOpen(game) })
                }
            }
        }
    }
}

@Composable
private fun CenteredMessage(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun SortMenu(current: SortBy, onSelect: (SortBy) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("Sort: ${current.label}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SortBy.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onSelect(option)
                        open = false
                    },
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
    /** This title's archive record, if it is archived. */
    record: ArchivedApp?,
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
            GameArt(game, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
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
                val taskLabel = shortTaskLabel(taskState)
                val (label, color) = when {
                    taskState is TaskState.Failed -> "Failed" to MaterialTheme.colorScheme.error
                    taskLabel != null -> taskLabel to MaterialTheme.colorScheme.primary
                    else -> when (statusOf(game, versions, archived)) {
                        InstallStatus.Installed -> "Installed" to MaterialTheme.colorScheme.secondary
                        InstallStatus.UpdateAvailable -> "Update available" to MaterialTheme.colorScheme.tertiary
                        InstallStatus.NotInstalled -> "Not installed" to MaterialTheme.colorScheme.onSurfaceVariant
                        InstallStatus.Archived, InstallStatus.ArchivedCatalogOlder ->
                            // statusOf only says Archived when there is a record.
                            (record?.let(::archivedStatusLabel) ?: "Archived") to MaterialTheme.colorScheme.primary
                    }
                }
                Text(label, style = MaterialTheme.typography.labelMedium, color = color)
            }
        }
    }
}
