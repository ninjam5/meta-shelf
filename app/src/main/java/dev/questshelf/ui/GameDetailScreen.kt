package dev.questshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.questshelf.archive.archivedDetailLine
import dev.questshelf.data.Game
import dev.questshelf.util.formatBytes

@Composable
fun GameDetailScreen(game: Game, onBack: () -> Unit) {
    val container = LocalContainer.current
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val versions by container.installedApps.versions.collectAsStateWithLifecycle()
    val archived = rememberArchivedVersions()
    val archivedRecord = rememberArchivedRecords()[game.packageName]
    val taskState = tasks[game.id]?.state
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        TextButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Back")
        }
        Spacer(Modifier.height(8.dp))

        Row {
            GameArt(game, Modifier.size(168.dp), preferBanner = false)
            Spacer(Modifier.width(24.dp))
            Column(Modifier.weight(1f)) {
                Text(game.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                if (game.developer.isNotBlank()) {
                    Text(game.developer, style = MaterialTheme.typography.titleMedium, color = muted)
                }
                Spacer(Modifier.height(6.dp))
                val installedVersion = versions[game.packageName]
                val facts = listOf(
                    if (game.versionName.isNotBlank()) "Version ${game.versionName}" else "",
                    if (game.totalBytes > 0) formatBytes(game.totalBytes) else "",
                    when (statusOf(game, versions, archived)) {
                        InstallStatus.Installed -> "Installed"
                        InstallStatus.UpdateAvailable -> "Installed build $installedVersion, catalog has ${game.versionCode}"
                        InstallStatus.NotInstalled -> ""
                        // statusOf only says Archived when there is a record.
                        InstallStatus.Archived, InstallStatus.ArchivedCatalogOlder ->
                            archivedRecord?.let(::archivedDetailLine) ?: "Archived"
                    },
                ).filter { it.isNotEmpty() }
                Text(facts.joinToString("  ·  "), style = MaterialTheme.typography.bodyMedium, color = muted)
                Spacer(Modifier.height(16.dp))
                GameActions(game)
                Spacer(Modifier.height(12.dp))
                TaskProgress(taskState, Modifier.fillMaxWidth())
            }
        }

        Spacer(Modifier.height(16.dp))
        InstallPermissionBanner()

        if (game.genres.isNotEmpty() || game.tags.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(game.genres + game.tags) { label ->
                    // A plain label: an outlined chip looked like a button that did nothing.
                    Text(
                        label,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = muted,
                    )
                }
            }
        }

        if (game.description.isNotBlank()) {
            Spacer(Modifier.height(16.dp))
            SectionTitle("About")
            Spacer(Modifier.height(6.dp))
            Text(game.description, style = MaterialTheme.typography.bodyLarge)
        }

        if (game.screenshots.isNotEmpty()) {
            Spacer(Modifier.height(20.dp))
            SectionTitle("Screenshots")
            Spacer(Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items(game.screenshots) { url ->
                    AsyncImage(
                        model = url,
                        contentDescription = null,
                        modifier = Modifier
                            .height(220.dp)
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
        }

        Spacer(Modifier.height(20.dp))
        SectionTitle("Files")
        Spacer(Modifier.height(6.dp))
        game.apks.forEach { file ->
            FileLine("App", file.fileName, file.size)
        }
        game.obbs.forEach { file ->
            FileLine("Game data", file.fileName, file.size)
        }
        Spacer(Modifier.height(6.dp))
        Text(game.packageName, style = MaterialTheme.typography.bodySmall, color = muted)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun FileLine(kind: String, name: String, size: Long) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            kind,
            modifier = Modifier.width(96.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(
            if (size > 0) formatBytes(size) else "",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
