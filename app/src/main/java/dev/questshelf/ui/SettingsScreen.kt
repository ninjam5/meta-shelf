package dev.questshelf.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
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
    val playful by container.settings.playfulMessages.collectAsStateWithLifecycle()
    var url by rememberSaveable(savedUrl) { mutableStateOf(savedUrl) }
    var askDemo by remember { mutableStateOf(false) }
    val urlProblem = catalogUrlProblem(url)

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
                isError = urlProblem != null,
                supportingText = urlProblem?.let { problem -> { Text(problem) } },
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PrimaryButton(
                    onClick = {
                        container.settings.setCatalogUrl(url)
                        container.catalog.refresh()
                    },
                    enabled = urlProblem == null && !catalog.loading,
                ) { Text("Save and load") }
                Spacer(Modifier.width(12.dp))
                SecondaryButton(
                    onClick = { if (savedUrl.isBlank()) container.catalog.refresh() else askDemo = true },
                    enabled = !catalog.loading,
                ) { Text("Use demo catalog") }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (catalog.loading) {
                    Spinner(Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                }
                val summary = when {
                    catalog.loading -> "Loading from ${catalogFrom(catalog)}…"
                    catalog.catalog != null && catalog.fromSavedCopy ->
                        "${catalog.catalog?.games?.size ?: 0} titles from the saved copy of ${catalog.sourceLabel}"
                    catalog.catalog != null -> "${catalog.catalog?.games?.size ?: 0} titles from ${catalog.sourceLabel}"
                    else -> "Nothing loaded"
                }
                Text(summary, color = muted, modifier = Modifier.testTag("catalog-summary"))
            }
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
        SettingsCard("Display") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Playful messages", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "A light second line under some waits and finished jobs. The plain status above it says the " +
                            "same without the joke. Never shown for problems, deleting or archiving.",
                        style = MaterialTheme.typography.bodySmall,
                        color = muted,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = playful,
                    onCheckedChange = { container.settings.setPlayfulMessages(it) },
                    modifier = Modifier.testTag("playful-switch"),
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        VrpMirrorCard()

        Spacer(Modifier.height(16.dp))
        ArchiveHelperCard()

        Spacer(Modifier.height(16.dp))
        SettingsCard("How installing works") {
            Text(
                "Android does not let a normal app install silently, so the headset asks you to confirm each " +
                    "install and uninstall. Downloads continue while QuestShelf is in the background, and an " +
                    "interrupted download carries on from where it stopped. The install itself waits until you " +
                    "come back to QuestShelf, because the headset only shows its prompt then.",
                color = muted,
            )
        }
        Spacer(Modifier.height(24.dp))
    }

    if (askDemo) {
        UseDemoCatalogDialog(
            url = savedUrl,
            onDismiss = { askDemo = false },
            onConfirm = {
                askDemo = false
                url = ""
                container.settings.setCatalogUrl("")
                container.catalog.refresh()
            },
        )
    }
}

@Composable
private fun ArchiveHelperCard() {
    val container = LocalContainer.current
    val state by container.helper.state.collectAsStateWithLifecycle()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val requester = remember { BringIntoViewRequester() }
    // When the connection changes after the page opened (Connect pressed, approval asked), the
    // card comes into view: it sits below the fold.
    var firstState by remember { mutableStateOf<HelperState?>(null) }
    LaunchedEffect(state) {
        if (firstState == null) firstState = state else requester.bringIntoView()
    }
    Column(Modifier.bringIntoViewRequester(requester)) {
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
                if (state == HelperState.Connecting) {
                    Spinner(Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                }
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
                        PrimaryButton(onClick = { container.helper.connect() }) { Text("Connect") }
                    HelperState.Connecting, is HelperState.WaitingForApproval, HelperState.Connected ->
                        SecondaryButton(onClick = { container.helper.disconnect() }) {
                            Text(if (state == HelperState.Connected) "Disconnect" else "Stop")
                        }
                }
            }
            (state as? HelperState.WaitingForApproval)?.let { waiting ->
                ApprovalCountdown(waiting.sinceMs)
            }
        }
    }
}

