package dev.questshelf.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.questshelf.AppServices
import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.olderCatalogText
import dev.questshelf.data.Game
import dev.questshelf.data.NoThumbnails
import dev.questshelf.install.InstallResult
import dev.questshelf.launchReporting
import dev.questshelf.uninstallProblem
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.TaskState
import dev.questshelf.tasks.deleteRefusal
import dev.questshelf.tasks.deleteRefusedText
import dev.questshelf.install.listNotCheckedProblem
import dev.questshelf.install.scanStatus
import dev.questshelf.privileged.HelperState
import dev.questshelf.update.updateAvailable
import androidx.compose.ui.platform.testTag
import dev.questshelf.util.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** What the screens read and call. [dev.questshelf.AppContainer] in the app; prepared state in screenshot tests. */
val LocalContainer = staticCompositionLocalOf<AppServices> { error("AppServices was not provided") }

private val Colors = darkColorScheme(
    primary = Color(0xFF7CC4FF),
    onPrimary = Color(0xFF00324F),
    primaryContainer = Color(0xFF12456A),
    onPrimaryContainer = Color(0xFFD0E8FF),
    secondary = Color(0xFF9ED6C0),
    onSecondary = Color(0xFF05372A),
    secondaryContainer = Color(0xFF214F41),
    onSecondaryContainer = Color(0xFFBAF2DB),
    tertiary = Color(0xFFFFC56B),
    background = Color(0xFF0F1216),
    onBackground = Color(0xFFE3E7EC),
    surface = Color(0xFF151A20),
    onSurface = Color(0xFFE3E7EC),
    surfaceVariant = Color(0xFF232A33),
    onSurfaceVariant = Color(0xFFAAB4C0),
    surfaceContainer = Color(0xFF1A2027),
    surfaceContainerHigh = Color(0xFF222932),
    surfaceContainerHighest = Color(0xFF2A323C),
    outline = Color(0xFF5A6572),
    error = Color(0xFFFF8A80),
)

private val BaseType = Typography()

/**
 * Larger than Material's defaults: the panel is read from arm's length in a headset, where 12 sp
 * is hard to read. Status and secondary text is at least 14 sp; body text and buttons 16 sp.
 */
private val Type = BaseType.copy(
    titleMedium = BaseType.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
    titleSmall = BaseType.titleSmall.copy(fontSize = 16.sp, lineHeight = 22.sp),
    bodyLarge = BaseType.bodyLarge.copy(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = BaseType.bodyMedium.copy(fontSize = 16.sp, lineHeight = 22.sp),
    bodySmall = BaseType.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
    labelLarge = BaseType.labelLarge.copy(fontSize = 16.sp, lineHeight = 22.sp),
    labelMedium = BaseType.labelMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
)

@Composable
fun QuestShelfTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, typography = Type, content = content)
}

/** Opens one of the app's pages (and closes a game's page), for buttons that lead elsewhere. */
internal val LocalOpenTab = staticCompositionLocalOf<(Tab) -> Unit> { {} }

enum class InstallStatus {
    NotInstalled,
    UpdateAvailable,
    Installed,

    /**
     * Archived: uninstalled, with its data meant to be kept (whether that was confirmed is in the
     * record; see `archivedStatusLabel`). Installing the catalog's version brings back what was kept.
     */
    Archived,

    /**
     * Archived, but the catalog only has an older version than the archived one. Android refuses
     * an older version over kept data, so Restore is not offered.
     */
    ArchivedCatalogOlder,
}

/**
 * Where [game] stands. [versions] is every installed package's version code; [archived] maps
 * each archived package to the version code it had when archived. An installed package always
 * wins over an archive record (the record is about to be dropped). Whether an installed game has
 * an update is [updateAvailable], the same rule as the Updates page (a catalog version code of 0
 * is never an update). An entry the Updates page does not offer ([notOffered]: ids of newer entries
 * the job would refuse, `UpdatesState.notOffered`) is not one either: the game is shown as installed.
 * For an archived game, 0 means "not given": Restore is offered, and Android itself refuses it if it
 * cannot work. For display only (rule 14): the job decides again from a fresh scan.
 */
