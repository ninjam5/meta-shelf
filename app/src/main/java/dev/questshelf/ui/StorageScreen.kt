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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.AppServices
import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.RestoreOption
import dev.questshelf.archive.archiveProgressFraction
import dev.questshelf.archive.archiveProgressText
import dev.questshelf.archive.archivedNotes
import dev.questshelf.archive.archivedSections
import dev.questshelf.archive.archivedSummary
import dev.questshelf.archive.notInCatalogText
import dev.questshelf.archive.olderCatalogText
import dev.questshelf.archive.restoreOption
import dev.questshelf.data.Game
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.LedgerSource
import dev.questshelf.install.listNotCheckedProblem
import dev.questshelf.launchReporting
import dev.questshelf.privileged.HelperState
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.uninstallProblem
import dev.questshelf.util.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val AppsColor = Color(0xFF7CC4FF)
private val DownloadsColor = Color(0xFFFFC56B)
private val OtherColor = Color(0xFF8A94A3)
private val FreeColor = Color(0xFF2A323C)

/** Something the user asked to delete, waiting for a yes or no. */
private sealed interface PendingDelete {
    /** [bytes] is how much uninstalling frees, or null when the sizes are not known yet. */
    data class Apps(val apps: List<InstalledApp>, val bytes: Long?) : PendingDelete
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

/** "Uninstalling 2 of 5: Orbit Golf" while several uninstalls run one after another. */
private data class UninstallRun(val index: Int, val of: Int, val label: String)

/**
 * Starts archiving [packageName] (shown as [label]) and reports the outcome as a notice of the
 * kind the outcome is ([archiveNoticeKind]): a success is not shown as a problem. The list of
 * installed apps may have failed its latest check while the dialog was open: then it says why and
 * does nothing.
 */
internal fun startArchive(container: AppServices, packageName: String, label: String) {
    whenListChecked(container, "archive $label") {
        container.scope.launchReporting(container.notices, "Could not archive $label") {
            val result = container.archive.archive(packageName)
            container.notices.post(result.message, archiveNoticeKind(result))
        }
    }
}

/** The task downloading into the download folder [folder], if there is one. */
private fun taskForFolder(tasks: Map<String, GameTask>, folder: String): GameTask? =
    tasks.values.firstOrNull { it.game.safeId == folder }

/** [onOpenHelperSetup] goes to the archive helper's setup (on the Settings page). */
@Composable
fun StorageScreen(onOpenHelperSetup: () -> Unit = {}) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by container.storage.snapshot.collectAsStateWithLifecycle()
    val measuring by container.storage.measuringNow.collectAsStateWithLifecycle()
    // The ledger, for display: rows can show the saved list at once. Archive and leftover deletes
    // decide from a fresh scan themselves (ArchiveManager, StorageRepository).
    val ledger by container.installedApps.ledger.collectAsStateWithLifecycle()
    val apps = remember(ledger.entries) {
        ledger.entries.map { InstalledApp(it.packageName, it.label, it.versionName, it.versionCode) }
    }
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val catalog by container.catalog.state.collectAsStateWithLifecycle()
    val archived by container.archive.archived.collectAsStateWithLifecycle()
    val busy by container.archive.busy.collectAsStateWithLifecycle()
    val progress by container.archive.progress.collectAsStateWithLifecycle()
    val helperState by container.helper.state.collectAsStateWithLifecycle()

