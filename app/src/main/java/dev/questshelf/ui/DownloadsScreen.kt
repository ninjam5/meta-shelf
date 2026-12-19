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

/**
 * Where a task sorts on the Downloads page: the one that needs the user (a system prompt) first,
 * then running ones, ready ones, failed, paused, done. Rows only move when their group changes.
 */
internal fun downloadGroup(state: TaskState): Int = when {
    state == TaskState.Installing -> 0
    state.isBusy -> RUNNING_GROUP
    state is TaskState.ReadyToInstall -> 2
    state is TaskState.Failed -> 3
    state is TaskState.Paused -> 4
    else -> 5
}

/**
 * Where [task] sorts on the Downloads page: as [downloadGroup] of its state, except a stop that
 * waits for Android's answer ([stopWaitsForAndroid]), which does not need the user: it sorts with
 * the running ones, as it is counted with the installs.
 */
internal fun downloadGroup(task: GameTask): Int =
    if (stopWaitsForAndroid(task)) RUNNING_GROUP else downloadGroup(task.state)

/** [downloadGroup] of a running task. */
private const val RUNNING_GROUP = 1

@Composable
fun DownloadsScreen(onOpen: (Game) -> Unit) {
    val container = LocalContainer.current
    val openTab = LocalOpenTab.current
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val versions = rememberInstalledVersions()
    val list = tasks.values.sortedWith(compareBy({ downloadGroup(it) }, { it.game.title.lowercase() }))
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
