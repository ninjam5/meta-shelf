package dev.questshelf.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.RestoreOption
import dev.questshelf.archive.archivedNotes
import dev.questshelf.archive.archivedSections
import dev.questshelf.archive.archivedSummary
import dev.questshelf.archive.notInCatalogText
import dev.questshelf.archive.restoreOption
import dev.questshelf.data.Game
import dev.questshelf.install.InstalledApp
import dev.questshelf.launchReporting
import dev.questshelf.privileged.HelperState
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.uninstallProblem
import dev.questshelf.util.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val AppsColor = Color(0xFF7CC4FF)
private val DownloadsColor = Color(0xFFFFC56B)
private val OtherColor = Color(0xFF8A94A3)
private val FreeColor = Color(0xFF2A323C)

/** Something the user asked to delete, waiting for a yes or no. */
private sealed interface PendingDelete {
    data class Apps(val apps: List<InstalledApp>, val bytes: Long) : PendingDelete
    data class Download(val folder: String, val title: String, val bytes: Long) : PendingDelete
    data class Leftover(val packageName: String, val bytes: Long) : PendingDelete
}

/** An archive-mode action waiting for a yes or no. */
private sealed interface PendingArchive {
    /** Archive [app]; [bytes] is about how much that frees. */
    data class Archive(val app: InstalledApp, val bytes: Long) : PendingArchive

    /** Delete what [record] kept. */
    data class DeleteKept(val record: ArchivedApp) : PendingArchive

    /** [action] ("Archiving", ...) needs the helper, which is not connected. */
    data class NeedsHelper(val action: String) : PendingArchive
}

