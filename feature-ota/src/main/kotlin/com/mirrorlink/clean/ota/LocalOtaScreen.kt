package com.mirrorlink.clean.ota

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mirrorlink.clean.data.AppSettings
import com.mirrorlink.clean.data.db.FirmwareRollbackEntity
import com.mirrorlink.clean.data.db.OtaAuditEntity
import com.mirrorlink.clean.protocol.DeviceInfo
import com.mirrorlink.clean.protocol.OtaInfoDecoder
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LocalOtaScreen(
    settings: AppSettings,
    liveDevice: DeviceInfo?,
    rollbackStore: List<FirmwareRollbackEntity>,
    auditLog: List<OtaAuditEntity>,
    pushState: OtaPushState,
    onAcceptBrickWarning: () -> Unit,
    onArmAndServe: (F5GateEvaluation, InspectedFirmwareImage, ByteArray, DeviceInfo, Boolean) -> Unit,
    onAbort: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    DisposableEffect(pushState.isServing) {
        view.keepScreenOn = pushState.isServing
        onDispose { view.keepScreenOn = false }
    }

    var otaTokenInput by remember {
        mutableStateOf(
            "VqMCY5TVNuw7erXriz2hR4pEKh8Pp3ukZFs+pnSSlbgFxfDzIq+hNG9IlgKtt2V4aXqiBP9j6wJ548dZ5OiscwrbKG0RjSqAAI\\/1hGObnneB\\/\\/SYEEnWg2KJ3ZlvmFk+"
        )
    }
    var inspectedImage by remember { mutableStateOf<InspectedFirmwareImage?>(null) }
    var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var overrideWrongTarget by remember { mutableStateOf(false) }
    var holdExternalSpiAck by remember { mutableStateOf(false) }
    var typedConfirm by remember { mutableStateOf("") }
    var brickCheckbox by remember { mutableStateOf(false) }
    var dryRun by remember { mutableStateOf(true) }
    var showCh341aGuide by remember { mutableStateOf(false) }

    val (batteryPct, isCharging) = remember(pushState.isServing) {
        LocalOtaPusher.readBatterySnapshot(context)
    }

    val verifiedBackup = remember(rollbackStore, liveDevice) {
        liveDevice?.let { dev ->
            rollbackStore.firstOrNull {
                it.vidVer == dev.vidVer && it.pidVer == dev.pidVer &&
                    (it.status == "DOWNLOADED" || it.status == "INSTALLED")
            }
        }
    }

    val isQuarantined = remember(inspectedImage, rollbackStore) {
        val md5 = inspectedImage?.md5Hex ?: return@remember false
        rollbackStore.any { it.status == "QUARANTINED" && it.actualMd5.equals(md5, ignoreCase = true) }
    }

    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes != null) {
                imageBytes = bytes
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: "local_firmware.bin"
                inspectedImage = ActionsImageParser.inspectBytes(name, bytes)
            }
        }
    }

    val gateEval = LocalOtaPusher.evaluateGates(
        F5GateInputs(
            developerModeEnabled = settings.developerModeEnabled,
            brickWarningAccepted = settings.brickWarningAccepted,
            inspectedImage = inspectedImage,
            liveDevice = liveDevice,
            overrideWrongTarget = overrideWrongTarget,
            verifiedBackupInRoom = verifiedBackup,
            holdExternalSpiBackupAck = holdExternalSpiAck,
            typedFlashConfirm = typedConfirm,
            brickRiskCheckboxAccepted = brickCheckbox,
            batteryLevelPct = batteryPct,
            isCharging = isCharging,
            isQuarantinedImage = isQuarantined,
        )
    )

    // One-time non-dismissible brick warning dialog per install
    if (!settings.brickWarningAccepted) {
        AlertDialog(
            onDismissRequest = {},
            icon = { Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("SPI Flash Brick Warning") },
            text = {
                Text(
                    "Local OTA pushing triggers am7x_ota_upgrade.ko on the AM8251 SoC. " +
                        "Flashing a corrupted or mismatched image can soft-brick SPI NOR flash, requiring physical disassembly and a CH341A SOIC-8 programmer.",
                )
            },
            confirmButton = {
                Button(onClick = onAcceptBrickWarning) {
                    Text("I Understand — Enable F5 Gates")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showCh341aGuide = true }) {
                    Text("Read CH341A Recovery")
                }
            },
        )
    }

    if (showCh341aGuide) {
        Ch341aGuideDialog(onDismiss = { showCh341aGuide = false })
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // otaInfo Base64 / ASN.1 Inspector
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("etc/ota.bin (otaInfo) & /tmp/ota_config.json Inspector", style = MaterialTheme.typography.titleMediumEmphasized)
                OutlinedTextField(
                    value = otaTokenInput,
                    onValueChange = { otaTokenInput = it },
                    label = { Text("Base64 otaInfo token") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                val otaInspect = remember(otaTokenInput) { OtaInfoDecoder.inspect(otaTokenInput) }
                Text(
                    text = "Length: ${otaInspect.decodedLength}B | ASN.1=${otaInspect.isValidAsn1}\n${otaInspect.note}\nHex: ${otaInspect.rawHex.take(120)}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
                OutlinedButton(onClick = { showCh341aGuide = true }) {
                    Icon(Icons.Rounded.Security, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Offline CH341A SPI Recovery Guide")
                }
            }
        }

        // Image Pre-Flight Picker & ActionsFirmware Parser
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Local Firmware Image (SAF)", style = MaterialTheme.typography.titleMediumEmphasized)
                    Button(onClick = { safPicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Rounded.FolderOpen, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pick Image")
                    }
                }
                val img = inspectedImage
                if (img != null) {
                    Text(
                        text = buildString {
                            appendLine("File: ${img.fileName} (${img.totalBytes} B)")
                            appendLine("ActionsFirmware=${img.isActionsFirmware} (${img.updateVersion}) | CHECKSUM=${img.hasChecksumHeader}")
                            appendLine("MD5:    ${img.md5Hex}")
                            appendLine("SHA256: ${img.sha256Hex}")
                            if (img.partitions.isNotEmpty()) {
                                append("Partitions: ${img.partitions.joinToString { "${it.name}@0x${it.offset.toString(16)}" }}")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }

        // 6 Hard Gates Checklist
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("6-Gate Pre-Flight Safety Lock", style = MaterialTheme.typography.titleMediumEmphasized)

                GateRow("Gate 1: Developer Mode + Brick Warning", gateEval.gate1DevAndWarning)
                GateRow("Gate 2: ActionsFirmware + CHECKSUM (${gateEval.gate2Verdict.name})", gateEval.gate2Passed)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = overrideWrongTarget, onCheckedChange = { overrideWrongTarget = it })
                    Spacer(Modifier.width(8.dp))
                    Text("Override target mismatch", style = MaterialTheme.typography.bodySmall)
                }

                GateRow(
                    "Gate 3: Stock Backup (${verifiedBackup?.fileName ?: "None in Room"})",
                    gateEval.gate3BackupReady,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = holdExternalSpiAck, onCheckedChange = { holdExternalSpiAck = it })
                    Text("I hold an external SPI/stock backup", style = MaterialTheme.typography.bodySmall)
                }

                GateRow("Gate 4: Type 'FLASH ${liveDevice?.deviceId ?: "UNKNOWN"}'", gateEval.gate4TypedConfirmReady)
                OutlinedTextField(
                    value = typedConfirm,
                    onValueChange = { typedConfirm = it },
                    label = { Text("FLASH <deviceid>") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = brickCheckbox, onCheckedChange = { brickCheckbox = it })
                    Text(
                        "I understand this can soft-brick SPI flash and require CH341A recovery.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                GateRow("Gate 6: Battery ($batteryPct%${if (isCharging) ", Charging" else ""})", gateEval.gate6BatteryReady)

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = dryRun, onCheckedChange = { dryRun = it })
                    Spacer(Modifier.width(8.dp))
                    Text("Dry-Run Mode (log chunk requests without writing)", style = MaterialTheme.typography.bodyMedium)
                }

                // 2-second Press-and-Hold Arm & Serve Button
                var holding by remember { mutableStateOf(false) }
                var holdProgress by remember { mutableFloatStateOf(0f) }

                LaunchedEffect(holding, gateEval.allPassed) {
                    if (holding && gateEval.allPassed) {
                        val steps = 40
                        repeat(steps) {
                            delay(50L)
                            holdProgress = (it + 1) / steps.toFloat()
                        }
                        val img = inspectedImage
                        val bytes = imageBytes
                        val dev = liveDevice
                        if (img != null && bytes != null && dev != null) {
                            onArmAndServe(gateEval, img, bytes, dev, dryRun)
                        }
                        holding = false
                        holdProgress = 0f
                    } else {
                        holdProgress = 0f
                    }
                }

                if (pushState.isServing) {
                    val frac = if (pushState.totalBytes > 0) {
                        (pushState.bytesServed.toFloat() / pushState.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    LinearWavyProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                    Text(pushState.lastEventNote, style = MaterialTheme.typography.bodySmall)
                    Button(
                        onClick = onAbort,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Stop, null)
                        Spacer(Modifier.width(8.dp))
                        Text("ABORT LOCAL OTA")
                    }
                } else {
                    Surface(
                        color = if (gateEval.allPassed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .pointerInput(gateEval.allPassed, inspectedImage, liveDevice) {
                                detectTapGestures(
                                    onPress = {
                                        if (gateEval.allPassed) {
                                            holding = true
                                            tryAwaitRelease()
                                            holding = false
                                        }
                                    }
                                )
                            },
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            Text(
                                text = if (holding) {
                                    "Holding (${(holdProgress * 100).toInt()}%)..."
                                } else if (gateEval.allPassed) {
                                    "Press & Hold 2s: Arm & Serve Local OTA"
                                } else {
                                    "Locked (${gateEval.blockingReasons.size} gate(s) remaining)"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = if (gateEval.allPassed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (pushState.haltedError != null) {
                    Text(
                        text = pushState.haltedError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // Persistent OTA Audit Log
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("OTA Audit Log (Room)", style = MaterialTheme.typography.titleMediumEmphasized)
                if (auditLog.isEmpty()) {
                    Text("No OTA events logged.", style = MaterialTheme.typography.bodySmall)
                } else {
                    auditLog.take(15).forEach { ev ->
                        Text(
                            text = "[${ev.eventType}${if (ev.dryRun) "/DRY" else ""}] ${ev.imageName}: ${ev.detail}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GateRow(label: String, passed: Boolean) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Text(
            text = if (passed) "PASS" else "BLOCK",
            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
            color = if (passed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun Ch341aGuideDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("CH341A SPI Flash Recovery Guide") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    """
1. Power OFF LD36 completely (unplug HDMI & USB).
2. Open shell with plastic spudger; locate 8-pin SOIC SPI NOR flash (e.g. 25Q32 / 25Q64).
3. Verify CH341A VCC & IO pins read 3.3V (NOT 5V) with multimeter before clipping!
4. SOIC-8 Pinout:
   Pin 1 (/CS)  | Pin 8 (VCC 3.3V)
   Pin 2 (DO)   | Pin 7 (/HOLD)
   Pin 3 (/WP)  | Pin 6 (CLK)
   Pin 4 (GND)  | Pin 5 (DI)
5. Dump twice & verify identical SHA-256:
   sudo flashrom -p ch341a_spi -r stock1.bin
   sudo flashrom -p ch341a_spi -r stock2.bin
   sha256sum stock1.bin stock2.bin
6. Restore bricked flash:
   sudo flashrom -p ch341a_spi -w stock1.bin
                    """.trimIndent(),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Close") }
        },
    )
}
