package dev.questshelf.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.Cheer
import dev.questshelf.Notice
import dev.questshelf.NoticeAction
import dev.questshelf.NoticeKind
import dev.questshelf.tasks.TaskState

internal enum class Tab(val label: String, val icon: ImageVector) {
    Library("Library", Icons.Filled.Home),
    Updates("Updates", QuestIcons.Update),
    Downloads("Downloads", QuestIcons.Download),
    Storage("Storage", QuestIcons.Storage),
    Settings("Settings", Icons.Filled.Settings),
}

/** Wide enough for 14 sp labels and the activity indicator under the tabs. */
private val RailWidth = 128.dp

@Composable
fun AppRoot() {
    val container = LocalContainer.current
    var tab by rememberSaveable { mutableStateOf(Tab.Library) }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }

    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val catalog by container.catalog.state.collectAsStateWithLifecycle()
    val updates by container.updates.state.collectAsStateWithLifecycle()
    val archiveProgress by container.archive.progress.collectAsStateWithLifecycle()
    val playful by container.settings.playfulMessages.collectAsStateWithLifecycle()
    // Every unfinished task counts, the same as the Downloads header and the activity indicator; a
    // failure stays counted, so it never makes the number go down as if it finished.
    val counts = taskCounts(tasks.values)
    val downloadsCount = counts.total
    val anyFailed = counts.failed > 0
    val clock = LocalClock.current
    val stateTimes = remember { TaskStateTimes() }
    // A task's game may have left the catalog (another catalog, an entry dropped): its page still opens.
    val detail = detailId?.let { id -> catalog.catalog?.games?.firstOrNull { it.id == id } ?: tasks[id]?.game }
    // A page that cannot be shown is forgotten, so it never pops up later by itself.
    LaunchedEffect(detailId, detail) { if (detailId != null && detail == null) detailId = null }

    BackHandler(enabled = detail != null) { detailId = null }

    val openTab: (Tab) -> Unit = {
        tab = it
        detailId = null
    }

    // Tell about a job that ended while it was not on screen.
    val onScreenTab by rememberUpdatedState(if (detail == null) tab else null)
    val onScreenDetail by rememberUpdatedState(detail?.id)
    val previous = remember { mutableMapOf<String, TaskState>() }
    LaunchedEffect(tasks) {
        // When each task entered its state, so the prompt's hint does not start over on another page.
        val now = clock()
        tasks.forEach { (id, task) -> stateTimes.enteredAt(id, task.state, now) }
        stateTimes.keepOnly(tasks.keys)

        val updateIds = container.updates.state.value.items.map { it.game.id }.toSet()
        for ((id, task) in tasks) {
            val onScreen = outcomeOnScreen(id, task.state, onScreenDetail, onScreenTab, updateIds)
            outcomeNotice(task, previous[id], onScreen)?.let { notice ->
                container.notices.post(
                    notice.message,
                    if (notice.success) NoticeKind.Success else NoticeKind.Problem,
                    action = notice.action,
                    cheer = when (notice.cheer) {
                        QuipSituation.Installed -> Cheer.Installed
                        QuipSituation.Updated -> Cheer.Updated
                        else -> null
                    },
                )
            }
        }
        previous.clear()
        tasks.forEach { (id, task) -> previous[id] = task.state }
    }

    CompositionLocalProvider(LocalOpenTab provides openTab, LocalPlayful provides playful, LocalTaskStateTimes provides stateTimes) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Row(Modifier.fillMaxSize()) {
                NavigationRail(
                    modifier = Modifier.width(RailWidth),
                    containerColor = MaterialTheme.colorScheme.surface,
                ) {
                    Spacer(Modifier.height(12.dp))
                    Tab.entries.forEach { item ->
                        NavigationRailItem(
                            selected = tab == item && detail == null,
                            onClick = { openTab(item) },
                            modifier = Modifier.testTag("rail-${item.label}"),
                            icon = {
                                val icon = @Composable { Icon(item.icon, null, Modifier.testTag("rail-icon-${item.label}")) }
                                val count = when (item) {
                                    Tab.Downloads -> downloadsCount
                                    Tab.Updates -> updates.items.size
                                    else -> 0
                                }
                                if (count > 0) {
                                    // The Downloads badge keeps its original tag; others are tagged by their tab.
                                    val tag = if (item == Tab.Downloads) "rail-badge" else "rail-badge-${item.label}"
                                    val failed = item == Tab.Downloads && anyFailed
                                    BadgedBox(
                                        badge = {
                                            // Moved right, beside the icon, so the number does not cover it.
                                            Badge(
                                                Modifier.offset(x = BadgeShift).testTag(tag)
                                                    .semantics { contentDescription = if (failed) "$count, some failed" else "$count" },
                                                containerColor = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                                contentColor = if (failed) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                                            ) { Text(if (failed) "$count!" else "$count") }
                                        },
                                    ) { icon() }
                                } else {
                                    icon()
                                }
                            },
                            label = { Text(item.label) },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    ActivityIndicator(
                        activitySummary(tasks.values, archiveProgress.values),
                        onOpen = { opensStorage -> openTab(if (opensStorage) Tab.Storage else Tab.Downloads) },
                    )
                    Spacer(Modifier.height(16.dp))
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (tab) {
                            Tab.Library -> LibraryScreen(onOpen = { detailId = it.id })
                            Tab.Updates -> UpdatesScreen(onOpen = { detailId = it.id })
                            Tab.Downloads -> DownloadsScreen(onOpen = { detailId = it.id })
                            Tab.Storage -> StorageScreen(onOpenHelperSetup = { openTab(Tab.Settings) })
                            Tab.Settings -> SettingsScreen()
                        }
                        // The detail page sits on top, so the list underneath keeps its search and scroll position.
                        if (detail != null) {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                GameDetailScreen(detail, onBack = { detailId = null })
                            }
                        }
                    }
                    // Below the page, not over it: a notice never covers a button.
                    NoticeBar(onAction = { action ->
                        openTab(if (action == NoticeAction.OpenStorage) Tab.Storage else Tab.Downloads)
                    })
                }
            }
        }
    }
}