/** [onOpenHelperSetup] goes to the archive helper's setup (on the Settings page). */
@Composable
fun StorageScreen(onOpenHelperSetup: () -> Unit = {}) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val snapshot by container.storage.snapshot.collectAsStateWithLifecycle()
    val apps by container.installedApps.apps.collectAsStateWithLifecycle()
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val catalog by container.catalog.state.collectAsStateWithLifecycle()
    val archived by container.archive.archived.collectAsStateWithLifecycle()
    val busy by container.archive.busy.collectAsStateWithLifecycle()
    val helperState by container.helper.state.collectAsStateWithLifecycle()

    var query by rememberSaveable { mutableStateOf("") }
    var sortBySize by rememberSaveable { mutableStateOf(true) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var pending by remember { mutableStateOf<PendingDelete?>(null) }
    var pendingArchive by remember { mutableStateOf<PendingArchive?>(null) }
    val helperReady = helperState == HelperState.Connected

    // Measure again whenever the set of apps or downloads changes, and when coming back to the app.
    LaunchedEffect(apps, tasks.size) { container.storage.refresh() }
    LifecycleResumeEffect(Unit) {
        container.storage.refresh()
        onPauseOrDispose { }
    }
    // Drop ticks for apps that are gone.
    LaunchedEffect(apps) {
        val present = apps.map { it.packageName }.toSet()
        selected = selected.filter { it in present }.toSet()
    }

    val sizes = snapshot?.appSizes.orEmpty()
    val shown = remember(apps, sizes, query, sortBySize) {
        val filtered = if (query.isBlank()) apps else apps.filter {
            it.label.contains(query.trim(), ignoreCase = true) || it.packageName.contains(query.trim(), ignoreCase = true)
        }
        if (sortBySize) filtered.sortedByDescending { sizes[it.packageName]?.totalBytes ?: 0L } else filtered
    }
    val largest = sizes.values.maxOfOrNull { it.totalBytes } ?: 0L
    val selectedApps = apps.filter { it.packageName in selected }
    val selectedBytes = selectedApps.sumOf { sizes[it.packageName]?.totalBytes ?: 0L }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(top = 20.dp, bottom = 24.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Storage",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    IconButton(onClick = { container.storage.refresh() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Measure again")
                    }
                }
            }

            item {
                val current = snapshot
                if (current == null) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    UsageCard(current)
                }
            }

            if (snapshot?.exactSizes == false) {
                item {
                    Banner(
                        text = "Sizes are estimates: the app itself plus its game data files. Save data is not " +
                            "counted. Allow usage access to see exact sizes.",
                        actionLabel = "Allow",
                        onAction = { openSystemScreen(context, container, SystemScreen.UsageAccess) },
                    )
                }
            }

            val downloads = snapshot?.downloads.orEmpty()
            if (downloads.isNotEmpty()) {
                item { SectionTitle("Downloaded files", Modifier.padding(top = 8.dp)) }
                item {
                    Text(
                        "Files that were downloaded but not installed yet. Deleting them does not remove any installed game.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(downloads, key = { "download:" + it.name }) { folder ->
                    val title = catalog.catalog?.games?.firstOrNull { it.safeId == folder.name }?.title ?: folder.name
                    CleanupRow(
                        title = title,
                        detail = formatBytes(folder.bytes),
                        onDelete = { pending = PendingDelete.Download(folder.name, title, folder.bytes) },
                    )
                }
            }

            val leftovers = snapshot?.leftovers.orEmpty()
            if (leftovers.isNotEmpty()) {
                item { SectionTitle("Leftover game data", Modifier.padding(top = 8.dp)) }
                item {
                    Text(
                        "Data files in Android/obb that belong to apps which are no longer installed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(leftovers, key = { "leftover:" + it.packageName }) { item ->
                    CleanupRow(
                        title = item.packageName,
                        detail = formatBytes(item.bytes),
                        onDelete = { pending = PendingDelete.Leftover(item.packageName, item.bytes) },
                    )
                }
            }

            // Confirmed archives and unconfirmed ones are headed and described apart (archivedSections).
            for (section in archivedSections(archived)) {
                item(key = "archived-title:" + section.title) { SectionTitle(section.title, Modifier.padding(top = 8.dp)) }
                item(key = "archived-intro:" + section.title) {
                    Text(
                        section.intro,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(section.records, key = { "archived:" + it.packageName }) { record ->
                    val games = catalog.catalog?.games.orEmpty()
                    val option = remember(record, games) { restoreOption(record, games) }
                    ArchivedRow(
                        record = record,
                        option = option,
                        restoreLabel = (option as? RestoreOption.Available)?.game?.let { shortTaskLabel(tasks[it.id]?.state) },
                        busy = record.packageName in busy,
                        onRestore = { game -> container.tasks.start(game) },
                        onDeleteKept = {
                            pendingArchive = if (helperReady) {
                                PendingArchive.DeleteKept(record)
                            } else {
                                PendingArchive.NeedsHelper("Deleting kept data")
                            }
                        },
                    )
                }
            }

            item {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("Installed games and apps", Modifier.weight(1f))
                    FilterChip(selected = sortBySize, onClick = { sortBySize = true }, label = { Text("Largest first") })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = !sortBySize, onClick = { sortBySize = false }, label = { Text("A to Z") })
                }
            }
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Find an installed app") },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    shape = RoundedCornerShape(28.dp),
                )
            }
            if (shown.isEmpty()) {
                item {
                    Text(
                        if (apps.isEmpty()) "No sideloaded or store apps found." else "No installed app matches.",
                        modifier = Modifier.padding(vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(shown, key = { "app:" + it.packageName }) { app ->
                AppRow(
                    app = app,
                    size = sizes[app.packageName],
                    largest = largest,
                    checked = app.packageName in selected,
                    onCheckedChange = { on ->
                        selected = if (on) selected + app.packageName else selected - app.packageName
                    },
                    onOpen = { container.installedApps.launch(app.packageName) },
                    onUninstall = {
                        pending = PendingDelete.Apps(listOf(app), sizes[app.packageName]?.totalBytes ?: 0L)
                    },
                    archiving = app.packageName in busy,
                    onArchive = {
                        pendingArchive = if (helperReady) {
                            PendingArchive.Archive(app, sizes[app.packageName]?.let { it.appBytes + it.obbBytes } ?: 0L)
                        } else {
                            PendingArchive.NeedsHelper("Archiving")
                        }
                    },
                )
            }
        }

        if (selectedApps.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${selectedApps.size} selected  ·  frees about ${formatBytes(selectedBytes)}",
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    TextButton(onClick = { selected = emptySet() }) { Text("Clear") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { pending = PendingDelete.Apps(selectedApps, selectedBytes) }) {
                        Text("Uninstall selected")
                    }
                }
            }
        }
    }

    pending?.let { request ->
        ConfirmDelete(
            request = request,
            onDismiss = { pending = null },
            onConfirm = {
                pending = null
                val failure = when (request) {
                    is PendingDelete.Apps -> "Could not finish uninstalling"
                    is PendingDelete.Download -> "Could not delete the download of ${request.title}"
                    is PendingDelete.Leftover -> "Could not delete the leftover data of ${request.packageName}"
                }
                container.scope.launchReporting(container.notices, failure) {
                    try {
                        when (request) {
                            is PendingDelete.Apps -> {
                                // One at a time: the system asks for confirmation on each.
                                for (app in request.apps) {
                                    val result = container.apkInstaller.uninstall(app.packageName)
                                    uninstallProblem(app.label, result)?.let(container.notices::show)
                                }
                            }
                            is PendingDelete.Download -> container.tasks.deleteDownloadFolder(request.folder)
                            is PendingDelete.Leftover -> container.storage.deleteLeftover(request.packageName)
                        }
                    } finally {
                        container.storage.refresh()
                    }
                }
                if (request is PendingDelete.Apps) selected = emptySet()
            },
        )
    }

    pendingArchive?.let { request ->
        ConfirmArchiveAction(
            request = request,
            onDismiss = { pendingArchive = null },
            onConfirm = {
                pendingArchive = null
                when (request) {
                    is PendingArchive.Archive -> {
                        selected = selected - request.app.packageName
                        container.scope.launchReporting(container.notices, "Could not archive ${request.app.label}") {
                            container.notices.show(container.archive.archive(request.app.packageName).message)
                        }
                    }
                    is PendingArchive.DeleteKept -> {
                        container.scope.launchReporting(
                            container.notices,
                            "Could not delete the kept data of ${request.record.label}",
                        ) {
                            container.notices.show(container.archive.deleteKeptData(request.record.packageName).message)
                        }
                    }
                    is PendingArchive.NeedsHelper -> onOpenHelperSetup()
                }
            },
        )
    }
}