    var query by rememberSaveable { mutableStateOf("") }
    var sortBySize by rememberSaveable { mutableStateOf(true) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var pending by remember { mutableStateOf<PendingDelete?>(null) }
    var pendingArchive by remember { mutableStateOf<PendingArchive?>(null) }
    // Rows being deleted right now ("download:<folder>", "leftover:<package>"), and a running uninstall of several.
    var deleting by remember { mutableStateOf(setOf<String>()) }
    var uninstalling by remember { mutableStateOf<UninstallRun?>(null) }
    // The app whose uninstall the system is asked about now, and the apps Android said are
    // uninstalled, each with the scan time of the list then shown: its row says so until the list is
    // scanned again (and if that scan still lists it, its buttons come back).
    var uninstallingNow by remember { mutableStateOf<String?>(null) }
    var uninstalledAt by remember { mutableStateOf(mapOf<String, Long?>()) }
    val helperReady = helperState == HelperState.Connected
    val listState = rememberLazyListState()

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
    // Null when a selected app has no measured size yet: then no amount is claimed.
    val selectedBytes = if (selectedApps.all { it.packageName in sizes }) selectedApps.sumOf { sizes.getValue(it.packageName).totalBytes } else null
    val games = catalog.catalog?.games.orEmpty()
    // Archives running for an app that is no longer listed (Android removed it part way) and has no
    // record yet: shown on their own row until the result, instead of vanishing.
    val archivingGone = progress.filter { (pkg, work) ->
        work.work == ArchiveWork.Archiving && apps.none { it.packageName == pkg } && archived.none { it.packageName == pkg }
    }
    val downloads = snapshot?.downloads.orEmpty()
    val leftovers = snapshot?.leftovers.orEmpty()
    val sections = archivedSections(archived)

    // Where each section starts in the list, for the jump buttons.
    val jumps = mutableListOf<Pair<String, Int>>()
    var index = 2 // the usage card and the jump row come first
    if (snapshot?.exactSizes == false) index++
    if (snapshot != null && downloads.isEmpty() && leftovers.isEmpty()) index++
    if (downloads.isNotEmpty()) {
        jumps += "Downloads" to index
        index += 2 + downloads.size
    }
    if (leftovers.isNotEmpty()) {
        jumps += "Leftovers" to index
        index += 2 + leftovers.size
    }
    index += archivingGone.size
    if (sections.isNotEmpty()) jumps += "Archived" to index
    index += sections.sumOf { 2 + it.records.size }
    jumps += "Installed" to index

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Storage", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                InstalledScanLine()
            }
            Box(Modifier.size(TargetHeight), contentAlignment = Alignment.Center) {
                if (measuring || ledger.scanning) {
                    Spinner(Modifier.size(24.dp).testTag("storage-refreshing"))
                } else {
                    IconButton(
                        onClick = {
                            container.installedApps.refresh()
                            container.storage.refresh()
                        },
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Scan and measure again")
                    }
                }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
        ) {
            item(key = "usage") {
                val current = snapshot
                if (current == null) {
                    Box(Modifier.fillMaxWidth().height(150.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Spinner(Modifier.size(36.dp))
                            Spacer(Modifier.height(12.dp))
                            Text(MEASURING_TEXT, style = MaterialTheme.typography.titleMedium)
                            Quip(QuipSituation.MeasuringStorage, key = "storage")
                        }
                    }
                } else {
                    UsageCard(current, measuring)
                }
            }
            item(key = "jump") {
                JumpButtons(jumps, onJump = { target -> scope.launch { listState.animateScrollToItem(target) } })
            }

            if (snapshot?.exactSizes == false) {
                item(key = "estimates") {
                    Banner(
                        text = "Sizes are estimates: the app itself plus its game data files. Save data is not " +
                            "counted. Allow usage access to see exact sizes.",
                        actionLabel = "Allow",
                        onAction = { openSystemScreen(context, container, SystemScreen.UsageAccess) },
                    )
                }
            }

            if (snapshot != null && downloads.isEmpty() && leftovers.isEmpty()) {
                item(key = "tidy") {
                    // Leftovers are only looked for once the installed apps were checked: no "nothing to clean up" before.
                    // ... and only by a measurement made with that list that has finished.
                    val empty = cleanupEmpty(ledger.source, measuring, measuredWithList = snapshot?.appSizes?.isNotEmpty() == true)
                    Column {
                        Text(
                            empty.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (empty.mayJoke) Quip(QuipSituation.StorageTidy, key = "tidy")
                    }
                }
            }

            if (downloads.isNotEmpty()) {
                item(key = "downloads-title") { SectionTitle("Downloaded files", Modifier.padding(top = 8.dp)) }
                item(key = "downloads-intro") {
                    Text(
                        "Files that were downloaded but not installed yet. Deleting them does not remove any installed game.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(downloads, key = { "download:" + it.name }) { folder ->
                    val task = taskForFolder(tasks, folder.name)
                    val title = games.firstOrNull { it.safeId == folder.name }?.title ?: task?.game?.title
                    // What is offered follows the folder's task: no Delete while the install uses it.
                    val offer = folderOffer(task)
                    CleanupRow(
                        title = title ?: folder.name,
                        note = listOfNotNull(if (title == null) "(not in your library)" else null, offer.status)
                            .joinToString("  ·  ").ifEmpty { null },
                        detail = formatBytes(folder.bytes),
                        deleting = "download:${folder.name}" in deleting,
                        busy = offer.busy,
                        whyNoDelete = offer.whyNoDelete,
                        onDelete = if (offer.canDelete) {
                            { pending = PendingDelete.Download(folder.name, title ?: folder.name, folder.bytes) }
                        } else {
                            null
                        },
                    )
                }
            }

            if (leftovers.isNotEmpty()) {
                item(key = "leftovers-title") { SectionTitle("Leftover game data", Modifier.padding(top = 8.dp)) }
                item(key = "leftovers-intro") {
                    Text(
                        "Data files in Android/obb that belong to apps which are no longer installed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(leftovers, key = { "leftover:" + it.packageName }) { item ->
                    val name = games.firstOrNull { it.packageName == item.packageName }?.title
                        ?: archived.firstOrNull { it.packageName == item.packageName }?.label
                    CleanupRow(
                        title = item.packageName,
                        note = name?.let { "Game data of $it" },
                        detail = formatBytes(item.bytes),
                        deleting = "leftover:${item.packageName}" in deleting,
                        onDelete = { pending = PendingDelete.Leftover(item.packageName, item.bytes) },
                    )
                }
            }

            items(archivingGone.entries.toList(), key = { "archiving:" + it.key }) { (_, work) ->
                ArchivingRow(archiveProgressText(work), archiveProgressFraction(work))
            }

            // Confirmed archives and unconfirmed ones are headed and described apart (archivedSections).
            for (section in sections) {
                item(key = "archived-title:" + section.title) { SectionTitle(section.title, Modifier.padding(top = 8.dp)) }
                item(key = "archived-intro:" + section.title) {
                    Text(
                        section.intro,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(section.records, key = { "archived:" + it.packageName }) { record ->
                    val option = remember(record, games) { restoreOption(record, games) }
                    val restoreTask = (option as? RestoreOption.Available)?.game?.let { tasks[it.id] }
                    ArchivedRow(
                        record = record,
                        option = option,
                        restoreTask = restoreTask,
                        work = progress[record.packageName],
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

            item(key = "installed-title") {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("Installed games and apps", Modifier.weight(1f))
                    FilterChip(
                        selected = sortBySize,
                        onClick = { sortBySize = true },
                        label = { Text("Largest first") },
                        modifier = Modifier.height(40.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    FilterChip(
                        selected = !sortBySize,
                        onClick = { sortBySize = false },
                        label = { Text("A to Z") },
                        modifier = Modifier.height(40.dp),
                    )
                }
            }
            item(key = "installed-search") {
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
                item(key = "installed-empty") {
                    val text = when {
                        apps.isNotEmpty() -> "No installed app matches."
                        // Never "no apps" while the list is still being read.
                        ledger.scanning || ledger.source == LedgerSource.None -> "Looking for installed apps…"
                        ledger.source == LedgerSource.ScanFailed ->
                            "The list of installed apps could not be read; the line at the top says why."
                        else -> "No sideloaded or store apps found."
                    }
                    Column(Modifier.padding(vertical = 16.dp)) {
                        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (apps.isEmpty() && ledger.scanning) Quip(QuipSituation.ScanningInstalled, key = "scan")
                    }
                }
            }
            items(shown, key = { "app:" + it.packageName }) { app ->
                AppRow(
                    app = app,
                    size = sizes[app.packageName],
                    missingSize = missingSizeText(measuring, ledger.scanning, ledger.source),
                    uninstall = when {
                        uninstallingNow == app.packageName -> UninstallMark.Uninstalling
                        app.packageName in uninstalledAt && uninstalledAt[app.packageName] == ledger.scannedAt -> UninstallMark.Uninstalled
                        else -> null
                    },
                    largest = largest,
                    checked = app.packageName in selected,
                    onCheckedChange = { on ->
                        selected = if (on) selected + app.packageName else selected - app.packageName
                    },
                    onOpen = { openApp(container, app.packageName, app.label) },
                    // The rows may be the saved list: acting waits for a check of this run, and says so.
                    onUninstall = {
                        whenListChecked(container, "uninstall ${app.label}") {
                            pending = PendingDelete.Apps(listOf(app), sizes[app.packageName]?.totalBytes)
                        }
                    },
                    archiving = progress[app.packageName]?.takeIf { it.work == ArchiveWork.Archiving },
                    onArchive = {
                        whenListChecked(container, "archive ${app.label}") {
                            pendingArchive = if (helperReady) {
                                PendingArchive.Archive(app, sizes[app.packageName]?.let { it.appBytes + it.obbBytes } ?: 0L)
                            } else {
                                PendingArchive.NeedsHelper("Archiving")
                            }
                        }
                    },
                )
            }
        }

        val run = uninstalling
        if (run != null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    // Plain: the user has to answer the system prompt.
                    Text(
                        "Uninstalling ${run.index} of ${run.of}: ${run.label}. Confirm in the system prompt.",
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(Modifier.height(8.dp))
                    ProgressBar((run.index - 1).toFloat() / run.of, Modifier.fillMaxWidth())
                }
            }
        } else if (selectedApps.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${selectedApps.size} selected  ·  " +
                            (selectedBytes?.takeIf { it > 0 }?.let { "frees about ${formatBytes(it)}" } ?: "size not known yet"),
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    QuietButton(onClick = { selected = emptySet() }) { Text("Clear") }
                    Spacer(Modifier.width(DangerGap))
                    // It only opens the confirmation; the filled red button is the dialog's (rule 20).
                    DangerButton(
                        onClick = {
                            val what = if (selectedApps.size == 1) selectedApps.single().label else "these apps"
                            whenListChecked(container, "uninstall $what") {
                                pending = PendingDelete.Apps(selectedApps, selectedBytes)
                            }
                        },
                    ) {
                        Text("Uninstall selected")
                    }
                }
            }
        }
    }

    // A delete confirmation for a download folder that the install started using while it was open
    // no longer applies: it closes, and the user is told why (rather than a press that does nothing).
    val pendingDownload = pending as? PendingDelete.Download
    val pendingOffer = pendingDownload?.let { folderOffer(taskForFolder(tasks, it.folder)) }
    LaunchedEffect(pendingDownload, pendingOffer?.inUseByInstall) {
        if (pendingDownload != null && pendingOffer != null && pendingOffer.inUseByInstall) {
            pending = null
            container.notices.post(folderNotDeletedText(pendingDownload.title, pendingOffer), NoticeKind.Info)
        }
    }

    pending?.let { request ->
        val confirm: () -> Unit = confirm@{
            pending = null
            if (request is PendingDelete.Apps) {
                // The latest scan may have failed while the dialog was open.
                val what = if (request.apps.size == 1) request.apps.single().label else "these apps"
                val problem = listNotCheckedProblem(container.installedApps.ledger.value, "uninstall $what")
                if (problem != null) {
                    container.notices.show(problem)
                    return@confirm
                }
            }
            if (request is PendingDelete.Download) {
                // The task may have moved on since the dialog opened.
                val now = folderOffer(taskForFolder(container.tasks.tasks.value, request.folder))
                if (!now.canDelete) {
                    container.notices.post(folderNotDeletedText(request.title, now), NoticeKind.Info)
                    return@confirm
                }
            }
            val failure = when (request) {
                is PendingDelete.Apps -> "Could not finish uninstalling"
                is PendingDelete.Download -> "Could not delete the download of ${request.title}"
                is PendingDelete.Leftover -> "Could not delete the leftover data of ${request.packageName}"
            }
            val rowKey = when (request) {
                is PendingDelete.Apps -> null
                is PendingDelete.Download -> "download:${request.folder}"
                is PendingDelete.Leftover -> "leftover:${request.packageName}"
            }
            rowKey?.let { deleting = deleting + it }
            container.scope.launchReporting(container.notices, failure) {
                try {
                    when (request) {
                        is PendingDelete.Apps -> {
                            // One at a time: the system asks for confirmation on each.
                            val done = mutableListOf<String>()
                            try {
                                request.apps.forEachIndexed { i, app ->
                                    if (request.apps.size > 1) uninstalling = UninstallRun(i + 1, request.apps.size, app.label)
                                    uninstallingNow = app.packageName
                                    val result = container.apkInstaller.uninstall(app.packageName)
                                    if (result == InstallResult.Success) {
                                        done += app.label
                                        uninstalledAt = uninstalledAt + (app.packageName to container.installedApps.ledger.value.scannedAt)
                                    }
                                    uninstallProblem(app.label, result)?.let(container.notices::show)
                                }
                            } finally {
                                uninstallingNow = null
                                // Android said yes: say so, plainly (Info, no playful line), and look again.
                                if (done.isNotEmpty()) {
                                    container.notices.post(uninstalledText(done), NoticeKind.Info)
                                    container.installedApps.refresh()
                                }
                            }
                        }
                        is PendingDelete.Download -> {
                            container.tasks.deleteDownloadFolder(request.folder)
                            // Plain: a delete is never joked about (rule 18).
                            container.notices.post(
                                "Deleted the download of ${request.title}: ${formatBytes(request.bytes)} freed.",
                                NoticeKind.Success,
                            )
                        }
                        is PendingDelete.Leftover -> container.storage.deleteLeftover(request.packageName)
                    }
                } finally {
                    uninstalling = null
                    rowKey?.let { deleting = deleting - it }
                    container.storage.refresh()
                }
            }
            if (request is PendingDelete.Apps) selected = emptySet()
        }
        when (request) {
            is PendingDelete.Apps -> {
                val single = request.apps.singleOrNull()
                UninstallDialog(
                    labels = request.apps.map { it.label },
                    bytes = request.bytes,
                    onArchiveInstead = if (helperReady && single != null) {
                        {
                            pending = null
                            pendingArchive = PendingArchive.Archive(single, sizes[single.packageName]?.let { it.appBytes + it.obbBytes } ?: 0L)
                        }
                    } else {
                        null
                    },
                    onDismiss = { pending = null },
                    onConfirm = confirm,
                )
            }
            is PendingDelete.Download -> {
                // The same confirmation and words as a game's own "Delete download", from the task as it is now.
                val task = taskForFolder(tasks, request.folder)
                val offer = folderOffer(task)
                DeleteDownloadDialog(
                    title = request.title,
                    text = deleteDownloadText(
                        downloadedBytes(task?.state) ?: request.bytes,
                        canPause = offer.canPause,
                        isUpdate = offer.isUpdate,
                    ),
                    onPause = if (offer.canPause && task != null) {
                        {
                            pending = null
                            container.tasks.pause(task.game.id)
                        }
                    } else {
                        null
                    },
                    onDismiss = { pending = null },
                    onConfirm = confirm,
                )
            }
            is PendingDelete.Leftover -> ConfirmDelete(
                title = "Delete leftover data?",
                body = "This deletes ${formatBytes(request.bytes)} from Android/obb/${request.packageName}. The app it belonged " +
                    "to is not installed. If you reinstall it, these files have to be downloaded again.",
                onDismiss = { pending = null },
                onConfirm = confirm,
            )
        }
    }

    pendingArchive?.let { request ->
        val dismiss = { pendingArchive = null }
        when (request) {
            is PendingArchive.Archive -> ArchiveDialog(
                label = request.app.label,
                bytes = request.bytes,
                onDismiss = dismiss,
                onConfirm = {
                    pendingArchive = null
                    selected = selected - request.app.packageName
                    startArchive(container, request.app.packageName, request.app.label)
                },
            )
            is PendingArchive.DeleteKept -> AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("Delete the kept data of ${request.record.label}?") },
                text = { Text(deleteKeptDialogText(request.record.label), style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    DangerConfirmButton(
                        onClick = {
                            pendingArchive = null
                            container.scope.launchReporting(
                                container.notices,
                                "Could not delete the kept data of ${request.record.label}",
                            ) {
                                val result = container.archive.deleteKeptData(request.record.packageName)
                                container.notices.post(result.message, archiveNoticeKind(result))
                            }
                        },
                    ) { Text("Delete") }
                },
                dismissButton = { DialogDismiss("Keep", dismiss) },
            )
            is PendingArchive.NeedsHelper -> AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("${request.action} needs the archive helper") },
                text = { Text(NEEDS_HELPER_TEXT, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    PrimaryButton(
                        onClick = {
                            pendingArchive = null
                            onOpenHelperSetup()
                        },
                    ) { Text("Set up the helper") }
                },
                dismissButton = { DialogDismiss("Cancel", dismiss) },
            )
        }
    }
}

/**
 * A dialog's dismiss button, set apart from the confirm button. The words are the same everywhere:
 * "Keep" on a dialog whose confirm deletes something, "Cancel" on the others.
 */
@Composable
private fun DialogDismiss(label: String, onClick: () -> Unit) {
    Row {
        QuietButton(onClick = onClick) { Text(label) }
        Spacer(Modifier.width(DangerGap - 8.dp))
    }
}

/** Asks before deleting files: [body] says what goes and how much. */
@Composable
private fun ConfirmDelete(title: String, body: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { DangerConfirmButton(onClick = onConfirm) { Text("Delete") } },
        dismissButton = { DialogDismiss("Keep", onDismiss) },
    )
}

/**
 * Asks before archiving [label]: what goes, what stays, and the risk ([archiveDialogText]).
 * Archiving removes the app, so its confirm button carries the error colour; its saves are meant
 * to stay, so the way out is "Cancel", not "Keep".
 */
@Composable
internal fun ArchiveDialog(label: String, bytes: Long, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Archive $label?") },
        text = { Text(archiveDialogText(bytes), style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { DangerConfirmButton(onClick = onConfirm) { Text("Archive") } },
        dismissButton = { DialogDismiss("Cancel", onDismiss) },
    )
}

/** Buttons that scroll the page to a section; on a full headset the installed list is far down. */
@Composable
private fun JumpButtons(jumps: List<Pair<String, Int>>, onJump: (Int) -> Unit) {
    if (jumps.size < 2) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Go to", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        jumps.forEach { (label, target) ->
            AssistChip(onClick = { onJump(target) }, label = { Text(label) }, modifier = Modifier.height(40.dp))
        }
    }
}

@Composable
private fun UsageCard(snapshot: StorageSnapshot, measuring: Boolean) {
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
                    "used of ${formatBytes(snapshot.totalBytes)}" + if (measuring) "  ·  $MEASURING_TEXT" else "",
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
                        Box(Modifier.size(12.dp).clip(CircleShape).background(color))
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

/**
 * A download folder or leftover data: [note] under the title, [detail] (its size) and Delete.
 * [busy]: a task is working on it (marked with a spinner). [onDelete] null: no Delete, and
 * [whyNoDelete] says why under the title.
 */
@Composable
private fun CleanupRow(
    title: String,
    note: String?,
    detail: String,
    deleting: Boolean,
    onDelete: (() -> Unit)?,
    busy: Boolean = false,
    whyNoDelete: String? = null,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(
            Modifier.heightIn(min = TargetHeight + 20.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                note?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (busy) MaterialTheme.colorScheme.primary else muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                whyNoDelete?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
            }
            Text(detail, color = muted)
            Spacer(Modifier.width(16.dp))
            when {
                deleting -> {
                    Spinner()
                    Spacer(Modifier.width(10.dp))
                    Text("Deleting…", color = muted)
                }
                onDelete != null -> {
                    if (busy) {
                        Spinner()
                        Spacer(Modifier.width(DangerGap))
                    }
                    DangerButton(onClick = onDelete) { Text("Delete") }
                }
                // Centred where Delete would be, so the sizes stay in one column.
                busy -> Box(Modifier.width(96.dp), contentAlignment = Alignment.Center) {
                    Spinner(Modifier.testTag("download-in-use"))
                }
            }
        }
    }
}

/** An archive still running for an app that Android already took off the list: [text] says which step. */
@Composable
private fun ArchivingRow(text: String, fraction: Float) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag("archiving-row")) {
            Text(text)
            Spacer(Modifier.height(8.dp))
            ProgressBar(fraction, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    size: AppSize?,
    /** What the row says when [size] is missing ([missingSizeText]). */
    missingSize: String,
    /** Set while the app is being uninstalled, and after Android said it is, until the list is scanned again. */
    uninstall: UninstallMark?,
    largest: Long,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onUninstall: () -> Unit,
    archiving: ArchiveProgress?,
    onArchive: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.padding(start = 8.dp, end = 16.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = checked, onCheckedChange = onCheckedChange, modifier = Modifier.size(TargetHeight))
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
                val breakdown = when {
                    archiving != null -> archiveProgressText(archiving)
                    uninstall != null -> uninstall.detail
                    size != null -> sizeBreakdown(size).ifEmpty { app.packageName }
                    else -> missingSize
                }
                Text(breakdown, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            if (archiving != null) {
                Spinner()
                Spacer(Modifier.width(10.dp))
                Text("Archiving", color = muted)
            } else if (uninstall != null) {
                // Nothing more to press while the system asks, or once it is gone.
                if (uninstall == UninstallMark.Uninstalling) {
                    Spinner()
                    Spacer(Modifier.width(10.dp))
                }
                Text(uninstall.label, color = muted)
            } else {
                QuietButton(onClick = onOpen) { Text("Open") }
                SecondaryButton(onClick = onArchive) { Text("Archive") }
                Spacer(Modifier.width(DangerGap))
                DangerButton(onClick = onUninstall) { Text("Uninstall") }
            }
        }
    }
}

