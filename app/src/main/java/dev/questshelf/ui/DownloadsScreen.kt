package dev.questshelf.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.data.Game
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.util.formatBytes
import dev.questshelf.util.formatEta

/**
 * Where a task sorts on the Downloads page: the one that needs the user (a system prompt) first,
 * then running ones, ready ones, failed, paused, done. Rows only move when their group changes.
 */
internal fun downloadGroup(state: TaskState): Int = when {
    state == TaskState.Installing -> 0
    state.isBusy -> 1
    state is TaskState.ReadyToInstall -> 2
    state is TaskState.Failed -> 3
    state is TaskState.Paused -> 4
    else -> 5
}

/**
 * The page's old header sum. It counted paused downloads in the time left and a queued update at the
 * game's full size; the page uses [downloadsHeader] instead. Only `ScreenTextTest` still calls it.
 */
@Deprecated("Counts paused downloads in the time left; use downloadsHeader", ReplaceWith("downloadsHeader(tasks, emptyMap())"))
internal fun downloadsSummary(tasks: Collection<GameTask>): String? {
    val unfinished = tasks.filter { it.state.isActive || it.state is TaskState.Paused }
    if (unfinished.isEmpty()) return null
    var left = 0L
    var known = true
    var speed = 0L
    for (task in unfinished) {
        when (val state = task.state) {
            is TaskState.Downloading -> if (state.totalBytes > 0) {
                left += state.totalBytes - state.doneBytes
                speed = maxOf(speed, state.bytesPerSecond)
            } else {
                known = false
            }
            is TaskState.Paused -> if (state.totalBytes > 0) left += state.totalBytes - state.doneBytes else known = false
            is TaskState.Preparing, is TaskState.WaitingForDownload ->
                if (task.game.totalBytes > 0) left += task.game.totalBytes else known = false
            else -> Unit
        }
    }
    // Not all of them download: some install or wait for Install. "Tasks" stays true for all.
    val count = if (unfinished.size == 1) "1 task" else "${unfinished.size} tasks"
    val parts = mutableListOf(count)
    if (known && left > 0) {
        parts += "${formatBytes(left)} left"
        formatEta(left, speed).takeIf { it.isNotEmpty() }?.let { parts += "about ${it.removeSuffix(" left")}" }
    }
    return parts.joinToString("  ·  ")
}

@Composable
fun DownloadsScreen(onOpen: (Game) -> Unit) {
    val container = LocalContainer.current
    val openTab = LocalOpenTab.current
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val versions = rememberInstalledVersions()
    val list = tasks.values.sortedWith(compareBy({ downloadGroup(it.state) }, { it.game.title.lowercase() }))
    val done = list.filter { it.state is TaskState.Done }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Downloads", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                downloadsHeader(list, versions)?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (done.size > 1) {
                QuietButton(onClick = { done.forEach { container.tasks.dismiss(it.game.id) } }) { Text("Clear finished") }
            }
        }
        Spacer(Modifier.height(8.dp))
        InstallPermissionBanner()
        Spacer(Modifier.height(8.dp))

        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(bottom = 48.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Nothing is downloading.", style = MaterialTheme.typography.titleMedium)
                    Text("Pick something from the Library.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Quip(QuipSituation.DownloadsEmpty, key = "downloads")
                    Spacer(Modifier.height(16.dp))
                    PrimaryButton(onClick = { openTab(Tab.Library) }) { Text("Go to Library") }
                }
            }
            return@Column
        }

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            items(list, key = { it.game.id }) { task ->
                Card(
                    onClick = { onOpen(task.game) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        GameArt(task.game, Modifier.size(72.dp), preferBanner = false)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                task.game.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(8.dp))
                            TaskProgress(task, Modifier.fillMaxWidth())
                        }
                        Spacer(Modifier.width(16.dp))
                        if (task.state is TaskState.Done) {
                            // Takes the row off this page; the game stays installed. Not "Clear", which
                            // sat beside Uninstall and could be read as removing the game.
                            QuietButton(onClick = { container.tasks.dismiss(task.game.id) }) { Text("Remove from list") }
                        }
                        GameActions(task.game)
                    }
                }
            }
        }
    }
}