/**
 * Whether the end of task [id] (now in [state]) is in front of the user, so no notice is needed:
 * its game's page is open ([detailId]), or the Downloads page is, or the Updates page while the
 * update's row stays there. A finished update leaves the Updates list (which is worked out again in
 * the background, so it may still list it for a moment): its end is always announced there.
 */
internal fun outcomeOnScreen(id: String, state: TaskState, detailId: String?, tab: Tab?, updateIds: Set<String>): Boolean =
    detailId == id || tab == Tab.Downloads || (tab == Tab.Updates && id in updateIds && state != TaskState.Done)

/** When each task entered its state ([TaskStateTimes]); provided by [AppRoot], null outside it. */
val LocalTaskStateTimes = staticCompositionLocalOf<TaskStateTimes?> { null }

/**
 * How far a rail badge is moved right of Material's spot, so it sits beside the icon, not on it.
 * The Updates icon reaches 21 of its 24 units to the right, further than the Downloads arrow.
 */
private val BadgeShift = 13.dp

/**
 * Always visible under the tabs: what is running in the background, from any page. Pressing it
 * opens the page that shows it. A failure is drawn in the error colour; a task that waits for the
 * user says "Needs you" with an attention mark instead of a spinner.
 */
@Composable
private fun ActivityIndicator(activity: Activity?, onOpen: (opensStorage: Boolean) -> Unit) {
    if (activity == null) return
    val error = MaterialTheme.colorScheme.error
    // The headline is in the error colour only when a failure is all there is.
    val accent = when {
        activity.needsYou -> MaterialTheme.colorScheme.tertiary
        activity.failed && !activity.working -> error
        else -> MaterialTheme.colorScheme.primary
    }
    Column(
        Modifier
            .padding(horizontal = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable { onOpen(activity.opensStorage) }
            // 8 dp at the sides: "Needs you" with its mark fits on one line in the 128 dp rail.
            .padding(horizontal = 8.dp, vertical = 10.dp)
            .testTag("activity-indicator")
            // One node for the whole summary: its title must not be mistaken for the game's own row.
            .clearAndSetSemantics {
                contentDescription = listOfNotNull(activity.headline, activity.jobsText, activity.failedText, activity.title, activity.status)
                    .joinToString(", ")
                role = Role.Button
                onClick(label = if (activity.opensStorage) "Open Storage" else "Open Downloads") {
                    onOpen(activity.opensStorage)
                    true
                }
            },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            when {
                activity.needsYou -> {
                    Icon(Icons.Filled.Info, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                }
                activity.working -> {
                    Spinner(Modifier.size(14.dp), color = accent)
                    Spacer(Modifier.width(6.dp))
                }
                activity.failed -> {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = error, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                }
            }
            // Wraps rather than cuts a word if a larger font makes it too wide.
            Text(
                activity.headline,
                style = MaterialTheme.typography.labelMedium,
                color = accent,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
            )
        }
        activity.jobsText?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        activity.failedText?.let { failed ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = error, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(failed, style = MaterialTheme.typography.labelMedium, color = error, fontWeight = FontWeight.SemiBold)
            }
        }
        Text(
            activity.title,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            activity.status,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        activity.fraction?.let { ProgressBar(it, Modifier.fillMaxWidth(), height = 6.dp) }
    }
}

/**
 * The oldest message in [dev.questshelf.AppServices.notices], in a strip under the page (so it
 * never covers a button). It stays until the user presses OK (a problem should not vanish before
 * it was read on a headset); the next one, if any, then takes its place. Problems, information and
 * good news look different; only good news may carry a playful line.
 */
@Composable
private fun NoticeBar(onAction: (NoticeAction) -> Unit) {
    val container = LocalContainer.current
    val notices by container.notices.pending.collectAsStateWithLifecycle()
    val notice = notices.firstOrNull() ?: return
    val (background, icon, tint) = when (notice.kind) {
        NoticeKind.Problem -> Triple(MaterialTheme.colorScheme.surfaceContainerHighest, Icons.Filled.Warning, MaterialTheme.colorScheme.error)
        NoticeKind.Info -> Triple(MaterialTheme.colorScheme.primaryContainer, Icons.Filled.Info, MaterialTheme.colorScheme.onPrimaryContainer)
        NoticeKind.Success -> Triple(MaterialTheme.colorScheme.secondaryContainer, Icons.Filled.CheckCircle, MaterialTheme.colorScheme.onSecondaryContainer)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(background)
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .testTag("notice-bar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = notice.kind.name, tint = tint, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(notice.message, style = MaterialTheme.typography.bodyLarge)
            noticeQuip(notice)?.let { Quip(it, key = notice.id) }
        }
        val more = notices.size - 1
        if (more > 0) {
            Spacer(Modifier.width(12.dp))
            Text("$more more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            QuietButton(onClick = { container.notices.dismissAll() }) { Text("Dismiss all") }
        }
        notice.action?.let { action ->
            Spacer(Modifier.width(8.dp))
            SecondaryButton(onClick = {
                container.notices.dismiss(notice.id)
                onAction(action)
            }) { Text(action.label) }
        }
        Spacer(Modifier.width(8.dp))
        PrimaryButton(onClick = { container.notices.dismiss(notice.id) }) { Text("OK") }
    }
}

/**
 * The playful-line situation of a notice: only good news about an install or an update has one.
 * A problem, information, and anything about a delete ([Cheer.Freed]) stay plain, whatever the
 * caller passed (rule 18).
 */
internal fun noticeQuip(notice: Notice): QuipSituation? {
    if (notice.kind != NoticeKind.Success) return null
    return when (notice.cheer) {
        Cheer.Installed -> QuipSituation.Installed
        Cheer.Updated -> QuipSituation.Updated
        Cheer.Freed, null -> null
    }
}
