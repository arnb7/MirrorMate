package com.mirrorlink.clean.ota

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.mirrorlink.clean.data.MirrorRepositories
import com.mirrorlink.clean.data.db.FirmwareRollbackEntity
import com.mirrorlink.clean.protocol.DeviceInfo
import com.mirrorlink.clean.protocol.ProtocolLoader
import com.mirrorlink.clean.transport.DongleSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.atomic.AtomicBoolean

enum class TargetMatchVerdict {
    PASS,
    WARN,
    BLOCK,
}

data class F5GateInputs(
    val developerModeEnabled: Boolean = false,
    val brickWarningAccepted: Boolean = false,
    val inspectedImage: InspectedFirmwareImage? = null,
    val liveDevice: DeviceInfo? = null,
    val overrideWrongTarget: Boolean = false,
    val verifiedBackupInRoom: FirmwareRollbackEntity? = null,
    val holdExternalSpiBackupAck: Boolean = false,
    val typedFlashConfirm: String = "",
    val brickRiskCheckboxAccepted: Boolean = false,
    val batteryLevelPct: Int = 100,
    val isCharging: Boolean = false,
    val isQuarantinedImage: Boolean = false,
)

data class F5GateEvaluation(
    val gate1DevAndWarning: Boolean,
    val gate2Verdict: TargetMatchVerdict,
    val gate2Passed: Boolean,
    val gate3BackupReady: Boolean,
    val gate4TypedConfirmReady: Boolean,
    val gate5CheckboxReady: Boolean,
    val gate6BatteryReady: Boolean,
    val allPassed: Boolean,
    val blockingReasons: List<String>,
)

data class OtaPushState(
    val isArmed: Boolean = false,
    val isServing: Boolean = false,
    val dryRun: Boolean = true,
    val bytesServed: Long = 0L,
    val totalBytes: Long = 0L,
    val lastEventNote: String = "Idle",
    val haltedError: String? = null,
)

