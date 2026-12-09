package com.mirrorlink.clean.sniffer

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mirrorlink.clean.data.db.ProbeMacroEntity
import com.mirrorlink.clean.transport.SnifferDirection
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SnifferScreen(
    uiState: SnifferUiState,
    snifferEngine: SnifferEngine,
    rawProber: RawProber,
    macros: List<ProbeMacroEntity>,
    shellState: ShellUiState,
    shellClient: DongleShellClient,
    onSaveMacro: (name: String, fourCc: String, subtype: Int, payload: String, isHex: Boolean) -> Unit,
    onDeleteMacro: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Live Frames", "Dongle Logs", "Raw Prober", "Shell")
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    Column(modifier = modifier.fillMaxSize()) {
        SecondaryTabRow(selectedTabIndex = selectedTab) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(title, maxLines = 1) },
                )
            }
        }

        when (selectedTab) {
            0 -> LiveFramesTab(
                uiState = uiState,
                snifferEngine = snifferEngine,
                onExportDownloads = { fmt -> scope.launch { snifferEngine.exportToDownloads(context, fmt) } },
                onExportSaf = { uri, fmt -> scope.launch { snifferEngine.exportToSafUri(context, uri, fmt) } },
            )
            1 -> DongleLogsTab(uiState.dongleLogs)
            2 -> RawProberTab(
                rawProber = rawProber,
                macros = macros,
                onSaveMacro = onSaveMacro,
                onDeleteMacro = onDeleteMacro,
            )
            3 -> DongleShellTab(shellState = shellState, shellClient = shellClient)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LiveFramesTab(
    uiState: SnifferUiState,
    snifferEngine: SnifferEngine,
    onExportDownloads: (ExportFormat) -> Unit,
    onExportSaf: (android.net.Uri, ExportFormat) -> Unit,
) {
    var exportMenuOpen by remember { mutableStateOf(false) }
    var pendingSafFormat by remember { mutableStateOf(ExportFormat.JSONL) }

    val safLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-ndjson"),
    ) { uri ->
        if (uri != null) onExportSaf(uri, pendingSafFormat)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            ) {
                FilterChip(
                    selected = uiState.hidePings,
                    onClick = { snifferEngine.setHidePings(!uiState.hidePings) },
                    label = { Text("Hide 00000000 Pings") },
                )
                FilterChip(
                    selected = uiState.filterDirection == SnifferDirection.TX,
                    onClick = {
                        snifferEngine.setFilterDirection(
                            if (uiState.filterDirection == SnifferDirection.TX) null else SnifferDirection.TX
                        )
                    },
                    label = { Text("TX") },
                )
                FilterChip(
                    selected = uiState.filterDirection == SnifferDirection.RX,
                    onClick = {
                        snifferEngine.setFilterDirection(
                            if (uiState.filterDirection == SnifferDirection.RX) null else SnifferDirection.RX
                        )
                    },
                    label = { Text("RX") },
                )
                FilterChip(
                    selected = uiState.decryptViewEnabled,
                    onClick = { snifferEngine.setDecryptViewEnabled(!uiState.decryptViewEnabled) },
                    leadingIcon = { Icon(Icons.Rounded.LockOpen, null, Modifier.size(16.dp)) },
                    label = { Text("AES/ARC4 View") },
                )
                FilterChip(
                    selected = uiState.bookmarkedOnly,
                    onClick = { snifferEngine.setBookmarkedOnly(!uiState.bookmarkedOnly) },
                    label = { Text("Bookmarks") },
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            ) {
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = snifferEngine::setSearchQuery,
                    label = { Text("Search hex / ASCII") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = uiState.filterVerb,
                    onValueChange = snifferEngine::setFilterVerb,
                    label = { Text("FourCC") },
                    singleLine = true,
                    modifier = Modifier.width(100.dp),
                )
            }

            if (uiState.lastExportNote.isNotBlank()) {
                Text(
                    text = uiState.lastExportNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }

            if (uiState.decryptViewEnabled) {
                Text(
                    text = "AES/ARC4 View enabled (decrypts CUST/FILE frames if cipher keyHex is set in Settings -> Protocol Spec; SYNC/APP_/MIRR are plaintext)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }

            Text(
                text = "Showing ${uiState.frames.size} (Total captured: ${uiState.totalCapturedCount} / 50k ring)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (uiState.frames.isEmpty() && uiState.totalCapturedCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                ) {
                    Text(
                        text = "All ${uiState.totalCapturedCount} frames hidden by active filters.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = {
                        snifferEngine.setHidePings(false)
                        snifferEngine.setFilterDirection(null)
                        snifferEngine.setFilterVerb("")
                        snifferEngine.setSearchQuery("")
                        snifferEngine.setBookmarkedOnly(false)
                    }) {
                        Text("Show All")
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(uiState.frames, key = { it.id }) { rec ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = when (rec.direction) {
                                SnifferDirection.TX -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                SnifferDirection.DONGLE_LOG -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)
                                SnifferDirection.RX -> MaterialTheme.colorScheme.surfaceContainerLow
                            },
                        ),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "${rec.direction.name} • ${rec.fourCc ?: "RAW"} • ${rec.lengthBytes}B • ${rec.summary}",
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = { snifferEngine.toggleBookmark(rec.id) },
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(
                                        imageVector = if (rec.bookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                                        contentDescription = "Bookmark frame",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            Text(
                                text = rec.hexPreview,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                            Text(
                                text = rec.asciiPreview,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (rec.jsonOverlay != null) {
                                Text(
                                    text = "JSON: ${rec.jsonOverlay}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                            if (uiState.decryptViewEnabled && rec.decryptedHex != null) {
                                Text(
                                    text = "DECRYPTED: ${rec.decryptedAscii ?: ""} [${rec.decryptedHex}]",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(80.dp)) }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp),
        ) {
            HorizontalFloatingToolbar(
                expanded = true,
                colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
            ) {
                IconButton(onClick = { snifferEngine.setPaused(!uiState.paused) }) {
                    Icon(
                        if (uiState.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = if (uiState.paused) "Resume" else "Pause",
                    )
                }
                IconButton(onClick = { snifferEngine.clear() }) {
                    Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear ring")
                }
                Box {
                    IconButton(onClick = { exportMenuOpen = true }) {
                        Icon(Icons.Rounded.Download, contentDescription = "Export capture")
                    }
                    DropdownMenu(expanded = exportMenuOpen, onDismissRequest = { exportMenuOpen = false }) {
                        ExportFormat.entries.forEach { fmt ->
                            DropdownMenuItem(
                                text = { Text("Save .${fmt.ext} to Downloads (5MB rotate)") },
                                onClick = {
                                    exportMenuOpen = false
                                    onExportDownloads(fmt)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Export .jsonl via SAF...") },
                            onClick = {
                                exportMenuOpen = false
                                pendingSafFormat = ExportFormat.JSONL
                                safLauncher.launch("ld36_capture.jsonl")
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DongleLogsTab(logs: List<SnifferRecord>) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (logs.isEmpty()) {
            item {
                Text(
                    "No LOG_ (message_trans_log) frames captured yet. Connect LD36 or enable Mock LD36.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(logs, key = { it.id }) { log ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Text(
                    text = "[${log.timestampMs}] ${log.summary}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                )
            }
        }
    }
}

@Composable
private fun RawProberTab(
    rawProber: RawProber,
    macros: List<ProbeMacroEntity>,
    onSaveMacro: (name: String, fourCc: String, subtype: Int, payload: String, isHex: Boolean) -> Unit,
    onDeleteMacro: (Long) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var payloadText by remember { mutableStateOf("""{"cmd":"get_devinfo"}""") }
    var isHexMode by remember { mutableStateOf(false) }
    var autoFrame by remember { mutableStateOf(true) }
    var fourCc by remember { mutableStateOf("APP_") }
    var subtypeStr by remember { mutableStateOf("1") }
    var macroName by remember { mutableStateOf("") }
    var repeatSending by remember { mutableStateOf(false) }
    var statusNote by remember { mutableStateOf("") }

    val subtype = subtypeStr.toIntOrNull() ?: 0
    val preview = rawProber.buildProbe(payloadText, isHexMode, autoFrame, fourCc, subtype)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Hex Mode", style = MaterialTheme.typography.labelLarge)
            Switch(checked = isHexMode, onCheckedChange = { isHexMode = it })
            Text("Auto 16B Frame", style = MaterialTheme.typography.labelLarge)
            Switch(checked = autoFrame, onCheckedChange = { autoFrame = it })
        }

        if (autoFrame) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = fourCc,
                    onValueChange = { fourCc = it.take(4) },
                    label = { Text("FourCC") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = subtypeStr,
                    onValueChange = { subtypeStr = it },
                    label = { Text("Subtype") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        OutlinedTextField(
            value = payloadText,
            onValueChange = { payloadText = it },
            label = { Text(if (isHexMode) "Hex bytes (whitespace-tolerant)" else "UTF-8 / JSON payload") },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                when (preview) {
                    is ProbeBuildResult.Blocked -> Text(
                        text = preview.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    is ProbeBuildResult.Ready -> {
                        Text("Wire Preview (${preview.wireBytes.size}B):", style = MaterialTheme.typography.labelMedium)
                        Text(
                            text = preview.previewHex,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    if (preview is ProbeBuildResult.Ready) {
                        val ok = rawProber.sendOnce(preview, fourCc, subtype, autoFrame)
                        statusNote = if (ok) "Sent ${preview.summary}" else "Send failed (session not open)"
                    }
                },
                enabled = preview is ProbeBuildResult.Ready,
            ) {
                Icon(Icons.Rounded.Send, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Send Once")
            }

            OutlinedButton(
                onClick = {
                    if (repeatSending) {
                        rawProber.stopRepeat()
                        repeatSending = false
                    } else if (preview is ProbeBuildResult.Ready) {
                        repeatSending = true
                        rawProber.startRepeat(scope, preview, fourCc, subtype, autoFrame, ratePerSec = 10, count = 10) {
                            repeatSending = false
                        }
                    }
                },
                enabled = repeatSending || preview is ProbeBuildResult.Ready,
            ) {
                Text(if (repeatSending) "Stop Repeat" else "Burst 10x (10/s)")
            }
        }

        if (statusNote.isNotBlank()) {
            Text(statusNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }

        // Save Macro
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = macroName,
                onValueChange = { macroName = it },
                label = { Text("Macro name") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = {
                    if (macroName.isNotBlank()) {
                        onSaveMacro(macroName, fourCc, subtype, payloadText, isHexMode)
                        macroName = ""
                    }
                },
            ) {
                Text("Save Macro")
            }
        }

        Text("Saved Probe Macros", style = MaterialTheme.typography.titleSmall)
        macros.forEach { m ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(m.name, style = MaterialTheme.typography.labelLarge)
                        Text(
                            "${m.fourCc}[${m.subtype}] ${m.payloadText}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                    OutlinedButton(onClick = {
                        fourCc = m.fourCc
                        subtypeStr = m.subtype.toString()
                        payloadText = m.payloadText
                        isHexMode = m.isHex
                    }) { Text("Load") }
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = { onDeleteMacro(m.id) }) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = "Delete macro")
                    }
                }
            }
        }
    }
}

@Composable
private fun DongleShellTab(
    shellState: ShellUiState,
    shellClient: DongleShellClient,
) {
    var host by remember { mutableStateOf(shellState.host) }
    var portStr by remember { mutableStateOf(shellState.port.toString()) }
    var command by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Host (RNDIS 192.168.119.1)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = portStr,
                onValueChange = { portStr = it },
                label = { Text("Port") },
                singleLine = true,
                modifier = Modifier.width(90.dp),
            )
            Button(
                onClick = {
                    if (shellState.connected) shellClient.disconnect()
                    else shellClient.connect(host, portStr.toIntOrNull() ?: 23)
                },
            ) {
                Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (shellState.connected) "Close" else "Connect")
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        ) {
            DongleShellClient.DIAGNOSTIC_PRESETS.forEach { (label, cmd) ->
                AssistChip(
                    onClick = { shellClient.sendCommand(cmd) },
                    enabled = shellState.connected,
                    label = { Text(label) },
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            Text(
                text = shellState.transcript,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                label = { Text("Shell command") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    if (command.isNotBlank()) {
                        shellClient.sendCommand(command)
                        command = ""
                    }
                },
                enabled = shellState.connected,
            ) {
                Text("Run")
            }
        }
    }
}
