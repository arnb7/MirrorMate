package com.mirrorlink.clean.mirror

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalToggleButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mirrorlink.clean.transport.ConnectionState
import com.mirrorlink.clean.transport.SessionSnapshot
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MirrorScreen(
    sessionSnapshot: SessionSnapshot,
    config: MirrorConfig,
    telemetry: MirrorTelemetry,
    onConfigChange: (MirrorConfig) -> Unit,
    onStartProjection: (resultCode: Int, data: Intent) -> Unit,
    onStopMirror: () -> Unit,
    onForceKeyframe: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var presetMenuExpanded by remember { mutableStateOf(false) }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            onStartProjection(result.resultCode, result.data!!)
        }
    }

    fun createDefaultScreenCaptureIntent(): Intent {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
    }

    val audioPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        projectionLauncher.launch(createDefaultScreenCaptureIntent())
    }

    fun launchMirrorFlow() {
        if (config.audioRouteMode == AudioRouteMode.AOA_INTERNAL &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            projectionLauncher.launch(createDefaultScreenCaptureIntent())
        }
    }

    val isSessionReady = sessionSnapshot.state == ConnectionState.READY

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Hero SplitButton + Status Card
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = if (telemetry.isMirroring) "Mirror Stream Live" else "Display & Audio Bridge",
                        style = MaterialTheme.typography.headlineSmallEmphasized,
                    )
                    Text(
                        text = if (isSessionReady) {
                            "Target: ${sessionSnapshot.deviceInfo?.firmwareVersion ?: "AM8251"} via ${sessionSnapshot.transportKind?.label}"
                        } else {
                            "Dongle link state: ${sessionSnapshot.state.name}. Connect & sync LD36 or enable Mock LD36 in Settings."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Box {
                        SplitButtonLayout(
                            leadingButton = {
                                SplitButtonDefaults.LeadingButton(
                                    onClick = {
                                        if (telemetry.isMirroring) onStopMirror() else launchMirrorFlow()
                                    },
                                    enabled = telemetry.isMirroring || isSessionReady,
                                ) {
                                    Icon(
                                        imageVector = if (telemetry.isMirroring) Icons.Rounded.Stop else Icons.Rounded.Cast,
                                        contentDescription = null,
                                        modifier = Modifier.size(SplitButtonDefaults.LeadingIconSize),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (telemetry.isMirroring) "Stop Mirror" else "Start Mirror")
                                }
                            },
                            trailingButton = {
                                SplitButtonDefaults.TrailingButton(
                                    checked = presetMenuExpanded,
                                    onCheckedChange = { presetMenuExpanded = it },
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.KeyboardArrowDown,
                                        contentDescription = "Mirror presets",
                                        modifier = Modifier.size(SplitButtonDefaults.TrailingIconSize),
                                    )
                                }
                            },
                        )

                        DropdownMenu(
                            expanded = presetMenuExpanded,
                            onDismissRequest = { presetMenuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("720p30 Low-Latency (Hantro Tuned)") },
                                onClick = {
                                    presetMenuExpanded = false
                                    onConfigChange(
                                        config.copy(
                                            resolutionPreset = ResolutionPreset.P720,
                                            fps = 30,
                                            bitrateBps = 4_000_000,
                                            qualityMode = MirrorQualityMode.BALANCED,
                                        )
                                    )
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("1080p60 High Fidelity (8 Mbps)") },
                                onClick = {
                                    presetMenuExpanded = false
                                    onConfigChange(
                                        config.copy(
                                            resolutionPreset = ResolutionPreset.P1080,
                                            fps = 60,
                                            bitrateBps = 8_000_000,
                                            qualityMode = MirrorQualityMode.HIGH_FIDELITY,
                                        )
                                    )
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("480p24 Battery Saver (1.5 Mbps)") },
                                onClick = {
                                    presetMenuExpanded = false
                                    onConfigChange(
                                        config.copy(
                                            resolutionPreset = ResolutionPreset.P480,
                                            fps = 24,
                                            bitrateBps = 1_500_000,
                                            qualityMode = MirrorQualityMode.BATTERY,
                                        )
                                    )
                                },
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        AssistChip(
                            onClick = {},
                            leadingIcon = { Icon(Icons.Rounded.Audiotrack, null, Modifier.size(16.dp)) },
                            label = { Text(telemetry.audioStatus.label) },
                        )
                        if (telemetry.uacHardwareDetected) {
                            AssistChip(
                                onClick = {},
                                leadingIcon = { Icon(Icons.Rounded.Usb, null, Modifier.size(16.dp)) },
                                label = { Text("USB Audio Sink Ready") },
                            )
                        }
                    }
                }
            }

            // Live Telemetry + Sparkline
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Encoder & USB Pipeline Telemetry", style = MaterialTheme.typography.titleMediumEmphasized)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TelemetryStat("FPS", "${telemetry.measuredFps.roundToInt()}")
                        TelemetryStat("Bitrate", "${telemetry.measuredKbps} kbps")
                        TelemetryStat("USB Write", "${telemetry.writeLatencyMs} ms")
                        TelemetryStat("Drops / IDR", "${telemetry.droppedFrames} / ${telemetry.idrCount}")
                    }
                    WriteLatencySparkline(
                        samples = telemetry.latencySparklineMs,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                    )
                    Text(
                        text = "${telemetry.lastCodecNote} • Adaptive backoffs: ${telemetry.adaptiveBackoffCount}",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Resolution & Quality Connected ButtonGroups
            ControlSectionCard(title = "Video & Display Controls") {
                Text("Resolution", style = MaterialTheme.typography.labelMedium)
                val resPresets = ResolutionPreset.entries
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    resPresets.forEachIndexed { idx, preset ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            resPresets.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        FilledTonalToggleButton(
                            checked = config.resolutionPreset == preset,
                            onCheckedChange = { onConfigChange(config.copy(resolutionPreset = preset)) },
                            shapes = shapes,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(preset.label, maxLines = 1)
                        }
                    }
                }

                Text("Monitor Aspect Ratio", style = MaterialTheme.typography.labelMedium)
                val aspects = MonitorAspect.entries
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    aspects.forEachIndexed { idx, aspect ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            aspects.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        OutlinedToggleButton(
                            checked = config.monitorAspect == aspect,
                            onCheckedChange = { onConfigChange(config.copy(monitorAspect = aspect)) },
                            shapes = shapes,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(aspect.label, maxLines = 1)
                        }
                    }
                }

                Text("Aspect Scaling (Any Phone -> Any Monitor)", style = MaterialTheme.typography.labelMedium)
                val scaleModes = AspectScaleMode.entries
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    scaleModes.forEachIndexed { idx, sm ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            scaleModes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        FilledTonalToggleButton(
                            checked = config.aspectScaleMode == sm,
                            onCheckedChange = {
                                onConfigChange(
                                    config.copy(
                                        aspectScaleMode = sm,
                                        fullScreenMode = sm != AspectScaleMode.FIT,
                                    )
                                )
                            },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(sm.label, maxLines = 1)
                        }
                    }
                }

                Text("Frame Rate", style = MaterialTheme.typography.labelMedium)
                val fpsChoices = listOf(15, 24, 30, 60)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    fpsChoices.forEachIndexed { idx, fpsVal ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            fpsChoices.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        OutlinedToggleButton(
                            checked = config.fps == fpsVal,
                            onCheckedChange = { onConfigChange(config.copy(fps = fpsVal)) },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("${fpsVal} fps", maxLines = 1)
                        }
                    }
                }

                Text(
                    "Bitrate: ${String.format("%.1f", config.bitrateBps / 1_000_000f)} Mbps (CBR)",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(
                    value = config.bitrateBps / 1_000_000f,
                    onValueChange = { mbps ->
                        onConfigChange(config.copy(bitrateBps = (mbps * 1_000_000f).roundToInt()))
                    },
                    valueRange = 0.5f..12.0f,
                )

                Text("Quality Mode", style = MaterialTheme.typography.labelMedium)
                val modes = MirrorQualityMode.entries
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    modes.forEachIndexed { idx, mode ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            modes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        FilledTonalToggleButton(
                            checked = config.qualityMode == mode,
                            onCheckedChange = {
                                val next = when (mode) {
                                    MirrorQualityMode.BATTERY -> config.copy(
                                        qualityMode = mode,
                                        bitrateBps = 2_000_000,
                                        fps = 24,
                                        h264Profile = H264ProfileOption.BASELINE,
                                    )
                                    MirrorQualityMode.BALANCED -> config.copy(
                                        qualityMode = mode,
                                        bitrateBps = 4_000_000,
                                        fps = 30,
                                        h264Profile = H264ProfileOption.BASELINE,
                                    )
                                    MirrorQualityMode.HIGH_FIDELITY -> config.copy(
                                        qualityMode = mode,
                                        bitrateBps = 8_000_000,
                                        fps = 60,
                                        h264Profile = H264ProfileOption.MAIN,
                                    )
                                }
                                onConfigChange(next)
                            },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(mode.label, maxLines = 1)
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FilledTonalToggleButton(
                        checked = config.forceLandscape,
                        onCheckedChange = { onConfigChange(config.copy(forceLandscape = it)) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.ScreenRotation, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Force Landscape")
                    }
                    FilledTonalToggleButton(
                        checked = config.fullScreenMode,
                        onCheckedChange = { enabled ->
                            onConfigChange(
                                config.copy(
                                    fullScreenMode = enabled,
                                    aspectScaleMode = if (enabled) AspectScaleMode.FILL else AspectScaleMode.FIT,
                                )
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Fullscreen, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Full-Screen")
                    }
                }

                FilledTonalToggleButton(
                    checked = config.caffeineKeepAwake || telemetry.caffeineActive,
                    onCheckedChange = { onConfigChange(config.copy(caffeineKeepAwake = it)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.LightMode, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (config.caffeineKeepAwake || telemetry.caffeineActive)
                            "Caffeine: Screen Stay-Awake ON"
                        else
                            "Caffeine: Keep Screen Awake"
                    )
                }

                Text("Rotation Override", style = MaterialTheme.typography.labelMedium)
                val rotations = listOf(0, 90, 180, 270)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    rotations.forEachIndexed { idx, deg ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            rotations.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        OutlinedToggleButton(
                            checked = config.rotationDegrees == deg,
                            onCheckedChange = { onConfigChange(config.copy(rotationDegrees = deg)) },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("${deg}°")
                        }
                    }
                }
            }

            // Dual Audio Controls
            ControlSectionCard(title = "Audio Pipeline (AOA Capture & UAC Bypass)") {
                val audioModes = AudioRouteMode.entries
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    audioModes.forEachIndexed { idx, mode ->
                        val shapes = when (idx) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            audioModes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        FilledTonalToggleButton(
                            checked = config.audioRouteMode == mode,
                            onCheckedChange = { onConfigChange(config.copy(audioRouteMode = mode)) },
                            shapes = shapes,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(mode.label, maxLines = 1)
                        }
                    }
                }

                Text(
                    "A/V Lip-Sync Offset: ${config.avOffsetMs} ms",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(
                    value = config.avOffsetMs.toFloat(),
                    onValueChange = { onConfigChange(config.copy(avOffsetMs = it.roundToInt())) },
                    valueRange = -200f..200f,
                )
            }

            Spacer(Modifier.height(76.dp))
        }

        // Compact floating control pill overlay while mirroring
        AnimatedVisibility(
            visible = telemetry.isMirroring,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 16.dp),
        ) {
            androidx.compose.material3.Surface(
                shape = androidx.compose.foundation.shape.CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                shadowElevation = 6.dp,
                tonalElevation = 4.dp,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .height(52.dp)
                        .padding(start = 16.dp, end = 6.dp),
                ) {
                    Text(
                        text = "${telemetry.measuredFps.roundToInt()}fps • ${telemetry.measuredKbps}kbps",
                        style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                    )
                    IconButton(onClick = onForceKeyframe) {
                        Icon(Icons.Rounded.Key, contentDescription = "Force IDR Keyframe")
                    }
                    FilledIconButton(
                        onClick = onStopMirror,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "Stop Mirror")
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMediumEmphasized)
            content()
        }
    }
}

@Composable
private fun TelemetryStat(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

@Composable
private fun WriteLatencySparkline(samples: List<Long>, modifier: Modifier = Modifier) {
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier = modifier) {
        drawLine(
            color = gridColor,
            start = Offset(0f, size.height - 2f),
            end = Offset(size.width, size.height - 2f),
            strokeWidth = 2f,
        )
        if (samples.size < 2) return@Canvas
        val maxVal = (samples.maxOrNull() ?: 10L).coerceAtLeast(10L).toFloat()
        val stepX = size.width / (samples.size - 1).coerceAtLeast(1)
        val path = Path()
        samples.forEachIndexed { idx, v ->
            val x = idx * stepX
            val y = size.height - ((v / maxVal) * (size.height - 8f)) - 4f
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = lineColor, style = Stroke(width = 4f, cap = StrokeCap.Round))
    }
}
