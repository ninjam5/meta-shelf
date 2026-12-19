package dev.questshelf.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class Tab(val label: String, val icon: ImageVector) {
    Library("Library", Icons.Filled.Home),
    Downloads("Downloads", QuestIcons.Download),
    Storage("Storage", QuestIcons.Storage),
    Settings("Settings", Icons.Filled.Settings),
}

@Composable
fun AppRoot() {
    val container = LocalContainer.current
    var tab by rememberSaveable { mutableStateOf(Tab.Library) }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }

    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val catalog by container.catalog.state.collectAsStateWithLifecycle()
    val activeTasks = tasks.values.count { it.state.isActive }
    val detail = detailId?.let { id -> catalog.catalog?.games?.firstOrNull { it.id == id } }

    BackHandler(enabled = detail != null) { detailId = null }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Row(Modifier.fillMaxSize()) {
            NavigationRail(containerColor = MaterialTheme.colorScheme.surface) {
                Spacer(Modifier.height(12.dp))
                Tab.entries.forEach { item ->
                    NavigationRailItem(
                        selected = tab == item && detail == null,
                        onClick = {
                            tab = item
                            detailId = null
                        },
                        icon = {
                            val icon = @Composable { Icon(item.icon, null, Modifier.testTag("rail-icon-${item.label}")) }
                            if (item == Tab.Downloads && activeTasks > 0) {
                                BadgedBox(
                                    badge = {
                                        // Moved right, beside the arrow, so the number does not cover it.
                                        Badge(Modifier.offset(x = BadgeShift).testTag("rail-badge")) { Text("$activeTasks") }
                                    },
                                ) { icon() }
                            } else {
                                icon()
                            }
                        },
                        label = { Text(item.label) },
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (tab) {
                    Tab.Library -> LibraryScreen(onOpen = { detailId = it.id })
                    Tab.Downloads -> DownloadsScreen(onOpen = { detailId = it.id })
                    Tab.Storage -> StorageScreen(onOpenHelperSetup = { tab = Tab.Settings })
                    Tab.Settings -> SettingsScreen()
                }
                // The detail page sits on top, so the list underneath keeps its search and scroll position.
                if (detail != null) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        GameDetailScreen(detail, onBack = { detailId = null })
                    }
                }
                NoticeBar(Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

/** How far the Downloads badge is moved right of Material's spot, so it sits beside the arrow, not on it. */
private val BadgeShift = 10.dp

/**
 * The oldest message in [dev.questshelf.AppServices.notices], on top of every screen. It stays
 * until the user presses OK (a problem should not vanish before it was read on a headset);
 * the next one, if any, then takes its place.
 */
@Composable
private fun NoticeBar(modifier: Modifier = Modifier) {
    val container = LocalContainer.current
    val notices by container.notices.pending.collectAsStateWithLifecycle()
    val notice = notices.firstOrNull() ?: return
    Snackbar(
        modifier = modifier.padding(24.dp).widthIn(max = 760.dp),
        action = {
            TextButton(
                onClick = { container.notices.dismiss(notice.id) },
                // The theme's light blue is hard to read on the light bar; use the dark blue.
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primaryContainer),
            ) { Text("OK") }
        },
    ) {
        val more = notices.size - 1
        Text(if (more > 0) "${notice.message}  ($more more)" else notice.message)
    }
}