fun statusOf(
    game: Game,
    versions: Map<String, Long>,
    archived: Map<String, Long> = emptyMap(),
    notOffered: Set<String> = emptySet(),
): InstallStatus {
    versions[game.packageName]?.let { installed ->
        val offered = updateAvailable(game.versionCode, installed) && game.id !in notOffered
        return if (offered) InstallStatus.UpdateAvailable else InstallStatus.Installed
    }
    val kept = archived[game.packageName] ?: return InstallStatus.NotInstalled
    return if (game.versionCode in 1 until kept) InstallStatus.ArchivedCatalogOlder else InstallStatus.Archived
}

/**
 * The installed version of each of the user's apps, for display (statuses, buttons): the ledger,
 * which may be the list saved by an earlier run until the first scan. Anything that installs or
 * deletes decides from a fresh scan itself.
 */
@Composable
fun rememberInstalledVersions(): Map<String, Long> {
    val container = LocalContainer.current
    val ledger by container.installedApps.ledger.collectAsStateWithLifecycle()
    return remember(ledger.entries) { ledger.versions }
}

/**
 * The newer catalog entries that are not offered as updates (game data without an app file, for a
 * game QuestShelf did not install), by game id, with why: for [statusOf] and a game's page.
 */
@Composable
fun rememberNotOfferedUpdates(): Map<String, String> {
    val container = LocalContainer.current
    val updates by container.updates.state.collectAsStateWithLifecycle()
    return remember(updates.notOffered) { updates.notOffered.associate { it.game.id to it.reason } }
}