@Composable
private fun ArchivedRow(
    record: ArchivedApp,
    option: RestoreOption,
    /** The restore's task, if there is one. */
    restoreTask: GameTask?,
    /** What a running archive-mode operation on this app is doing. */
    work: ArchiveProgress?,
    busy: Boolean,
    onRestore: (Game) -> Unit,
    onDeleteKept: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val restoring = option is RestoreOption.Available && restoreTask != null && restoreTask.state != TaskState.Done
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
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
                        is RestoreOption.CatalogOlder -> listOf(olderCatalogText(record, option.catalogVersion))
                        RestoreOption.NotInCatalog -> listOf(notInCatalogText(record))
                    }
                    notes.forEach { note ->
                        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                }
                when {
                    busy -> {
                        Spacer(Modifier.width(12.dp))
                        Spinner()
                        Spacer(Modifier.width(10.dp))
                        // What is running: the archive's last step, or deleting what it kept. Never guessed.
                        Text(if (work?.work == ArchiveWork.DeletingKept) "Deleting" else "Archiving", color = muted)
                    }
                    // A restore's buttons sit under its status (below), not where "Delete kept data" usually is.
                    restoring -> Unit
                    else -> {
                        Spacer(Modifier.width(12.dp))
                        if (option is RestoreOption.Available) {
                            PrimaryButton(onClick = { onRestore(option.game) }) { Text("Restore") }
                            Spacer(Modifier.width(DangerGap))
                        }
                        DangerButton(onClick = onDeleteKept) { Text("Delete kept data") }
                    }
                }
            }
            if (work != null) {
                Spacer(Modifier.height(8.dp))
                Text(archiveProgressText(work), style = MaterialTheme.typography.bodySmall, color = muted)
                Spacer(Modifier.height(6.dp))
                ProgressBar(archiveProgressFraction(work), Modifier.fillMaxWidth(), height = 6.dp)
            } else if (restoring) {
                Spacer(Modifier.height(8.dp))
                TaskProgress(restoreTask, Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                // The restore's own buttons (Pause, Resume, Install, Try again), with the same confirmations.
                GameActions(option.game)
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
