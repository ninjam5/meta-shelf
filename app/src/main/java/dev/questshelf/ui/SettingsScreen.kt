package dev.questshelf.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.questshelf.privileged.HelperState

@Composable
fun SettingsScreen() {
    val container = LocalContainer.current
    val context = LocalContext.current
    val savedUrl by container.settings.catalogUrl.collectAsStateWithLifecycle()
    val catalog by container.catalog.state.collectAsStateWithLifecycle()
    var url by rememberSaveable(savedUrl) { mutableStateOf(savedUrl) }

    val canInstall = rememberCanInstall()
    var usageAccess by remember { mutableStateOf(container.storage.hasUsageAccess()) }
    LifecycleResumeEffect(Unit) {
        usageAccess = container.storage.hasUsageAccess()
        onPauseOrDispose { }
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        SettingsCard("Library") {
            Text(
                "Address of a catalog file (JSON) that lists your titles and where their files are. " +
                    "Leave it empty to use the built-in demo catalog.",
                color = muted,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Catalog address") },
                placeholder = { Text("http://192.168.1.20:8000/catalog.json") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        container.settings.setCatalogUrl(url)
                        container.catalog.refresh()
                    },
                ) { Text("Save and load") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        url = ""
                        container.settings.setCatalogUrl("")
                        container.catalog.refresh()
                    },
                ) { Text("Use demo catalog") }
            }
            Spacer(Modifier.height(12.dp))
            val summary = when {
                catalog.loading -> "Loading"
                catalog.catalog != null -> "${catalog.catalog?.games?.size ?: 0} titles from ${catalog.sourceLabel}"
                else -> "Nothing loaded"
            }
            Text(summary, color = muted)
            catalog.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }

        Spacer(Modifier.height(16.dp))
        SettingsCard("Permissions") {
            PermissionRow(
                title = "Install unknown apps",
                detail = "Needed to install APKs and to place game data in Android/obb.",
                granted = canInstall,
                onOpen = { openSystemScreen(context, container, SystemScreen.InstallUnknownApps) },
            )
            Spacer(Modifier.height(12.dp))
            PermissionRow(
                title = "Usage access",
                detail = "Optional. Lets the Storage page show exact app sizes, including save data.",
                granted = usageAccess,
                onOpen = { openSystemScreen(context, container, SystemScreen.UsageAccess) },
            )
        }

        Spacer(Modifier.height(16.dp))
        ArchiveHelperCard()

        Spacer(Modifier.height(16.dp))
        SettingsCard("How installing works") {
            Text(
                "Android does not let a normal app install silently, so the headset asks you to confirm each " +
                    "install and uninstall. Downloads continue while the app is in the background, and an " +
                    "interrupted download carries on from where it stopped.",
                color = muted,
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ArchiveHelperCard() {
    val container = LocalContainer.current
    val state by container.helper.state.collectAsStateWithLifecycle()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    SettingsCard("Archive helper (advanced)") {
        Text(
            "Lets QuestShelf archive games: remove a game to free space but keep its saves on the headset, so " +
                "reinstalling it later brings them back. QuestShelf works without it, with normal uninstall only.",
            color = muted,
        )
        Spacer(Modifier.height(12.dp))
        Text("Setting it up", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text("1.  Plug the headset into a PC and run this command on the PC:", color = muted)
        Text(
            "adb tcpip 5555",
            modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 2.dp),
            fontFamily = FontFamily.Monospace,
        )
        Text("     Do this again after every headset restart.", color = muted)
        Text(
            "2.  Press Connect, then choose Allow in the \"Allow USB debugging?\" prompt in the headset, with " +
                "Always allow ticked.",
            color = muted,
        )
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                helperStatusText(state),
                modifier = Modifier.weight(1f),
                color = when (state) {
                    HelperState.Connected -> MaterialTheme.colorScheme.secondary
                    is HelperState.Failed -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            Spacer(Modifier.width(12.dp))
            when (state) {
                HelperState.NotConnected, is HelperState.NotConnectedAtStart, is HelperState.Failed ->
                    Button(onClick = { container.helper.connect() }) { Text("Connect") }
                HelperState.Connecting, HelperState.WaitingForApproval, HelperState.Connected ->
                    OutlinedButton(onClick = { container.helper.disconnect() }) {
                        Text(if (state == HelperState.Connected) "Disconnect" else "Stop")
                    }
            }
        }
    }
}

/** One line about the archive helper's connection, for the Settings page. */
internal fun helperStatusText(state: HelperState): String = when (state) {
    HelperState.NotConnected -> "Not connected."
    // Calm on purpose: nobody pressed Connect, so nothing failed from the user's point of view.
    is HelperState.NotConnectedAtStart -> "Not connected. ${state.advice}"
    HelperState.Connecting -> "Connecting..."
    HelperState.WaitingForApproval ->
        "Waiting for you: choose Allow in the \"Allow USB debugging?\" prompt in the headset, with Always allow ticked."
    HelperState.Connected -> "Connected. Archive is available on the Storage page."
    is HelperState.Failed -> "Not connected. ${state.reason}"
}

@Composable
private fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(20.dp)) {
            SectionTitle(title)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun PermissionRow(title: String, detail: String, granted: Boolean, onOpen: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        if (granted) {
            Text("Allowed", color = MaterialTheme.colorScheme.secondary)
        } else {
            FilledTonalButton(onClick = onOpen) { Text("Allow") }
        }
    }
}