/**
 * How long the headset keeps waiting for "Allow USB debugging?" to be answered: a bar that runs
 * down over [HelperState.APPROVAL_WINDOW_MS] from [sinceMs], when the connection attempt began (it
 * comes with the helper's state, so leaving and reopening the page does not restart it). Plain
 * words only.
 */
@Composable
private fun ApprovalCountdown(sinceMs: Long) {
    val now = rememberNow(1_000)
    val left = approvalTimeLeft(now - sinceMs)
    Spacer(Modifier.height(10.dp))
    ProgressBar(left.toFloat() / HelperState.APPROVAL_WINDOW_MS, Modifier.fillMaxWidth())
    Spacer(Modifier.height(6.dp))
    Text(
        approvalLeftText(left),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Milliseconds left to answer the headset's prompt, [elapsedMs] after the wait began. */
internal fun approvalTimeLeft(elapsedMs: Long): Long = (HelperState.APPROVAL_WINDOW_MS - elapsedMs).coerceIn(0, HelperState.APPROVAL_WINDOW_MS)

/** "About 1 min 40 s left to answer the prompt in the headset." */
internal fun approvalLeftText(leftMs: Long): String {
    val seconds = (leftMs + 999) / 1000
    if (seconds <= 0) return "The headset stops waiting about now. If it gives up, press Connect again."
    val time = if (seconds >= 60) "${seconds / 60} min ${seconds % 60} s" else "$seconds s"
    return "About $time left to answer the prompt in the headset."
}

/** One line about the archive helper's connection, for the Settings page. */
internal fun helperStatusText(state: HelperState): String = when (state) {
    HelperState.NotConnected -> "Not connected."
    // Calm on purpose: nobody pressed Connect, so nothing failed from the user's point of view.
    is HelperState.NotConnectedAtStart -> "Not connected. ${state.advice}"
    HelperState.Connecting -> "Connecting..."
    is HelperState.WaitingForApproval ->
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
            TonalButton(onClick = onOpen) { Text("Allow") }
        }
    }
}

@Composable
private fun VrpMirrorCard() {
    val container = LocalContainer.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val enabled by container.settings.vrpMirrorEnabled.collectAsStateWithLifecycle()
    val mirrorUrl by container.settings.vrpMirrorUrl.collectAsStateWithLifecycle()
    val apiKey by container.settings.vrpApiKey.collectAsStateWithLifecycle()
    val password by container.settings.vrpArchivePassword.collectAsStateWithLifecycle()

    SettingsCard("Game library") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Rookie mirror", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Shows the Rookie community mirror's list instead of the catalog address above. Its " +
                        "list arrives inside one protected archive of about 64 MB, so the first load " +
                        "takes a few seconds and needs the network.",
                    style = MaterialTheme.typography.bodySmall,
                    color = muted,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = enabled,
                onCheckedChange = {
                    container.settings.setVrpMirrorEnabled(it)
                    // This switch decides which library is loaded, so pressing it is the request to
                    // load it - the mirror's list, or their own address again. The catalog-address card
                    // has always reloaded on save; a switch that only took effect on the next reload
                    // read as dead, which is what it did on a headset.
                    container.catalog.refresh()
                },
                modifier = Modifier.testTag("vrp-switch"),
            )
        }
        if (enabled) {
            MirrorField("Mirror address", mirrorUrl, { container.settings.setVrpMirrorUrl(it) }, "vrp-url")
            MirrorField("API key", apiKey, { container.settings.setVrpApiKey(it) }, "vrp-key")
            MirrorField(
                "Archive password",
                password,
                { container.settings.setVrpArchivePassword(it) },
                "vrp-password",
            )
            Text(
                "Leave these as they are unless the mirror tells you otherwise. The key and the password " +
                    "are secrets: QuestShelf sends them only to this address and never shows them " +
                    "somewhere else.",
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
        }
    }
}

@Composable
private fun MirrorField(label: String, value: String, onChange: (String) -> Unit, tag: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp).testTag(tag),
    )
}