@Composable
private fun UsageCard(snapshot: StorageSnapshot) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    formatBytes(snapshot.usedBytes),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "used of ${formatBytes(snapshot.totalBytes)}",
                    modifier = Modifier.weight(1f).padding(bottom = 4.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "${formatBytes(snapshot.freeBytes)} free",
                    modifier = Modifier.padding(bottom = 4.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Spacer(Modifier.height(14.dp))

            val segments = listOf(
                Triple("Games and apps", snapshot.appsBytes, AppsColor),
                Triple("Downloads", snapshot.downloadsBytes, DownloadsColor),
                Triple("System and other", snapshot.otherBytes, OtherColor),
                Triple("Free", snapshot.freeBytes, FreeColor),
            )
            val total = segments.sumOf { it.second }.coerceAtLeast(1L)
            Row(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(11.dp))) {
                segments.filter { it.second > 0 }.forEach { (_, bytes, color) ->
                    // Keep tiny segments visible as a sliver.
                    val weight = (bytes.toFloat() / total).coerceAtLeast(0.006f)
                    Box(Modifier.weight(weight).fillMaxHeight().background(color))
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                segments.forEach { (label, bytes, color) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(formatBytes(bytes), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanupRow(title: String, detail: String, onDelete: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
            OutlinedButton(onClick = onDelete) { Text("Delete") }
        }
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    size: AppSize?,
    largest: Long,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onUninstall: () -> Unit,
    archiving: Boolean,
    onArchive: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = checked, onCheckedChange = onCheckedChange)
            AppIcon(app.packageName, Modifier.size(52.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        app.label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (size != null) {
                        Text(
                            (if (size.exact) "" else "about ") + formatBytes(size.totalBytes),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                // How big this app is next to the biggest one.
                val fraction = if (size != null && largest > 0) (size.totalBytes.toFloat() / largest).coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(FreeColor)) {
                    Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(AppsColor))
                }
                Spacer(Modifier.height(6.dp))
                val breakdown = size?.let { sizeBreakdown(it) }.orEmpty().ifEmpty { app.packageName }
                Text(breakdown, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            if (archiving) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Archiving", color = muted)
            } else {
                TextButton(onClick = onOpen) { Text("Open") }
                OutlinedButton(onClick = onArchive) { Text("Archive") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = onUninstall) { Text("Uninstall") }
            }
        }
    }
}

@Composable
private fun ArchivedRow(
    record: ArchivedApp,
    option: RestoreOption,
    /** What the running restore is doing ("Downloading 40%"), or null. */
    restoreLabel: String?,
    busy: Boolean,
    onRestore: (Game) -> Unit,
    onDeleteKept: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            ArchivedIcon(record.packageName, Modifier.size(52.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    record.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(archivedSummary(record), style = MaterialTheme.typography.bodySmall, color = muted)
                val notes = archivedNotes(record) + when (option) {
                    is RestoreOption.Available -> emptyList()
                    is RestoreOption.CatalogOlder -> listOf(olderCatalogText(option.catalogVersion, option.archivedVersion))
                    RestoreOption.NotInCatalog -> listOf(notInCatalogText(record))
                }
                notes.forEach { note ->
                    Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
            }
            Spacer(Modifier.width(12.dp))
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Deleting", color = muted)
            } else {
                if (option is RestoreOption.Available) {
                    if (restoreLabel != null) {
                        Text(restoreLabel, color = MaterialTheme.colorScheme.primary)
                    } else {
                        Button(onClick = { onRestore(option.game) }) { Text("Restore") }
                    }
                    Spacer(Modifier.width(8.dp))
                }
                OutlinedButton(onClick = onDeleteKept) { Text("Delete kept data") }
            }
        }
    }
}

/** The icon saved when the app was archived, or the usual empty tile. */
@Composable
private fun ArchivedIcon(packageName: String, modifier: Modifier = Modifier) {
    val container = LocalContainer.current
    val icon by produceState<ImageBitmap?>(initialValue = null, packageName) {
        value = withContext(Dispatchers.IO) {
            // Only a picture: if the saved copy cannot be read, the empty tile is shown.
            runCatching {
                container.archive.iconFile(packageName)?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }
            }.getOrNull()
        }
    }
    val shape = RoundedCornerShape(12.dp)
    val bitmap = icon
    if (bitmap != null) {
        Image(bitmap = bitmap, contentDescription = null, modifier = modifier.clip(shape))
    } else {
        Box(modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

/** What an app row says under its name: the parts of its size, leaving out parts that are 0. Empty if all are. */
internal fun sizeBreakdown(size: AppSize): String {
    val parts = if (size.exact) {
        listOf("App" to size.appBytes, "Saves and data" to size.dataBytes)
    } else {
        listOf("App" to size.appBytes, "Game data" to size.obbBytes)
    }
    return parts.filter { it.second > 0 }.joinToString("  ·  ") { (label, bytes) -> "$label ${formatBytes(bytes)}" }
}

/** The names of the apps to uninstall, one per line; after [MAX_NAMES_SHOWN] the rest are counted. */
internal fun appNameList(labels: List<String>): String {
    val shown = if (labels.size > MAX_NAMES_SHOWN) labels.take(MAX_NAMES_SHOWN - 1) else labels
    val rest = labels.size - shown.size
    return (shown.map { "•  $it" } + if (rest > 0) listOf("•  and $rest more") else emptyList()).joinToString("\n")
}

private const val MAX_NAMES_SHOWN = 6

@Composable
private fun ConfirmDelete(request: PendingDelete, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val (title, body, action) = when (request) {
        is PendingDelete.Apps -> {
            val single = request.apps.size == 1
            val what = if (single) request.apps.first().label else "${request.apps.size} apps"
            val names = if (single) "" else appNameList(request.apps.map { it.label }) + "\n\n"
            Triple(
                "Uninstall $what?",
                names +
                    "This frees about ${formatBytes(request.bytes)}. Saves stored on the headset are deleted with the " +
                    "app. Saves that a game syncs to the cloud are not affected. The system will ask you to confirm" +
                    (if (single) "." else " each one."),
                "Uninstall",
            )
        }
        is PendingDelete.Download -> Triple(
            "Delete the download of ${request.title}?",
            "This frees ${formatBytes(request.bytes)}. Nothing that is installed is touched. You can download it again later.",
            "Delete",
        )
        is PendingDelete.Leftover -> Triple(
            "Delete leftover data?",
            "This deletes ${formatBytes(request.bytes)} from Android/obb/${request.packageName}. The app it belonged " +
                "to is not installed. If you reinstall it, these files have to be downloaded again.",
            "Delete",
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { Button(onClick = onConfirm) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Keep") } },
    )
}

@Composable
private fun ConfirmArchiveAction(request: PendingArchive, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val (title, body, action) = when (request) {
        is PendingArchive.Archive -> Triple("Archive ${request.app.label}?", archiveDialogText(request.bytes), "Archive")
        is PendingArchive.DeleteKept -> Triple(
            "Delete the kept data of ${request.record.label}?",
            deleteKeptDialogText(request.record.label),
            "Delete",
        )
        is PendingArchive.NeedsHelper -> Triple(
            "${request.action} needs the archive helper",
            NEEDS_HELPER_TEXT,
            "Set up the helper",
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = { Button(onClick = onConfirm) { Text(action) } },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (request is PendingArchive.DeleteKept) "Keep" else "Cancel") }
        },
    )
}

private const val NEEDS_HELPER_TEXT =
    "Archiving a game (removing it but keeping its saves on the headset), and deleting what an archived game " +
        "kept, only work through the archive helper. You set it up once with a PC, and it is not connected " +
        "now. Without it you can still uninstall normally, but that deletes the saves."

/** What the archive confirmation says: what goes, what stays, how to bring it back, and the risk. */
internal fun archiveDialogText(bytes: Long): String {
    val frees = if (bytes > 0) " This frees about ${formatBytes(bytes)}." else ""
    return "Removed: the app and its large game files.$frees\n\n" +
        "Kept: its save data, on the headset.\n\n" +
        "To bring it back, reinstall the same or a newer version from the same publisher, for example with " +
        "Restore. Some games may ask you to sign in again.\n\n" +
        "Archiving has not been tried on every headset software version yet. Try it first with a game whose " +
        "saves you could afford to lose."
}

/** What the "Delete kept data" confirmation says. */
internal fun deleteKeptDialogText(label: String): String =
    "This deletes the saves and other data that $label kept on the headset when it was archived. They will be " +
        "gone for good, and reinstalling $label starts it fresh. Saves that the game synced to the cloud are not " +
        "affected."
