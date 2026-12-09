package com.mirrorlink.clean.ota

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.data.db.FirmwareRollbackEntity
import com.mirrorlink.clean.protocol.DeviceInfo

data class FirmwareCatalogUiState(
    val loading: Boolean = false,
    val error: String? = null,
    val devices: List<CatalogDeviceEntry> = emptyList(),
    val history: List<CatalogHistoryEntry> = emptyList(),
    val activeDownloadProgress: Float? = null,
    val activeDownloadLabel: String = "",
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FirmwareScreen(
    uiState: FirmwareCatalogUiState,
    liveDeviceInfo: DeviceInfo?,
    rollbackStore: List<FirmwareRollbackEntity>,
    settings: AppSettings,
    onRefreshCatalog: () -> Unit,
    onDownloadEntry: (CatalogDeviceEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showAll by remember { mutableStateOf(false) }
    var manualVid by remember { mutableStateOf("") }
    var manualPid by remember { mutableStateOf("") }

    val matched = remember(uiState.devices, uiState.history, liveDeviceInfo, showAll, manualVid, manualPid) {
        CatalogParser.matchCatalog(
            devices = uiState.devices,
            history = uiState.history,
            targetVidRaw = manualVid.ifBlank { null },
            targetPidRaw = manualPid.ifBlank { null },
            liveDeviceInfo = liveDeviceInfo,
            showAll = showAll || liveDeviceInfo == null,
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Spacer(Modifier.height(8.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("OTA Firmware Catalog", style = MaterialTheme.typography.headlineSmallEmphasized)
                            Text(
                                text = if (settings.offlineOnlyMode) {
                                    "Offline-Only Mode active — external catalog fetch blocked"
                                } else {
                                    "${settings.catalogBaseUrl} → ${settings.ossBaseUrl}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(onClick = onRefreshCatalog, enabled = !uiState.loading) {
                            Icon(Icons.Rounded.Refresh, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Fetch")
                        }
                    }

                    if (uiState.loading) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            LoadingIndicator(modifier = Modifier.size(32.dp))
                            Text("Fetching dev-update.json & dev-history.json...", style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    if (uiState.activeDownloadProgress != null) {
                        Text(uiState.activeDownloadLabel, style = MaterialTheme.typography.labelMedium)
                        LinearWavyProgressIndicator(
                            progress = { uiState.activeDownloadProgress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (uiState.error != null) {
                        Text(
                            text = uiState.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(
                            selected = showAll,
                            onClick = { showAll = !showAll },
                            leadingIcon = if (showAll) {
                                { Icon(Icons.Rounded.Warning, null, Modifier.size(16.dp)) }
                            } else null,
                            label = { Text("Show All / Manual VID:PID") },
                        )
                    }

                    if (showAll) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = manualVid,
                                onValueChange = { manualVid = it },
                                label = { Text("VID (dec or 0x)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = manualPid,
                                onValueChange = { manualPid = it },
                                label = { Text("PID (dec or 0x)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        if (matched.isNotEmpty()) {
            item {
                Text(
                    "Catalog Entries (${matched.size})",
                    style = MaterialTheme.typography.titleMediumEmphasized,
                )
            }
            items(matched, key = { "${it.entry.vid}:${it.entry.pid}:${it.entry.name}" }) { item ->
                val e = item.entry
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (item.isExactMatch) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                    ),
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "${e.name}  (${e.normalizedVidPid()} / ${e.hexVidPid()})",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (item.isExactMatch) {
                                AssistChip(onClick = {}, label = { Text("Hardware Match") })
                            }
                        }
                        Text(
                            text = item.versionDeltaLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (e.updateInfo.isNotBlank()) {
                            Text(
                                text = e.updateInfo.trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (e.imageFileMd5.isNotBlank()) {
                            Text(
                                text = "MD5: ${e.imageFileMd5}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            )
                        }
                        if (item.history.isNotEmpty()) {
                            Text(
                                text = "History timeline: " + item.history.joinToString(" → ") { it.version },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        if (e.imageUrl.isNotBlank()) {
                            OutlinedButton(onClick = { onDownloadEntry(e) }) {
                                Icon(Icons.Rounded.CloudDownload, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download Verified Firmware")
                            }
                        }
                    }
                }
            }
        }

        item {
            Text(
                "Local Firmware & Rollback Store (Room)",
                style = MaterialTheme.typography.titleMediumEmphasized,
            )
        }
        if (rollbackStore.isEmpty()) {
            item {
                Text(
                    "No downloaded or quarantined images yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(rollbackStore, key = { it.keyId }) { rb ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (rb.status == "QUARANTINED") {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                    ),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    ) {
                        Icon(
                            imageVector = if (rb.status == "QUARANTINED") Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = if (rb.status == "QUARANTINED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${rb.modelName} v${rb.version} [${rb.status}]", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "File: ${rb.fileName}\nMD5: ${rb.actualMd5}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}
