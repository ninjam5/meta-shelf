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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.data.Game
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.AvailableUpdate
import dev.questshelf.update.INSTALLED_ELSEWHERE_NOTE
import dev.questshelf.update.NotOfferedUpdate
import dev.questshelf.update.UPDATES_EXPLANATION
import dev.questshelf.update.lastCheckedText
import dev.questshelf.update.updateAllChoice
import dev.questshelf.update.updateAllLeftOutText
import dev.questshelf.update.updateSizeLines
import dev.questshelf.update.versionLine
import dev.questshelf.util.formatBytes

/**
 * Installed games whose catalog entry is newer: what each update downloads and skips, and the
 * buttons to run it. An update is the normal download-and-install job (`GameTaskManager`).
 */
@Composable
fun UpdatesScreen(onOpen: (Game) -> Unit) {
    val container = LocalContainer.current
    val state by container.updates.state.collectAsStateWithLifecycle()
    val tasks by container.tasks.tasks.collectAsStateWithLifecycle()
    val catalog by container.catalog.state.collectAsStateWithLifecycle()
    val ledger by container.installedApps.ledger.collectAsStateWithLifecycle()
    // Read the clock again every 30 s, so "Last checked just now" moves on while the page is open.
    val now = rememberNow()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Updates", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(lastCheckedText(state.lastCheckedAt, now), style = MaterialTheme.typography.bodySmall, color = muted)
                InstalledScanLine()
            }
            if (state.items.size > 1) {
                PrimaryButton(
                    onClick = {
                        // Each one goes through the normal job; installs still happen one at a time.
                        val choice = updateAllChoice(
                            state.items,
                            isBusy = { game -> tasks[game.id]?.state?.isBusy == true },
                            // Refused for this very entry: a retry would fail again. A newer entry may work.
                            isBlocked = { game ->
                                val task = tasks[game.id]
                                task != null && task.game == game && (task.state as? TaskState.Failed)?.blocked == true
                            },
                        )
                        choice.start.forEach { container.tasks.start(it) }
                        updateAllLeftOutText(choice.blocked)?.let(container.notices::show)
                    },
                ) { Text("Update all") }
                Spacer(Modifier.width(12.dp))
            }
            SecondaryButton(onClick = { container.updates.checkNow() }, enabled = !state.checking) {
                if (state.checking) {
                    Spinner(Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Checking")
                } else {
                    Text("Check for updates")
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(UPDATES_EXPLANATION, style = MaterialTheme.typography.bodyMedium, color = muted)
        state.error?.let {
            Spacer(Modifier.height(8.dp))
            Banner(
                text = it,
                isError = true,
                // The list below then comes from the saved copy of the library.
                detail = savedCopyText(catalog, now)?.let { saved -> "$saved The list below is based on it." },
                actionLabel = if (state.checking) "Trying again" else "Try again",
                actionBusy = state.checking,
                onAction = { container.updates.checkNow() },
            )
        }
        Spacer(Modifier.height(8.dp))
        InstallPermissionBanner()
        Spacer(Modifier.height(8.dp))

        if (!updatesHasRows(state)) {
            val empty = updatesEmptyState(catalog.catalog != null, state.checking, state.error, ledger.source, ledger.entries.size)
            Box(Modifier.fillMaxSize().padding(bottom = 48.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when (empty) {
                        UpdatesEmpty.LookingAtInstalled -> {
                            Spinner(Modifier.size(32.dp))
                            Spacer(Modifier.height(12.dp))
                            // Plain only: no playful line until something is known.
                            Text("Looking at what is installed…", style = MaterialTheme.typography.titleMedium)
                        }
                        UpdatesEmpty.Checking -> {
                            Spinner(Modifier.size(32.dp))
                            Spacer(Modifier.height(12.dp))
                            Text("Checking for updates…", style = MaterialTheme.typography.titleMedium)
                            Quip(QuipSituation.CheckingUpdates, key = "updates")
                        }
                        UpdatesEmpty.CouldNotCheck, UpdatesEmpty.CouldNotScan -> {
                            Text(
                                "Couldn't check for updates",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                if (empty == UpdatesEmpty.CouldNotScan) {
                                    COULD_NOT_SCAN_TEXT
                                } else {
                                    "QuestShelf needs your library to compare with what is installed. The reason is above."
                                },
                                modifier = Modifier.widthIn(max = 560.dp),
                                color = muted,
                                textAlign = TextAlign.Center,
                            )
                        }
                        // Plain only (rule 18): it rests on a list the latest scan could not confirm.
                        UpdatesEmpty.ScanFailedListShown -> {
                            Text(SCAN_FAILED_LIST_TITLE, style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                scanFailedListText(ledger.scannedAt, now),
                                modifier = Modifier.widthIn(max = 560.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = muted,
                                textAlign = TextAlign.Center,
                            )
                        }
                        UpdatesEmpty.UpToDate -> {
                            Text("Everything is up to date", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "When your library lists a newer version of an installed game, it shows up here.",
                                modifier = Modifier.widthIn(max = 560.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = muted,
                                textAlign = TextAlign.Center,
                            )
                            Quip(QuipSituation.UpToDate, key = "updates")
                        }
                    }
                }
            }
            return@Column
        }

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            items(state.items, key = { it.game.id }) { item ->
                UpdateRow(item, tasks[item.game.id], onClick = { onOpen(item.game) })
            }
            // Newer entries the job would refuse: listed with why, never with an Update button.
            if (state.notOffered.isNotEmpty()) {
                item(key = "not-offered-title") {
                    Column(Modifier.padding(top = 8.dp)) {
                        SectionTitle(NOT_OFFERED_TITLE)
                        Text(NOT_OFFERED_INTRO, style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                }
                items(state.notOffered, key = { "not-offered:" + it.game.id }) { item ->
                    val installed = ledger.entries.firstOrNull { it.packageName == item.game.packageName }
                    NotOfferedRow(item, installed?.versionName, installed?.versionCode, onClick = { onOpen(item.game) })
                }
            }
        }
    }
}

/** A newer entry that is not offered as an update: what it is and why, and no button that would start it. */
@Composable
private fun NotOfferedRow(item: NotOfferedUpdate, installedName: String?, installedCode: Long?, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(Modifier.padding(16.dp)) {
            GameArt(item.game, Modifier.size(72.dp), preferBanner = false)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(item.game.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(notOfferedVersionLine(item, installedName, installedCode), style = MaterialTheme.typography.bodyMedium, color = muted)
                Spacer(Modifier.height(4.dp))
                Text(item.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
        }
    }
}

/**
 * The one-line summary of an update for its row: "Downloads 1.2 GB  ·  skips 7.3 GB  ·  needs 2.7 GB
 * free". The full lines ([updateSizeLines]) are behind "Details".
 */
internal fun updateSummaryLine(item: AvailableUpdate): String {
    val plan = item.plan
    fun size(bytes: Long) = if (bytes >= 0) formatBytes(bytes) else "size not given"
    return listOfNotNull(
        "Downloads ${size(plan.downloadBytes)}",
        if (plan.skipped.isNotEmpty()) "skips ${size(plan.skippedBytes)} unchanged" else null,
        if (plan.toCheck.isNotEmpty()) "checks ${size(plan.toCheckBytes)} first" else null,
        plan.freeSpaceNeeded(0)?.let { "needs ${formatBytes(it)} free" },
    ).joinToString("  ·  ")
}

/**
 * Whether the row shows the note that another app installed the game. When this update was refused
 * ([TaskState.Failed] with `blocked`), the refusal under it already says why, so the general note
 * waits behind Details ([details] open) rather than adding another paragraph.
 */
internal fun showInstallerNote(item: AvailableUpdate, task: GameTask?, details: Boolean): Boolean {
    if (!item.installedByAnotherApp) return false
    val refused = (task?.state as? TaskState.Failed)?.blocked == true
    return !refused || details
}

@Composable
private fun UpdateRow(item: AvailableUpdate, task: GameTask?, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var details by rememberSaveable(item.game.id) { mutableStateOf(false) }
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(Modifier.padding(16.dp)) {
            GameArt(item.game, Modifier.size(72.dp), preferBanner = false)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(item.game.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(versionLine(item), style = MaterialTheme.typography.bodyMedium, color = muted)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(updateSummaryLine(item), modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.width(8.dp))
                    QuietButton(onClick = { details = !details }) { Text(if (details) "Hide details" else "Details") }
                }
                if (details) {
                    updateSizeLines(item.plan).forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                }
                if (showInstallerNote(item, task, details)) {
                    Spacer(Modifier.height(4.dp))
                    Text(INSTALLED_ELSEWHERE_NOTE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                if (task != null) {
                    Spacer(Modifier.height(10.dp))
                    TaskProgress(task, Modifier.fillMaxWidth())
                }
            }
            Spacer(Modifier.width(16.dp))
            GameActions(item.game)
        }
    }
}
