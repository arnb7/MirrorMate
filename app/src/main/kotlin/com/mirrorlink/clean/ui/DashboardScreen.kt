package com.mirrorlink.clean.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.data.db.DeviceHistoryEntity
import com.mirrorlink.clean.transport.ConnectionState
import com.mirrorlink.clean.transport.SessionSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DashboardScreen(
    snapshot: SessionSnapshot,
    settings: AppSettings,
    deviceHistory: List<DeviceHistoryEntity>,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onQueryDevInfoClick: () -> Unit,
    onNavigateMirror: () -> Unit,
    onExportCaptureClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var refreshing by remember { mutableStateOf(false) }
    var fabExpanded by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text("Mirror Mate", style = MaterialTheme.typography.headlineMediumEmphasized) },
                subtitle = {
                    Text(
                        text = "AM8251 / LD36 • ${snapshot.transportKind?.label ?: settings.preferredTransport}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                actions = {
                    IconButton(onClick = onConnectClick) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Scan & Connect")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            FloatingActionButtonMenu(
                expanded = fabExpanded,
                button = {
                    ToggleFloatingActionButton(
                        checked = fabExpanded,
                        onCheckedChange = { fabExpanded = it },
                    ) {
                        val icon by remember {
                            derivedStateOf {
                                if (checkedProgress > 0.5f) Icons.Rounded.Close else Icons.Rounded.Add
                            }
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = "Quick Actions",
                            modifier = Modifier.animateIcon({ checkedProgress }),
                        )
                    }
                },
            ) {
                FloatingActionButtonMenuItem(
                    onClick = {
                        fabExpanded = false
                        onConnectClick()
                    },
                    icon = { Icon(Icons.Rounded.Usb, null) },
                    text = { Text("Connect (${settings.preferredTransport})") },
                )
                FloatingActionButtonMenuItem(
                    onClick = {
                        fabExpanded = false
                        onNavigateMirror()
                    },
                    icon = { Icon(Icons.Rounded.Cast, null) },
                    text = { Text("Open Mirror") },
                )
                if (settings.developerModeEnabled) {
                    FloatingActionButtonMenuItem(
                        onClick = {
                            fabExpanded = false
                            onExportCaptureClick()
                        },
                        icon = { Icon(Icons.Rounded.Download, null) },
                        text = { Text("Export Sniffer") },
                    )
                }
            }
        },
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                onConnectClick()
                refreshing = false
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item {
                    MorphingConnectionHeroCard(
                        snapshot = snapshot,
                        preferredTransport = settings.preferredTransport,
                        onConnectClick = onConnectClick,
                        onDisconnectClick = onDisconnectClick,
                        onQueryDevInfoClick = onQueryDevInfoClick,
                    )
                }

                // Pipeline states row
                item {
                    StatePipelineStrip(current = snapshot.state)
                }

                // 1.00s Keepalive Watchdog & Power Brownout Card
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (snapshot.keepalive.brownoutWarning) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (snapshot.keepalive.brownoutWarning) {
                                    Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.error)
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(
                                    text = "1.00s Keepalive Watchdog (00 00 00 00)",
                                    style = MaterialTheme.typography.titleSmallEmphasized,
                                )
                            }
                            Text(
                                text = "Pings: ${snapshot.keepalive.pingCount} | Last interval: ${snapshot.keepalive.lastIntervalMs} ms | Jitter: ${snapshot.keepalive.jitterMs} ms | Sync suppressed: ${snapshot.keepalive.suppressedAfterSync}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                            if (snapshot.keepalive.brownoutWarning) {
                                Text(
                                    text = "USB power brownout or ping timeout warning: verify 5V supply on LD36 USB-A pigtail.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                item {
                    Text(
                        "Known Dongle History (Room)",
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                }
                if (deviceHistory.isEmpty()) {
                    item {
                        Text(
                            "No fingerprinted LD36 hardware seen yet. Connect via USB AOA or enable Mock LD36 in Settings.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    items(deviceHistory, key = { it.deviceId }) { dev ->
                        val dateStr = remember(dev.lastSeenEpochMs) {
                            SimpleDateFormat("MMM dd HH:mm:ss", Locale.US).format(Date(dev.lastSeenEpochMs))
                        }
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(
                                    text = "${dev.appModel} (${dev.deviceId})",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Text(
                                    text = "vid_ver=${dev.vidVer} pid_ver=${dev.pidVer} fw=${dev.firmwareVersion} • ${dev.transportKind} • $dateStr",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(84.dp)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MorphingConnectionHeroCard(
    snapshot: SessionSnapshot,
    preferredTransport: String,
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onQueryDevInfoClick: () -> Unit,
) {
    val badgeShape = when (snapshot.state) {
        ConnectionState.WAIT_ATTACH, ConnectionState.PERMISSION_PENDING -> MaterialShapes.Pill.toShape()
        ConnectionState.OPEN, ConnectionState.PING_DETECTED, ConnectionState.SYNCING -> MaterialShapes.Cookie4Sided.toShape()
        ConnectionState.READY -> MaterialShapes.Clover4Leaf.toShape()
        ConnectionState.ERROR -> MaterialShapes.SoftBurst.toShape()
    }
    val badgeColor by animateColorAsState(
        targetValue = when (snapshot.state) {
            ConnectionState.READY -> MaterialTheme.colorScheme.primaryContainer
            ConnectionState.ERROR -> MaterialTheme.colorScheme.errorContainer
            ConnectionState.SYNCING, ConnectionState.PING_DETECTED -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.secondaryContainer
        },
        label = "badgeColor",
    )

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(64.dp)
                        .clip(badgeShape)
                        .background(badgeColor),
                ) {
                    when (snapshot.state) {
                        ConnectionState.SYNCING, ConnectionState.PING_DETECTED ->
                            ContainedLoadingIndicator(modifier = Modifier.size(44.dp))
                        ConnectionState.PERMISSION_PENDING ->
                            LoadingIndicator(modifier = Modifier.size(38.dp))
                        else ->
                            Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(30.dp))
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when (snapshot.state) {
                            ConnectionState.READY -> "LD36 Ready"
                            ConnectionState.SYNCING -> "Syncing Session..."
                            ConnectionState.PING_DETECTED -> "00 00 00 00 Ping Detected"
                            ConnectionState.OPEN -> "Link Open"
                            ConnectionState.PERMISSION_PENDING -> "Awaiting USB Permission"
                            ConnectionState.WAIT_ATTACH -> "Waiting for LD36"
                            ConnectionState.ERROR -> "Link Error"
                        },
                        style = MaterialTheme.typography.headlineSmallEmphasized,
                    )
                    Text(
                        text = snapshot.deviceInfo?.let {
                            "AM8251 • vid=${it.vidVer} pid=${it.pidVer} • fw=${it.firmwareVersion}\nid=${it.deviceId} • vendor=${it.otaVendor}"
                        } ?: "Transport: ${snapshot.transportKind?.label ?: preferredTransport}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (snapshot.lastError != null) {
                Text(
                    text = snapshot.lastError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (snapshot.devInfoStatusNote != null) {
                Text(
                    text = snapshot.devInfoStatusNote!!,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (snapshot.state == ConnectionState.WAIT_ATTACH || snapshot.state == ConnectionState.ERROR) {
                    OutlinedButton(onClick = onConnectClick) {
                        Icon(Icons.Rounded.Usb, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Attach ($preferredTransport)")
                    }
                } else {
                    OutlinedButton(onClick = onDisconnectClick) {
                        Icon(Icons.Rounded.LinkOff, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Detach")
                    }
                    OutlinedButton(
                        onClick = onQueryDevInfoClick,
                        enabled = snapshot.state == ConnectionState.READY,
                    ) {
                        Text("Query DevInfo")
                    }
                }
            }
        }
    }
}

@Composable
private fun StatePipelineStrip(current: ConnectionState) {
    val stages = listOf(
        ConnectionState.WAIT_ATTACH to "WAIT",
        ConnectionState.PERMISSION_PENDING to "PERM",
        ConnectionState.OPEN to "OPEN",
        ConnectionState.PING_DETECTED to "PING",
        ConnectionState.SYNCING to "SYNC",
        ConnectionState.READY to "READY",
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
    ) {
        stages.forEach { (state, label) ->
            val active = current == state
            AssistChip(
                onClick = {},
                label = {
                    Text(
                        text = if (active) "● $label" else label,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
        }
    }
}
