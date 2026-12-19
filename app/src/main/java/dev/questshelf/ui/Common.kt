package dev.questshelf.ui

import android.content.ActivityNotFoundException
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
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
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.questshelf.AppServices
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.data.Game
import dev.questshelf.launchReporting
import dev.questshelf.uninstallProblem
import dev.questshelf.tasks.TaskState
import dev.questshelf.util.formatBytes
import dev.questshelf.util.formatEta
import dev.questshelf.util.formatSpeed
import kotlinx.coroutines.Dispatchers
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

@Composable
fun QuestShelfTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Colors, content = content)
}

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
 * wins over an archive record (the record is about to be dropped). A catalog version code of 0
 * means "not given": Restore is offered, and Android itself refuses it if it cannot work.
 */
fun statusOf(game: Game, versions: Map<String, Long>, archived: Map<String, Long> = emptyMap()): InstallStatus {
    versions[game.packageName]?.let { installed ->
        return if (installed < game.versionCode) InstallStatus.UpdateAvailable else InstallStatus.Installed
    }
    val kept = archived[game.packageName] ?: return InstallStatus.NotInstalled
    return if (game.versionCode in 1 until kept) InstallStatus.ArchivedCatalogOlder else InstallStatus.Archived
}

/** Why an archived title cannot be restored from the catalog: it only has an older version. */
fun olderCatalogText(catalogVersion: Long, archivedVersion: Long): String =
    "Your library has build $catalogVersion, older than the archived build $archivedVersion. Android only brings " +
        "saves back with the same or a newer version, so it cannot be restored from here yet."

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
 * without that screen (or one that will not open it) gets a notice saying so and what to do
 * instead, not a crash and not a button that seems to do nothing.
 */
