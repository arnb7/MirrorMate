package com.mirrorlink.clean.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.data.SettingsStore
import com.mirrorlink.clean.data.ThemeMode
import com.mirrorlink.clean.protocol.ProtocolLoader
import com.mirrorlink.clean.protocol.ProtocolSpec
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    protocolSpec: ProtocolSpec,
    settingsStore: SettingsStore,
    onOpenLocalOta: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var catalogUrl by remember(settings.catalogBaseUrl) { mutableStateOf(settings.catalogBaseUrl) }
    var ossUrl by remember(settings.ossBaseUrl) { mutableStateOf(settings.ossBaseUrl) }
    var adbPort by remember(settings.adbPort) { mutableStateOf(settings.adbPort.toString()) }
    var rndisHost by remember(settings.rndisHost) { mutableStateOf(settings.rndisHost) }
    var rndisPort by remember(settings.rndisPort) { mutableStateOf(settings.rndisPort.toString()) }
    var protocolStatus by remember { mutableStateOf("") }

    val importProtocolLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (raw != null) {
                val res = ProtocolLoader.parseAndValidate(raw)
                if (res.isSuccess) {
                    scope.launch { settingsStore.setCustomProtocolJson(raw) }
                    protocolStatus = "Imported custom protocol.json (${res.getOrThrow().profileName})"
                } else {
                    protocolStatus = "Invalid protocol.json: ${res.exceptionOrNull()?.message}"
                }
            }
        }
    }

    val exportProtocolLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            val serialized = ProtocolLoader.toJsonString(protocolSpec)
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(serialized.toByteArray(Charsets.UTF_8))
            }
            protocolStatus = "Exported active protocol.json"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings & Privacy", style = MaterialTheme.typography.headlineMediumEmphasized)

        // Appearance & Motion
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Material 3 Expressive Appearance", style = MaterialTheme.typography.titleMediumEmphasized)
                val themes = ThemeMode.entries
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    themes.forEachIndexed { idx, mode ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            themes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        FilledTonalToggleButton(
                            checked = settings.themeMode == mode,
                            onCheckedChange = { scope.launch { settingsStore.setThemeMode(mode) } },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(mode.name, maxLines = 1)
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Expressive Spring Physics", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.expressiveMotion,
                        onCheckedChange = { scope.launch { settingsStore.setExpressiveMotion(it) } },
                    )
                }
            }
        }

        // Transport Mode
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Dongle Transport", style = MaterialTheme.typography.titleMediumEmphasized)
                val transports = listOf("AOA", "ADB", "RNDIS", "MOCK")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    transports.forEachIndexed { idx, t ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            transports.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        FilledTonalToggleButton(
                            checked = settings.preferredTransport == t,
                            onCheckedChange = { scope.launch { settingsStore.setPreferredTransport(t) } },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(t, maxLines = 1)
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Mock LD36 Simulator (Runtime Testing)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.mockModeEnabled,
                        onCheckedChange = { scope.launch { settingsStore.setMockModeEnabled(it) } },
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = adbPort,
                        onValueChange = { adbPort = it },
                        label = { Text("ADB Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = rndisHost,
                        onValueChange = { rndisHost = it },
                        label = { Text("RNDIS IP") },
                        singleLine = true,
                        modifier = Modifier.weight(1.4f),
                    )
                    OutlinedTextField(
                        value = rndisPort,
                        onValueChange = { rndisPort = it },
                        label = { Text("RNDIS Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            settingsStore.setAdbPort(adbPort.toIntOrNull() ?: 55555)
                            settingsStore.setRndisEndpoint(rndisHost, rndisPort.toIntOrNull() ?: 55555)
                        }
                    },
                ) {
                    Text("Save Transport Endpoints")
                }
            }
        }

        // Network & Offline-Only Policy
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Network & OTA Endpoints", style = MaterialTheme.typography.titleMediumEmphasized)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Offline-Only Mode", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Blocks all external internet requests while permitting 127.0.0.1 & local RNDIS",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.offlineOnlyMode,
                        onCheckedChange = { scope.launch { settingsStore.setOfflineOnlyMode(it) } },
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Allow cleartext app2.mirror.sageres.com", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Opt-in only for legacy HTTP dongle URI",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.allowCleartextSageres,
                        onCheckedChange = { scope.launch { settingsStore.setAllowCleartextSageres(it) } },
                    )
                }

                OutlinedTextField(
                    value = catalogUrl,
                    onValueChange = { catalogUrl = it },
                    label = { Text("Catalog Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = ossUrl,
                    onValueChange = { ossUrl = it },
                    label = { Text("AliyunOSS Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            settingsStore.setCatalogBaseUrl(catalogUrl)
                            settingsStore.setOssBaseUrl(ossUrl)
                        }
                    },
                ) {
                    Text("Save Catalog URLs")
                }
            }
        }

        // Externalized protocol.json Override
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Externalized Protocol Schema (protocol.json)", style = MaterialTheme.typography.titleMediumEmphasized)
                Text(
                    text = "Active: ${protocolSpec.profileName}\nFraming: ${protocolSpec.framing.status} | Cipher: ${protocolSpec.cipher.algorithm} (${protocolSpec.cipher.status})",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { importProtocolLauncher.launch(arrayOf("application/json", "*/*")) }) {
                        Text("Import JSON")
                    }
                    OutlinedButton(onClick = { exportProtocolLauncher.launch("protocol.json") }) {
                        Text("Export JSON")
                    }
                    OutlinedButton(onClick = {
                        scope.launch { settingsStore.setCustomProtocolJson(null) }
                        protocolStatus = "Reset to bundled assets/protocol.json"
                    }) {
                        Text("Reset")
                    }
                }
                if (protocolStatus.isNotBlank()) {
                    Text(protocolStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        // Developer Mode Gate -> Sniffer & Local OTA Pusher
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Code, null)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("Developer Mode", style = MaterialTheme.typography.titleMediumEmphasized)
                            Text(
                                "Unlocks Sniffer, Prober, Dongle Shell & Local OTA Pusher",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Switch(
                        checked = settings.developerModeEnabled,
                        onCheckedChange = { scope.launch { settingsStore.setDeveloperModeEnabled(it) } },
                    )
                }

                if (settings.developerModeEnabled) {
                    Button(onClick = onOpenLocalOta, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.SystemUpdateAlt, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Open Local OTA Pusher & CH341A Tools (F5)")
                    }
                }
            }
        }

        // Background Kill Protection (OriginOS / MIUI / Android Doze)
        val pm = remember { context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager }
        var isUnrestricted by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName)) }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Background & Battery Protection", style = MaterialTheme.typography.titleMediumEmphasized)
                Text(
                    text = if (isUnrestricted) {
                        "Status: Unrestricted (ignoring system battery optimizations)"
                    } else {
                        "Status: Battery-restricted (OS may kill Mirror Mate in background)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isUnrestricted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            val reqIntent = android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                android.net.Uri.parse("package:${context.packageName}"),
                            )
                            val started = runCatching { context.startActivity(reqIntent) }.isSuccess
                            if (!started) {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                    )
                                }
                            }
                            isUnrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Allow Unrestricted")
                    }
                    OutlinedButton(
                        onClick = {
                            val details = android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:${context.packageName}"),
                            )
                            runCatching { context.startActivity(details) }
                            isUnrestricted = pm.isIgnoringBatteryOptimizations(context.packageName)
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("App Info / Autostart")
                    }
                }
            }
        }

        // Privacy Statement
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f))) {
            Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.PrivacyTip, null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = "Zero-Telemetry Clean-Room Build: No 360 Jiagu packer, no libumeng-spy.so, no libcrashsdk.so, no location or phone-state permissions, and no hidden WAN traffic.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}