class LocalOtaPusher(
    private val context: Context,
    private val session: DongleSession,
    private val repositories: MirrorRepositories,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val armedFlag = AtomicBoolean(false)
    private var serveJob: Job? = null
    private var timeoutJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow(OtaPushState())
    val state: StateFlow<OtaPushState> = _state.asStateFlow()

    fun isArmed(): Boolean = armedFlag.get()

    fun armAndServe(
        gateEval: F5GateEvaluation,
        image: InspectedFirmwareImage,
        imageBytes: ByteArray,
        liveDevice: DeviceInfo,
        dryRun: Boolean,
    ) {
        if (!gateEval.allPassed) {
            _state.update { it.copy(haltedError = "Refused: gates not satisfied (${gateEval.blockingReasons.joinToString()})") }
            return
        }
        abort()

        armedFlag.set(true)
        acquireWakeLock()
        _state.value = OtaPushState(
            isArmed = true,
            isServing = true,
            dryRun = dryRun,
            bytesServed = 0L,
            totalBytes = imageBytes.size.toLong(),
            lastEventNote = if (dryRun) "Dry-Run armed: waiting for dongle request-ota..." else "Armed: waiting for dongle request-ota...",
            haltedError = null,
        )

        scope.launch {
            repositories.logOtaEvent(
                deviceId = liveDevice.deviceId,
                imageName = image.fileName,
                imageMd5 = image.md5Hex,
                dryRun = dryRun,
                eventType = "ARMED",
                detail = "totalBytes=${imageBytes.size} sha256=${image.sha256Hex}",
            )
        }

        // Send initial request-ota notice so dongle enters OTA pull flow (or dry-run waits safely)
        if (!dryRun) {
            val initPayload =
                """{"firm_ver":"${image.detectedFirmVer ?: "custom"}","size":${imageBytes.size},"md5":"${image.md5Hex}"}"""
                    .toByteArray(Charsets.UTF_8)
            val pkt = session.getMessageFactory().buildOtaPacket("requestOta", initPayload)
            session.sendControlPacket(
                pkt,
                session.getProtocolSpec().ota.otaOpcode,
                session.getProtocolSpec().ota.otaSubtypes["requestOta"] ?: 1,
                "OTA request-ota (${imageBytes.size}B)",
            )
        }

        var lastActivityMs = System.currentTimeMillis()
        timeoutJob = scope.launch {
            while (isActive && _state.value.isServing) {
                delay(1000L)
                if (System.currentTimeMillis() - lastActivityMs > CHUNK_TIMEOUT_MS) {
                    haltWithError(
                        liveDevice.deviceId,
                        image,
                        dryRun,
                        "Chunk timeout (> ${CHUNK_TIMEOUT_MS / 1000}s) — HALTED (no blind retry)",
                    )
                    break
                }
            }
        }

        serveJob = scope.launch {
            session.otaEvents.collect { otaMsg ->
                if (!_state.value.isServing) return@collect
                lastActivityMs = System.currentTimeMillis()
                val text = String(otaMsg.payload, Charsets.UTF_8)

                when {
                    otaMsg.verb.contains("request-ota-data") -> {
                        val (offset, length) = parseRangeFromPayload(text, imageBytes.size)
                        if (offset < 0 || offset >= imageBytes.size || length <= 0) {
                            haltWithError(
                                liveDevice.deviceId,
                                image,
                                dryRun,
                                "Invalid chunk range offset=$offset len=$length — HALTED",
                            )
                            return@collect
                        }
                        val end = minOf(offset + length, imageBytes.size)
                        val chunk = imageBytes.copyOfRange(offset, end)
                        if (!dryRun) {
                            val pkt = session.getMessageFactory().buildOtaPacket("requestOtaData", chunk)
                            val ok = session.sendControlPacket(
                                pkt,
                                session.getProtocolSpec().ota.otaOpcode,
                                session.getProtocolSpec().ota.otaSubtypes["requestOtaData"] ?: 2,
                                "OTA chunk @$offset (${chunk.size}B)",
                            )
                            if (!ok) {
                                haltWithError(liveDevice.deviceId, image, dryRun, "TX send failed at @$offset — HALTED")
                                return@collect
                            }
                        }
                        _state.update {
                            it.copy(
                                bytesServed = end.toLong(),
                                lastEventNote = "${if (dryRun) "[DRY-RUN] " else ""}Served chunk @$offset..$end / ${imageBytes.size}",
                            )
                        }
                    }
                    otaMsg.verb.contains("notify-ota-started") -> {
                        repositories.logOtaEvent(liveDevice.deviceId, image.fileName, image.md5Hex, dryRun, "STARTED", text)
                        _state.update { it.copy(lastEventNote = "Dongle: notify-ota-started") }
                    }
                    otaMsg.verb.contains("notify-ota-progress") -> {
                        repositories.logOtaEvent(liveDevice.deviceId, image.fileName, image.md5Hex, dryRun, "PROGRESS", text)
                        _state.update { it.copy(lastEventNote = "Dongle progress: $text") }
                    }
                    otaMsg.verb.contains("notify-ota-complete") -> {
                        val isErr = text.contains("error", ignoreCase = true) || text.contains("fail", ignoreCase = true)
                        if (isErr) {
                            haltWithError(liveDevice.deviceId, image, dryRun, "Dongle reported OTA error: $text")
                        } else {
                            repositories.logOtaEvent(liveDevice.deviceId, image.fileName, image.md5Hex, dryRun, "COMPLETE", text)
                            _state.update {
                                it.copy(
                                    isArmed = false,
                                    isServing = false,
                                    bytesServed = imageBytes.size.toLong(),
                                    lastEventNote = "OTA Complete: $text",
                                )
                            }
                            cleanupResources()
                        }
                    }
                }
            }
        }
    }

    fun abort() {
        val wasServing = _state.value.isServing
        session.clearTxQueueOnAbort()
        cleanupResources()
        _state.update {
            it.copy(
                isArmed = false,
                isServing = false,
                lastEventNote = if (wasServing) "Aborted by operator; TX queue unwound" else it.lastEventNote,
            )
        }
    }

    private suspend fun haltWithError(
        deviceId: String,
        image: InspectedFirmwareImage,
        dryRun: Boolean,
        reason: String,
    ) {
        session.clearTxQueueOnAbort()
        repositories.logOtaEvent(deviceId, image.fileName, image.md5Hex, dryRun, "ERROR", reason)
        cleanupResources()
        _state.update {
            it.copy(
                isArmed = false,
                isServing = false,
                haltedError = reason,
                lastEventNote = reason,
            )
        }
    }

    private fun cleanupResources() {
        armedFlag.set(false)
        serveJob?.cancel()
        timeoutJob?.cancel()
        serveJob = null
        timeoutJob = null
        releaseWakeLock()
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MirrorLinkClean:OtaFlash")
            wl.acquire(10 * 60 * 1000L)
            wakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun parseRangeFromPayload(text: String, totalSize: Int): Pair<Int, Int> {
        val jsonStart = text.indexOf('{')
        if (jsonStart >= 0) {
            val sub = text.substring(jsonStart)
            val obj = runCatching { ProtocolLoader.json.parseToJsonElement(sub).jsonObject }.getOrNull()
            if (obj != null) {
                val off = obj["offset"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0
                val len = obj["length"]?.jsonPrimitive?.intOrNull ?: minOf(4096, totalSize - off)
                return off to len
            }
        }
        return 0 to minOf(4096, totalSize)
    }

    companion object {
        private const val CHUNK_TIMEOUT_MS = 15_000L

        fun readBatterySnapshot(context: Context): Pair<Int, Boolean> {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return 100 to true
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = (level * 100) / scale
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            return pct to charging
        }

        fun evaluateGates(input: F5GateInputs): F5GateEvaluation {
            val reasons = mutableListOf<String>()

            // Gate 1: Developer Mode + Brick Warning accepted
            val g1 = input.developerModeEnabled && input.brickWarningAccepted
            if (!g1) reasons += "Gate 1: Developer Mode & brick warning acceptance required"

            // Gate 2: Header target match & CHECKSUM & non-quarantined
            val img = input.inspectedImage
            val dev = input.liveDevice
            val g2Verdict = when {
                img == null || input.isQuarantinedImage -> TargetMatchVerdict.BLOCK
                !img.isActionsFirmware || !img.hasChecksumHeader -> TargetMatchVerdict.BLOCK
                dev == null -> TargetMatchVerdict.WARN
                img.detectedVidVer != null && img.detectedPidVer != null &&
                    (img.detectedVidVer != dev.vidVer || img.detectedPidVer != dev.pidVer) ->
                    TargetMatchVerdict.BLOCK
                else -> TargetMatchVerdict.PASS
            }
            val g2Pass = when (g2Verdict) {
                TargetMatchVerdict.PASS -> true
                TargetMatchVerdict.WARN -> input.overrideWrongTarget || (img != null && img.isActionsFirmware && img.hasChecksumHeader && dev != null)
                TargetMatchVerdict.BLOCK -> input.overrideWrongTarget && img != null && !input.isQuarantinedImage
            }
            if (input.isQuarantinedImage) {
                reasons += "Gate 2: Image was QUARANTINED due to MD5 mismatch and is unreachable"
            } else if (!g2Pass) {
                reasons += "Gate 2: Valid ActionsFirmware CHECKSUM image & target match required (or enable override)"
            }

            // Gate 3: Verified stock backup in Room or external SPI backup acknowledgement
            val g3 = input.verifiedBackupInRoom != null || input.holdExternalSpiBackupAck
            if (!g3) reasons += "Gate 3: Verified stock backup in Room or external SPI backup acknowledgement required"

            // Gate 4: Typed FLASH <deviceid>
            val expectedToken = "FLASH ${dev?.deviceId ?: "UNKNOWN"}"
            val g4 = dev != null && input.typedFlashConfirm.trim() == expectedToken
            if (!g4) reasons += "Gate 4: Must type exact confirmation '$expectedToken'"

            // Gate 5: Explicit brick risk checkbox
            val g5 = input.brickRiskCheckboxAccepted
            if (!g5) reasons += "Gate 5: Brick-risk checkbox must be checked"

            // Gate 6: Battery >30% or charging
            val g6 = input.batteryLevelPct > 30 || input.isCharging
            if (!g6) reasons += "Gate 6: Battery must be >30% or charging (now ${input.batteryLevelPct}%)"

            return F5GateEvaluation(
                gate1DevAndWarning = g1,
                gate2Verdict = g2Verdict,
                gate2Passed = g2Pass,
                gate3BackupReady = g3,
                gate4TypedConfirmReady = g4,
                gate5CheckboxReady = g5,
                gate6BatteryReady = g6,
                allPassed = g1 && g2Pass && g3 && g4 && g5 && g6,
                blockingReasons = reasons,
            )
        }
    }
}