fun openSystemScreen(context: Context, services: AppServices, screen: SystemScreen) {
    val intent = when (screen) {
        SystemScreen.InstallUnknownApps -> services.apkInstaller.permissionIntent()
        SystemScreen.UsageAccess -> services.storage.usageAccessIntent()
    }
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        services.notices.show(systemScreenProblem(screen, context.packageName))
    } catch (e: SecurityException) {
        services.notices.show(systemScreenProblem(screen, context.packageName))
    }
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
        if (url != null) {
            AsyncImage(
                model = url,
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

/** A few words describing a task, for cards and list rows. Null when there is nothing to say. */
fun shortTaskLabel(state: TaskState?): String? = when (state) {
    null, TaskState.Done -> null
    TaskState.Queued -> "Queued"
    is TaskState.Downloading ->
        if (state.totalBytes > 0) "Downloading ${state.doneBytes * 100 / state.totalBytes}%"
        else "Downloading ${formatBytes(state.doneBytes)}"
    is TaskState.Paused -> "Paused"
    TaskState.ReadyToInstall -> "Ready to install"
    TaskState.Installing -> "Installing"
    TaskState.CopyingData -> "Copying game data"
    is TaskState.Failed -> "Failed"
}

/**
 * The app's progress bar. Material's default track is the theme's green secondary container,
 * which clashes with the blue bar; every bar uses this neutral track instead (the same grey
 * as free space on the Storage page). [progress] null means "busy, amount unknown".
 */
@Composable
fun ProgressBar(
    progress: (() -> Float)?,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    if (progress != null) {
        LinearProgressIndicator(progress = progress, modifier = modifier, color = color, trackColor = track)
    } else {
        LinearProgressIndicator(modifier = modifier, color = color, trackColor = track)
    }
}

/** Progress bar and status text for a task. */
@Composable
fun TaskProgress(state: TaskState?, modifier: Modifier = Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Column(modifier) {
        when (state) {
            null -> Unit
            is TaskState.Downloading -> {
                if (state.totalBytes > 0) {
                    val fraction = (state.doneBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
                    ProgressBar(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                } else {
                    ProgressBar(progress = null, modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(6.dp))
                val parts = listOf(
                    if (state.totalBytes > 0) "${formatBytes(state.doneBytes)} of ${formatBytes(state.totalBytes)}"
                    else formatBytes(state.doneBytes),
                    formatSpeed(state.bytesPerSecond),
                    formatEta(state.totalBytes - state.doneBytes, state.bytesPerSecond),
                ).filter { it.isNotEmpty() }
                Text(parts.joinToString("  ·  "), style = small, color = muted)
            }
            is TaskState.Paused -> {
                if (state.totalBytes > 0) {
                    val fraction = (state.doneBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
                    ProgressBar(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = muted)
                    Spacer(Modifier.height(6.dp))
                }
                val amount = if (state.totalBytes > 0) {
                    "${formatBytes(state.doneBytes)} of ${formatBytes(state.totalBytes)}"
                } else {
                    formatBytes(state.doneBytes)
                }
                Text("Paused  ·  $amount", style = small, color = muted)
            }
            TaskState.Queued -> Text("Waiting for another download to finish", style = small, color = muted)
            TaskState.ReadyToInstall -> Text("Downloaded. Ready to install", style = small, color = muted)
            TaskState.Installing -> Text("Confirm the install in the system prompt", style = small, color = muted)
            TaskState.CopyingData -> {
                ProgressBar(progress = null, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                Text("Moving game data into place", style = small, color = muted)
            }
            TaskState.Done -> Text("Installed", style = small, color = MaterialTheme.colorScheme.secondary)
            is TaskState.Failed -> Text(state.message, style = small, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** The buttons for a game: download, pause, install, open and so on, depending on where it stands. */
@Composable
fun GameActions(game: Game, modifier: Modifier = Modifier) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val versions by container.installedApps.versions.collectAsStateWithLifecycle()
    val archived = rememberArchivedVersions()
    val state = tasks[game.id]?.state

    val start = { container.tasks.start(game) }
    val cancel = { container.tasks.cancel(game.id) }

    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when (state) {
            TaskState.Queued -> {
                FilledTonalButton(onClick = {}, enabled = false) { Text("Queued") }
                OutlinedButton(onClick = cancel) { Text("Cancel") }
            }
            is TaskState.Downloading -> {
                Button(onClick = { container.tasks.pause(game.id) }) { Text("Pause") }
                OutlinedButton(onClick = cancel) { Text("Cancel") }
            }
            is TaskState.Paused -> {
                Button(onClick = start) { Text("Resume") }
                OutlinedButton(onClick = cancel) { Text("Delete download") }
            }
            TaskState.ReadyToInstall -> {
                Button(
                    onClick = {
                        if (container.apkInstaller.canInstall()) start()
                        else openSystemScreen(context, container, SystemScreen.InstallUnknownApps)
                    },
                ) { Text("Install") }
                OutlinedButton(onClick = cancel) { Text("Delete download") }
            }
            TaskState.Installing -> {
                FilledTonalButton(onClick = {}, enabled = false) { Text("Installing") }
                OutlinedButton(onClick = cancel) { Text("Cancel") }
            }
            TaskState.CopyingData -> FilledTonalButton(onClick = {}, enabled = false) { Text("Copying game data") }
            is TaskState.Failed -> {
                Button(onClick = start) { Text("Try again") }
                OutlinedButton(onClick = cancel) { Text("Delete download") }
            }
            TaskState.Done, null -> when (statusOf(game, versions, archived)) {
                InstallStatus.NotInstalled -> Button(onClick = start) {
                    Text(if (game.totalBytes > 0) "Download  ·  ${formatBytes(game.totalBytes)}" else "Download")
                }
                InstallStatus.UpdateAvailable -> {
                    Button(onClick = start) { Text("Update") }
                    OutlinedButton(onClick = { container.installedApps.launch(game.packageName) }) { Text("Open") }
                }
                InstallStatus.Installed -> {
                    Button(onClick = { container.installedApps.launch(game.packageName) }) { Text("Open") }
                    OutlinedButton(
                        onClick = {
                            container.scope.launchReporting(container.notices, "Could not uninstall ${game.title}") {
                                val result = container.apkInstaller.uninstall(game.packageName)
                                uninstallProblem(game.title, result)?.let(container.notices::show)
                            }
                        },
                    ) { Text("Uninstall") }
                }
                // Restoring is a normal install: Android gives the kept saves back to the same package.
                InstallStatus.Archived -> Button(onClick = start) {
                    Text(if (game.totalBytes > 0) "Restore  ·  ${formatBytes(game.totalBytes)}" else "Restore")
                }
                InstallStatus.ArchivedCatalogOlder -> Text(
                    olderCatalogText(game.versionCode, archived[game.packageName] ?: 0L),
                    modifier = Modifier.widthIn(max = 520.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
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
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = text,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            if (actionLabel != null) {
                Spacer(Modifier.width(12.dp))
                FilledTonalButton(onClick = onAction) { Text(actionLabel) }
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
