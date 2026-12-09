package com.mirrorlink.clean.sniffer

import com.mirrorlink.clean.protocol.FrameCodec
import com.mirrorlink.clean.protocol.HexUtils
import com.mirrorlink.clean.transport.DongleSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface ProbeBuildResult {
    data class Ready(val wireBytes: ByteArray, val previewHex: String, val summary: String) : ProbeBuildResult
    data class Blocked(val reason: String) : ProbeBuildResult
}

/**
 * Raw Hex / UTF-8 / JSON Frame Prober with rate limiter and strict F5 OTA safety block.
 */
class RawProber(
    private val session: DongleSession,
    private val isF5OtaArmed: () -> Boolean,
) {
    private var repeatJob: Job? = null

    fun buildProbe(
        input: String,
        isHexMode: Boolean,
        autoFrame: Boolean,
        fourCc: String,
        subtype: Int,
    ): ProbeBuildResult {
        val rawPayload = try {
            if (isHexMode) HexUtils.decodeHex(input) else input.toByteArray(Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return ProbeBuildResult.Blocked(e.message ?: "Invalid hex input")
        }

        // HARD SAFETY RULE: block request-ota* verbs unless F5 OTA Pusher is explicitly armed
        val asciiCheck = String(rawPayload, Charsets.UTF_8).lowercase()
        if (asciiCheck.contains("request-ota") && !isF5OtaArmed()) {
            return ProbeBuildResult.Blocked(
                "HARD-BLOCKED: 'request-ota*' verbs are forbidden in Raw Prober unless F5 Local OTA Pusher is armed.",
            )
        }

        val spec = session.getProtocolSpec()
        val wireBytes = if (autoFrame) {
            val cleanFourCc = fourCc.padEnd(4, '_').take(4)
            FrameCodec(spec).encodeFrame(
                fourCc = cleanFourCc,
                seqFlags = 0x00010000,
                subtype = subtype,
                payload = rawPayload,
            )
        } else {
            rawPayload
        }

        val summary = if (autoFrame) "PROBE $fourCc[$subtype] (${wireBytes.size}B)" else "PROBE RAW (${wireBytes.size}B)"
        return ProbeBuildResult.Ready(
            wireBytes = wireBytes,
            previewHex = HexUtils.encodeHex(wireBytes.copyOf(minOf(wireBytes.size, 128))),
            summary = summary,
        )
    }

    fun sendOnce(probe: ProbeBuildResult.Ready, fourCc: String?, subtype: Int?, autoFrame: Boolean): Boolean {
        return if (autoFrame && fourCc != null) {
            session.sendControlPacket(probe.wireBytes, fourCc, subtype, probe.summary)
        } else {
            session.sendRawBytesUnchecked(probe.wireBytes, probe.summary)
        }
    }

    fun startRepeat(
        scope: CoroutineScope,
        probe: ProbeBuildResult.Ready,
        fourCc: String?,
        subtype: Int?,
        autoFrame: Boolean,
        ratePerSec: Int = 10,
        count: Int = 10,
        onFinished: () -> Unit,
    ) {
        stopRepeat()
        val safeRate = ratePerSec.coerceIn(1, 10)
        val intervalMs = 1000L / safeRate
        repeatJob = scope.launch {
            repeat(count.coerceAtLeast(1)) {
                if (!isActive) return@launch
                sendOnce(probe, fourCc, subtype, autoFrame)
                delay(intervalMs)
            }
            onFinished()
        }
    }

    fun stopRepeat() {
        repeatJob?.cancel()
        repeatJob = null
    }
}