/** The line saying when the installed apps were scanned, and whether the list is a saved one or the scan failed. */
@Composable
fun InstalledScanLine(modifier: Modifier = Modifier) {
    val container = LocalContainer.current
    val ledger by container.installedApps.ledger.collectAsStateWithLifecycle()
    // Read the clock again every 30 s, so "scanned just now" moves on while the page is open.
    val now = rememberNow()
    val status = remember(ledger, now) { scanStatus(ledger, now) }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (ledger.scanning) {
            Spinner(Modifier.padding(end = 8.dp).width(16.dp).height(16.dp))
        }
        Text(
            status.text,
            modifier = Modifier.testTag("installed-scan-line"),
            style = MaterialTheme.typography.bodySmall,
            color = if (status.isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The record of each archived app, by package name, for describing it (`archivedStatusLabel`). */
@Composable
fun rememberArchivedRecords(): Map<String, ArchivedApp> {
    val container = LocalContainer.current
    val archived by container.archive.archived.collectAsStateWithLifecycle()
    return remember(archived) { archived.associateBy { it.packageName } }
}

/** The version code of each archived app, by package name, for [statusOf]. */
@Composable
fun rememberArchivedVersions(): Map<String, Long> {
    val records = rememberArchivedRecords()
    return remember(records) { records.mapValues { it.value.versionCode } }
}

/** A system settings screen QuestShelf sends the user to. */
enum class SystemScreen {
    /** "Install unknown apps" for QuestShelf. */
    InstallUnknownApps,

    /** "Usage access", for exact sizes on the Storage page. */
    UsageAccess,
}

/** What to tell the user when [screen] could not be opened, and what to do instead. [packageName] is QuestShelf's. */
fun systemScreenProblem(screen: SystemScreen, packageName: String): String = when (screen) {
    SystemScreen.InstallUnknownApps ->
        "The \"Install unknown apps\" screen could not be opened on this headset. Look for it in the headset's " +
            "Settings and allow QuestShelf there, or run this on a PC with the headset plugged in: " +
            "adb shell appops set $packageName REQUEST_INSTALL_PACKAGES allow"
    SystemScreen.UsageAccess ->
        "The usage access screen could not be opened on this headset. It is optional; without it sizes are " +
            "estimates. To allow it, run this on a PC with the headset plugged in: " +
            "adb shell appops set $packageName GET_USAGE_STATS allow"
}

/**
 * Opens [screen]. Every button that leads to a system screen goes through here: a headset
 * without that screen, one that refuses it, or any other failure to start it gets a notice
 * saying so and what to do instead, not a crash and not a button that seems to do nothing.
 * Only a cancellation is passed on as it is.
 */
fun openSystemScreen(context: Context, services: AppServices, screen: SystemScreen) {
    try {
        val intent = when (screen) {
            SystemScreen.InstallUnknownApps -> services.apkInstaller.permissionIntent()
            SystemScreen.UsageAccess -> services.storage.usageAccessIntent()
        }
        context.startActivity(intent)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // ActivityNotFoundException (no such screen), SecurityException (refused), or anything else
        // the system throws: whatever it was, the screen did not open, and the notice says what to do.
        services.notices.show(systemScreenProblem(screen, context.packageName))
    }
}

/** What to tell the user when the installed app [label] could not be started. */
fun openProblem(label: String): String =
    "Could not open $label: Android gave QuestShelf no way to start it. Try opening it from the headset's app library."

/**
 * Starts the installed app [packageName] for an Open button. If Android cannot start it, the user
 * is told so ([openProblem]), rather than the button seeming to do nothing.
 */
fun openApp(services: AppServices, packageName: String, label: String) {
    if (!services.installedApps.launch(packageName)) services.notices.show(openProblem(label))
}

/**
 * Runs [act] if the installed-apps list on screen comes from a successful scan of this run;
 * otherwise tells the user why [action] cannot be taken yet ([listNotCheckedProblem]).
 */
fun whenListChecked(services: AppServices, action: String, act: () -> Unit) {
    val problem = listNotCheckedProblem(services.installedApps.ledger.value, action)
    if (problem != null) services.notices.show(problem) else act()
}

/** Whether "Install unknown apps" is allowed for this app. Re-checked when the app comes back on screen. */
@Composable
fun rememberCanInstall(): Boolean {
    val container = LocalContainer.current
    var allowed by remember { mutableStateOf(container.apkInstaller.canInstall()) }
    LifecycleResumeEffect(Unit) {
        allowed = container.apkInstaller.canInstall()
        onPauseOrDispose { }
    }
    return allowed
}

/** Cover art for a game, with a coloured letter tile as the fallback. */
@Composable
fun GameArt(game: Game, modifier: Modifier = Modifier, preferBanner: Boolean = true) {
    val url = if (preferBanner) game.bannerUrl ?: game.iconUrl else game.iconUrl ?: game.bannerUrl
    val shipped = LocalContainer.current?.thumbnails ?: NoThumbnails
    val artworkVersion by shipped.version.collectAsStateWithLifecycle()
    // A cover the library itself shipped (the mirror's, in its cache) comes first: it is already on the
    // headset, and it belongs to this entry the way nothing fetched from elsewhere does.
    val local = remember(game.packageName, artworkVersion) { shipped.fileFor(game.packageName) }
    val shown: Any? = local ?: url
    val hue = remember(game.id) { game.id.hashCode().mod(360).toFloat() }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.linearGradient(
                    listOf(Color.hsv(hue, 0.55f, 0.50f), Color.hsv((hue + 40f) % 360f, 0.60f, 0.25f)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = game.title.take(1).uppercase(),
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Bold,
            color = Color.White.copy(alpha = 0.85f),
        )
        if (shown != null) {
            AsyncImage(
                model = shown,
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/** The launcher icon of an installed app. */
@Composable
fun AppIcon(packageName: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(initialValue = null, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getApplicationIcon(packageName).toBitmap(144, 144).asImageBitmap()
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

/**
 * Progress bar, plain status, the job's step, details and (optionally) a playful line for [task].
 * Nothing for null. What it says rests on the installed list on screen (a finished job says
 * "Installed" only while the list shows it) and on the archive records (a game with one is never
 * joked about, whoever shows its task): both are read here, so no caller can leave them out.
 */
@Composable
fun TaskProgress(task: GameTask?, modifier: Modifier = Modifier) {
    if (task == null) return
    val clock = LocalClock.current
    val state = task.state
    // How long the task has been in this kind of state, for the hint under the system prompt. Kept by
    // AppRoot for every task, so it does not start over when this page is opened again.
    val shownSince = remember(task.game.id, state::class) { clock() }
    val since = LocalTaskStateTimes.current?.enteredAt(task.game.id, state, shownSince) ?: shownSince
    val ticking = state == TaskState.Installing || (state is TaskState.Downloading && state.retry != null)
    val now = rememberNow(if (ticking) 1_000 else 30_000)
    val installedVersion = rememberInstalledVersions()[task.game.packageName]
    val archived = task.game.packageName in rememberArchivedRecords()
    val status = taskStatus(task, now, now - since, installedVersion, archived)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val toneColor = when (status.tone) {
        Tone.Normal -> MaterialTheme.colorScheme.onSurface
        Tone.Muted -> muted
        Tone.Good -> MaterialTheme.colorScheme.secondary
        Tone.Error -> MaterialTheme.colorScheme.error
    }
    Column(modifier.testTag("task-progress")) {
        when (val bar = status.bar) {
            is Bar.Measured -> ProgressBar(
                bar.fraction,
                Modifier.fillMaxWidth(),
                color = if (status.tone == Tone.Muted) muted else MaterialTheme.colorScheme.primary,
            )
            Bar.Busy -> BusyBar(Modifier.fillMaxWidth())
            Bar.None -> Unit
        }
        if (status.bar != Bar.None) Spacer(Modifier.height(8.dp))
        Text(status.line, style = MaterialTheme.typography.bodyLarge, color = toneColor)
        // The step is information: in the plain line's colour, a little stronger than the muted details
        // and unlike the italic playful line under them.
        status.step?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface) }
        status.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        Quip(status.quip, key = task.game.id)
    }
}

/** The buttons for a game: download, pause, install, open and so on, depending on where it stands. */
@Composable
fun GameActions(game: Game, modifier: Modifier = Modifier) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val openTab = LocalOpenTab.current
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val versions = rememberInstalledVersions()
    val archived = rememberArchivedVersions()
    val archivedRecords = rememberArchivedRecords()
    val notOffered = rememberNotOfferedUpdates()
    val task = tasks[game.id]
    val state = task?.state

    var askDelete by remember { mutableStateOf(false) }
    var askUninstall by remember { mutableStateOf(false) }
    var askArchive by remember { mutableStateOf(false) }
    var uninstall by remember(game.packageName) { mutableStateOf<UninstallStage?>(null) }

    // A Delete dialog opened earlier closes once the task gets where deleting is not possible (the install).
    val deleteAllowed = deleteDownloadAllowed(state)
    LaunchedEffect(deleteAllowed) { if (!deleteAllowed) askDelete = false }

    // After Android uninstalled it, the row says so until the installed list catches up (it is scanned
    // again at once), and for a while at most if that scan does not come.
    val listed = versions.containsKey(game.packageName)
    LaunchedEffect(uninstall, listed) {
        if (uninstall == UninstallStage.Removed) {
            if (!listed) {
                uninstall = null
            } else {
                delay(UNINSTALL_LIST_WAIT_MS)
                uninstall = null
            }
        }
    }

    val start = { container.tasks.start(game) }
    val deleteButton = @Composable {
        Spacer(Modifier.width(DangerGap - 8.dp))
        DangerButton(onClick = { askDelete = true }) { Text("Delete download") }
    }

    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when {
            task != null && task.stopping ->
                TonalButton(onClick = {}, enabled = false) { Text(stopButtonLabel(task.state)) }
            state != null && state.stopsBeforeInstall ->
                TonalButton(onClick = { container.tasks.pause(game.id) }) { Text("Stop install") }
            state != null && state.canStop -> {
                TonalButton(onClick = { container.tasks.pause(game.id) }) { Text("Pause") }
                deleteButton()
            }
            state is TaskState.Paused -> {
                PrimaryButton(onClick = start) { Text("Resume") }
                deleteButton()
            }
            state is TaskState.ReadyToInstall -> {
                PrimaryButton(
                    onClick = {
                        if (container.apkInstaller.canInstall()) start()
                        else openSystemScreen(context, container, SystemScreen.InstallUnknownApps)
                    },
                ) { Text("Install") }
                deleteButton()
            }
            state is TaskState.PlacingData -> TonalButton(onClick = {}, enabled = false) { Text("Moving game data") }
            state is TaskState.Finishing -> TonalButton(onClick = {}, enabled = false) { Text("Finishing") }
            state is TaskState.Failed -> {
                if (state.kind == FailureKind.NotEnoughSpace) {
                    PrimaryButton(onClick = { openTab(Tab.Storage) }) { Text("Open Storage") }
                    SecondaryButton(onClick = start) { Text("Try again") }
                } else if (state.blocked) {
                    // The same file meets the same refusal unless what is installed changes; it is
                    // checked again against what is installed now, not promised to work.
                    SecondaryButton(onClick = start) { Text("Check again") }
                } else {
                    PrimaryButton(onClick = start) { Text("Try again") }
                }
                deleteButton()
            }
            // From the confirm until the installed list no longer shows it: no live buttons.
            uninstall != null -> TonalButton(onClick = {}, enabled = false) {
                Spinner(Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Uninstalling…")
            }
            else -> when (statusOf(game, versions, archived, notOffered.keys)) {
                InstallStatus.NotInstalled -> PrimaryButton(onClick = start) {
                    Text(if (game.totalBytes > 0) "Download  ·  ${formatBytes(game.totalBytes)}" else "Download")
                }
                InstallStatus.UpdateAvailable -> {
                    PrimaryButton(onClick = start) { Text("Update") }
                    SecondaryButton(onClick = { openApp(container, game.packageName, game.title) }) { Text("Open") }
                }
                InstallStatus.Installed -> {
                    PrimaryButton(onClick = { openApp(container, game.packageName, game.title) }) { Text("Open") }
                    Spacer(Modifier.width(DangerGap - 8.dp))
                    DangerButton(
                        onClick = {
                            // "Installed" may come from the saved list; uninstalling waits for a check of this run.
                            whenListChecked(container, "uninstall ${game.title}") { askUninstall = true }
                        },
                    ) { Text("Uninstall") }
                }
                // Restoring is a normal install: Android gives the kept saves back to the same package.
                InstallStatus.Archived -> PrimaryButton(onClick = start) {
                    Text(if (game.totalBytes > 0) "Restore  ·  ${formatBytes(game.totalBytes)}" else "Restore")
                }
                // statusOf only says this when there is a record; its words come from ArchiveText (rule 11).
                InstallStatus.ArchivedCatalogOlder -> archivedRecords[game.packageName]?.let { record ->
                    Text(
                        olderCatalogText(record, game.versionCode),
                        modifier = Modifier.widthIn(max = 520.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (askDelete && task != null && deleteAllowed) {
        val snapshot by container.storage.snapshot.collectAsStateWithLifecycle()
        val bytes = downloadedBytes(task.state) ?: snapshot?.downloads?.firstOrNull { it.name == game.safeId }?.bytes
        DeleteDownloadDialog(
            title = game.title,
            text = deleteDownloadText(bytes, canPause = task.state.canStop, isUpdate = task.job == JobKind.Update),
            onPause = if (task.state.canStop) ({ askDelete = false; container.tasks.pause(game.id) }) else null,
            onDismiss = { askDelete = false },
            onConfirm = {
                askDelete = false
                // Checked again: the task may have moved on since this frame was drawn. A refusal is
                // worded as the task manager words its own (which still decides, and may refuse too).
                val now = container.tasks.tasks.value[game.id]?.state
                val refusal = now?.let { deleteRefusal(it, committed = false) }
                when {
                    refusal != null -> container.notices.show(deleteRefusedText(game.title, refusal))
                    deleteDownloadAllowed(now) -> container.tasks.cancel(game.id)
                    // Gone, or finished meanwhile: its own job deleted the download.
                    else -> Unit
                }
            },
            keepLabel = deleteDownloadKeepLabel(task.state),
        )
    }
    if (askUninstall) {
        val snapshot by container.storage.snapshot.collectAsStateWithLifecycle()
        val helper by container.helper.state.collectAsStateWithLifecycle()
        val bytes = snapshot?.appSizes?.get(game.packageName)?.totalBytes
        UninstallDialog(
            labels = listOf(game.title),
            bytes = bytes,
            onArchiveInstead = if (helper == HelperState.Connected) ({ askUninstall = false; askArchive = true }) else null,
            onDismiss = { askUninstall = false },
            onConfirm = {
                askUninstall = false
                // The latest scan may have failed while the dialog was open.
                whenListChecked(container, "uninstall ${game.title}") {
                    uninstall = UninstallStage.Asking
                    container.scope.launchReporting(container.notices, "Could not uninstall ${game.title}") {
                        var removed = false
                        try {
                            val result = container.apkInstaller.uninstall(game.packageName)
                            if (result == InstallResult.Success) {
                                removed = true
                                uninstall = UninstallStage.Removed
                                container.notices.post(uninstalledText(listOf(game.title)), NoticeKind.Info)
                                // The row's buttons follow the installed list: scan it now.
                                container.installedApps.refresh()
                            } else {
                                uninstallProblem(game.title, result)?.let(container.notices::show)
                            }
                        } finally {
                            if (!removed) uninstall = null
                        }
                    }
                }
            },
        )
    }
    if (askArchive) {
        val snapshot by container.storage.snapshot.collectAsStateWithLifecycle()
        val size = snapshot?.appSizes?.get(game.packageName)
        ArchiveDialog(
            label = game.title,
            bytes = size?.let { it.appBytes + it.obbBytes } ?: 0L,
            onDismiss = { askArchive = false },
            onConfirm = {
                askArchive = false
                startArchive(container, game.packageName, game.title)
            },
        )
    }
}

/** Where an uninstall started from a game's page is: the system prompt, or done and waiting for the list. */
private enum class UninstallStage { Asking, Removed }

/** How long a game's page says "Uninstalling…" after Android confirmed it, if the installed list is not scanned again. */
private const val UNINSTALL_LIST_WAIT_MS = 30_000L

/**
 * Asks before deleting a download. [keepLabel] closes it ("Keep", or "Keep downloading" while it
 * downloads: [deleteDownloadKeepLabel]); [onPause], when given, stops the download but keeps it,
 * which is usually what someone pressing a stop-like button means.
 */
@Composable
fun DeleteDownloadDialog(
    title: String,
    text: String,
    onPause: (() -> Unit)?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    keepLabel: String = "Keep",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete the download of $title?") },
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { DangerConfirmButton(onClick = onConfirm) { Text("Delete download") } },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = onDismiss) { Text(keepLabel) }
                if (onPause != null) TonalButton(onClick = onPause) { Text("Pause instead") }
                Spacer(Modifier.width(DangerGap - 8.dp))
            }
        },
    )
}

/**
 * Asks before uninstalling [labels], saying what is lost (saves on the headset) and how much it
 * frees when that is known. [onArchiveInstead] offers archiving, which keeps the saves, when the
 * archive helper is connected (one app only).
 */
@Composable
fun UninstallDialog(
    labels: List<String>,
    bytes: Long?,
    onArchiveInstead: (() -> Unit)?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val what = if (labels.size == 1) labels.single() else "${labels.size} apps"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Uninstall $what?") },
        text = { Text(uninstallDialogText(labels, bytes), style = MaterialTheme.typography.bodyMedium) },
        confirmButton = { DangerConfirmButton(onClick = onConfirm) { Text("Uninstall") } },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = onDismiss) { Text("Keep") }
                if (onArchiveInstead != null && labels.size == 1) {
                    TonalButton(onClick = onArchiveInstead) { Text("Archive instead") }
                }
                Spacer(Modifier.width(DangerGap - 8.dp))
            }
        },
    )
}

/** Shown until the user allows this app to install apps. */
@Composable
fun InstallPermissionBanner(modifier: Modifier = Modifier) {
    if (rememberCanInstall()) return
    val container = LocalContainer.current
    val context = LocalContext.current
    Banner(
        modifier = modifier,
        text = "Allow QuestShelf to install apps. Without this it can download, but not install or add game data.",
        actionLabel = "Open setting",
        onAction = { openSystemScreen(context, container, SystemScreen.InstallUnknownApps) },
    )
}

@Composable
fun Banner(
    text: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    isError: Boolean = false,
    /** A plain second line under [text]. */
    detail: String? = null,
    /** True while [onAction]'s work runs: the button shows a spinner and waits. */
    actionBusy: Boolean = false,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (actionLabel != null) {
                Spacer(Modifier.width(12.dp))
                TonalButton(onClick = onAction, enabled = !actionBusy) {
                    if (actionBusy) {
                        Spinner(Modifier.width(18.dp).height(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}
