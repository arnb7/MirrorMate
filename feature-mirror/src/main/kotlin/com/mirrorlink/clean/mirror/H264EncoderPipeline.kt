package com.mirrorlink.clean.mirror

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream

/**
 * Hardware H.264 encoder pipeline tuned for the AM8251 hx170dec.ko Hantro decoder:
 * - Zero B-frames, CBR, low-latency (KEY_LATENCY=0)
 * - Emits SPS/PPS separately from IDR/P-slice packets (wireUI_video_feed compatibility)
 * - Reuses a single VirtualDisplay via resize()+setSurface() on Android 14+ reconfigure
 */
class H264EncoderPipeline(
    private val projection: MediaProjection,
    private val densityDpi: Int,
    private val phoneWidth: Int,
    private val phoneHeight: Int,
    private val onEncodedFrame: (annexB: ByteArray, isKeyFrame: Boolean, ptsUs: Long) -> Unit,
    private val onStatusNote: (String) -> Unit,
    private val onEncoderStalled: () -> Unit = {},
) {
    private val pipelineMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var glBridge: GlFrameBridge? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainJob: Job? = null

    @Volatile private var cachedSps: ByteArray? = null
    @Volatile private var cachedPps: ByteArray? = null
    @Volatile private var cachedCombinedCsd: ByteArray? = null
    @Volatile private var csdSentForCurrentCodec = false
    @Volatile private var currentConfig: MirrorConfig? = null
    @Volatile private var currentBitrateBps: Int = 4_000_000

    private var pooledBuffer = ByteArray(512 * 1024)

    fun start(scope: CoroutineScope, config: MirrorConfig) {
        stopped = false
        scope.launch(Dispatchers.Default) {
            startOrReconfigure(scope, config)
        }
    }

    fun setPaused(paused: Boolean) {
        glBridge?.setPaused(paused)
    }

    fun isHealthy(): Boolean {
        return !stopped && codec != null && drainJob?.isActive == true
    }

    fun invalidateCsdAndRequestIdr() {
        csdSentForCurrentCodec = false
        requestSyncFrame()
    }

    fun updateLiveTransform(config: MirrorConfig) {
        currentConfig = config
        glBridge?.updateTransform(
            newScaleMode = config.aspectScaleMode,
            newRotationDegrees = config.rotationDegrees,
            newForceLandscape = config.forceLandscape,
            newTargetFps = config.fps,
        )
        requestSyncFrame()
    }

    /**
     * Stops only the active MediaCodec + drainLoop while keeping VirtualDisplay intact,
     * allowing MirrorForegroundService to flush stale video frames and emit MIRR[STAR]
     * cleanly before starting the replacement encoder.
     */
    suspend fun stopEncoderOnly() = pipelineMutex.withLock {
        stopEncoderInternal()
    }

    private suspend fun stopEncoderInternal() {
        drainJob?.cancelAndJoin()
        drainJob = null
        runCatching { virtualDisplay?.surface = null }
        runCatching { glBridge?.release() }
        glBridge = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { surface?.release() }
        codec = null
        surface = null
        clearCsdCache()
    }

    private fun clearCsdCache() {
        cachedSps = null
        cachedPps = null
        cachedCombinedCsd = null
        csdSentForCurrentCodec = false
    }

    suspend fun startOrReconfigure(scope: CoroutineScope, config: MirrorConfig) = pipelineMutex.withLock {
        if (stopped) return@withLock
        runCatching {
            stopEncoderInternal()

            currentConfig = config
            currentBitrateBps = config.bitrateBps

            val (encW, encH) = GlFrameBridge.computeTargetDimensions(config, phoneWidth, phoneHeight)
            val capScale = 1920f / maxOf(phoneWidth, phoneHeight).coerceAtLeast(1)
            val capW = if (capScale < 1f) (phoneWidth * capScale).toInt().coerceAtLeast(320) else phoneWidth.coerceAtLeast(320)
            val capH = if (capScale < 1f) (phoneHeight * capScale).toInt().coerceAtLeast(320) else phoneHeight.coerceAtLeast(320)

            val requestedProfile = if (config.h264Profile == H264ProfileOption.MAIN) {
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain
            } else {
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            }
            val (encoder, usedFallback) = configureBestEncoder(encW, encH, config, requestedProfile)

            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            val bridge = GlFrameBridge(
                encoderSurface = encoderInputSurface,
                encWidth = encW,
                encHeight = encH,
                captureWidth = capW,
                captureHeight = capH,
                initialScaleMode = config.aspectScaleMode,
                initialRotationDegrees = config.rotationDegrees,
                initialForceLandscape = config.forceLandscape,
                initialTargetFps = config.fps,
            )
            val vDisplayTargetSurface = bridge.inputSurface ?: encoderInputSurface

            val vDisplayCallback = object : VirtualDisplay.Callback() {
                override fun onPaused() {
                    glBridge?.setPaused(true)
                }

                override fun onResumed() {
                    glBridge?.setPaused(false)
                    csdSentForCurrentCodec = false
                    requestSyncFrame()
                }
            }

            val existingVDisplay = virtualDisplay
            if (existingVDisplay == null) {
                virtualDisplay = projection.createVirtualDisplay(
                    "MirrorLinkCleanDisplay",
                    capW,
                    capH,
                    densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    vDisplayTargetSurface,
                    vDisplayCallback,
                    mainHandler,
                )
            } else {
                try {
                    existingVDisplay.resize(capW, capH, densityDpi)
                    existingVDisplay.surface = vDisplayTargetSurface
                } catch (_: Exception) {
                    runCatching { existingVDisplay.release() }
                    virtualDisplay = projection.createVirtualDisplay(
                        "MirrorLinkCleanDisplay",
                        capW,
                        capH,
                        densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        vDisplayTargetSurface,
                        vDisplayCallback,
                        mainHandler,
                    )
                }
            }

            glBridge = bridge
            codec = encoder
            surface = encoderInputSurface
            val profLabel = if (!usedFallback) config.h264Profile.label else "Baseline Fallback"
            onStatusNote("H.264 ${encW}x${encH}@${config.fps} [${config.aspectScaleMode.label}] ($profLabel)")

            drainJob = scope.launch(Dispatchers.Default) {
                drainLoop(encoder)
            }
            requestSyncFrame()
        }.onFailure { err ->
            onStatusNote("Encoder error: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    private fun configureBestEncoder(
        width: Int,
        height: Int,
        config: MirrorConfig,
        requestedProfile: Int,
    ): Pair<MediaCodec, Boolean> {
        val attempts = listOf(
            // 1) Requested profile + explicit Level 4.0 + CBR + B=0
            Triple(requestedProfile, true, true),
            // 2) Baseline profile + CBR + B=0 without hard Level cap (broader Qualcomm/MTK/Exynos compat)
            Triple(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, false, true),
            // 3) Unconstrained safe fallback
            Triple(null as Int?, false, false),
        )
        var lastError: Exception? = null
        for ((idx, attempt) in attempts.withIndex()) {
            val (prof, enforceLevel, enforceCbr) = attempt
            var enc: MediaCodec? = null
            try {
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val fmt = buildMediaFormat(
                    width = width,
                    height = height,
                    config = config,
                    profile = prof,
                    enforceLevel = enforceLevel,
                    enforceCbr = enforceCbr,
                )
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return enc to (idx > 0)
            } catch (e: Exception) {
                lastError = e
                runCatching { enc?.release() }
            }
        }
        throw (lastError ?: IllegalStateException("Unable to configure AVC encoder"))
    }

    private fun buildMediaFormat(
        width: Int,
        height: Int,
        config: MirrorConfig,
        profile: Int?,
        enforceLevel: Boolean,
        enforceCbr: Boolean,
    ): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
        setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        // Re-emit static screens every 100ms so hx170dec gets initial IDR/reference frames & USB doesn't idle-timeout
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        if (profile != null) {
            setInteger(MediaFormat.KEY_PROFILE, profile)
            if (enforceLevel) {
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
            }
        }
        if (enforceCbr) {
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
            )
            if (Build.VERSION.SDK_INT >= 30) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            } else {
                setInteger("latency", 0)
            }
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
    }

    fun requestSyncFrame() {
        val enc = codec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            enc.setParameters(params)
        }
    }

    fun updateBitrateBps(newBitrateBps: Int) {
        val clamped = newBitrateBps.coerceIn(500_000, 12_000_000)
        if (clamped == currentBitrateBps) return
        currentBitrateBps = clamped
        val enc = codec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            enc.setParameters(params)
        }
    }

    private fun CoroutineScope.drainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var abnormalExit = false
        while (isActive) {
            val idx = try {
                encoder.dequeueOutputBuffer(info, 15_000L)
            } catch (_: IllegalStateException) {
                abnormalExit = true
                break
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                updateCsdFromFormat(encoder.outputFormat)
                continue
            }
            if (idx < 0) continue

            try {
                val outBuf = encoder.getOutputBuffer(idx) ?: continue
                if (info.size > 0) {
                    if (pooledBuffer.size < info.size) {
                        pooledBuffer = ByteArray(info.size)
                    }
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    outBuf.get(pooledBuffer, 0, info.size)

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isKeyFlag = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                    val parsed = parseAnnexBNals(pooledBuffer, info.size)
                    if (parsed.sps != null) updateSps(parsed.sps)
                    if (parsed.pps != null) updatePps(parsed.pps)

                    val sliceBytes = parsed.vclSlice
                    if (!isConfig && sliceBytes != null && sliceBytes.size >= 5) {
                        val isIdr = isKeyFlag || parsed.containsIdr
                        if (isIdr || !csdSentForCurrentCodec) {
                            val combined = cachedCombinedCsd
                            if (combined != null && combined.size >= 10) {
                                // Send combined [00 00 00 01 <SPS>][00 00 00 01 <PPS>] once right before IDR/first slice
                                // so libwirePlayer.so wire_SetFrameSPSPPS() never gets overwritten by a lone PPS!
                                onEncodedFrame(combined, false, info.presentationTimeUs)
                                csdSentForCurrentCodec = true
                            }
                        }
                        onEncodedFrame(sliceBytes, isIdr, info.presentationTimeUs)
                    }
                }
            } catch (_: IllegalStateException) {
                abnormalExit = true
                break
            } finally {
                runCatching { encoder.releaseOutputBuffer(idx, false) }
            }
        }
        if (abnormalExit && isActive && !stopped && codec === encoder) {
            onEncoderStalled()
        }
    }

    private fun updateCsdFromFormat(format: MediaFormat) {
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            val bb = format.getByteBuffer(key) ?: continue
            val dup = bb.duplicate()
            dup.rewind()
            val raw = ByteArray(dup.remaining())
            dup.get(raw)
            val parsed = parseAnnexBNals(raw, raw.size)
            if (parsed.sps != null) updateSps(parsed.sps)
            if (parsed.pps != null) updatePps(parsed.pps)
        }
    }

    private fun updateSps(sps: ByteArray) {
        cachedSps = sps
        rebuildCombinedCsd()
    }

    private fun updatePps(pps: ByteArray) {
        cachedPps = pps
        rebuildCombinedCsd()
    }

    private fun rebuildCombinedCsd() {
        val sps = cachedSps ?: return
        val pps = cachedPps ?: return
        val combined = ByteArray(sps.size + pps.size)
        System.arraycopy(sps, 0, combined, 0, sps.size)
        System.arraycopy(pps, 0, combined, sps.size, pps.size)
        cachedCombinedCsd = combined
        csdSentForCurrentCodec = false
    }

    fun stop() {
        stopped = true
        drainJob?.cancel()
        drainJob = null
        runCatching { virtualDisplay?.surface = null }
        runCatching { virtualDisplay?.release() }
        runCatching { glBridge?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { surface?.release() }
        glBridge = null
        virtualDisplay = null
        codec = null
        surface = null
        clearCsdCache()
    }

    data class ParsedNalGroup(
        val sps: ByteArray?,
        val pps: ByteArray?,
        val vclSlice: ByteArray?,
        val containsIdr: Boolean,
    ) {
        override fun equals(other: Any?): Boolean =
            other is ParsedNalGroup &&
                sps.contentEqualsNullable(other.sps) &&
                pps.contentEqualsNullable(other.pps) &&
                vclSlice.contentEqualsNullable(other.vclSlice) &&
                containsIdr == other.containsIdr

        override fun hashCode(): Int = (sps?.contentHashCode() ?: 0) * 31 + (pps?.contentHashCode() ?: 0)
    }

    companion object {
        private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
            if (this == null) other == null else other != null && this.contentEquals(other)

        /**
         * Splits any Annex-B H.264 access unit (handling both 3-byte 00 00 01 and 4-byte 00 00 00 01 start codes
         * at arbitrary offsets), normalizes every NALU to 4-byte start code, isolates SPS (7) & PPS (8),
         * strips AUD (9) / Filler (12), and joins VCL slices for wireUI.app / libwirePlayer.so.
         */
        fun parseAnnexBNals(annexB: ByteArray, length: Int = annexB.size): ParsedNalGroup {
            val limit = length.coerceIn(0, annexB.size)
            val starts = mutableListOf<Pair<Int, Int>>() // (offset, startCodeLen)
            var i = 0
            while (i <= limit - 4) {
                if (annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte()) {
                    if (annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte()) {
                        starts += i to 4
                        i += 4
                        continue
                    } else if (annexB[i + 2] == 1.toByte()) {
                        starts += i to 3
                        i += 3
                        continue
                    }
                }
                i++
            }
            // Check final 3 bytes if limit ends with a tiny NALU prefixed by 3-byte start code
            if (i == limit - 3 && i >= 0 &&
                annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte()
            ) {
                starts += i to 3
            }

            if (starts.isEmpty()) {
                val slice = if (limit >= 5) annexB.copyOf(limit) else null
                return ParsedNalGroup(sps = null, pps = null, vclSlice = slice, containsIdr = false)
            }

            var spsOut: ByteArrayOutputStream? = null
            var ppsOut: ByteArrayOutputStream? = null
            val sliceOut = ByteArrayOutputStream()
            var hasIdr = false

            for (idx in starts.indices) {
                val (start, scLen) = starts[idx]
                val end = if (idx + 1 < starts.size) starts[idx + 1].first else limit
                if (start + scLen >= end) continue
                val nalType = annexB[start + scLen].toInt() and 0x1F
                val naluLen = end - (start + scLen)

                fun writeNormalized(dst: ByteArrayOutputStream) {
                    dst.write(0)
                    dst.write(0)
                    dst.write(0)
                    dst.write(1)
                    dst.write(annexB, start + scLen, naluLen)
                }

                when (nalType) {
                    7 -> writeNormalized((spsOut ?: ByteArrayOutputStream()).also { spsOut = it })
                    8 -> writeNormalized((ppsOut ?: ByteArrayOutputStream()).also { ppsOut = it })
                    9, 12 -> Unit // Strip AUD / filler data cleanly
                    else -> {
                        if (nalType == 5) hasIdr = true
                        writeNormalized(sliceOut)
                    }
                }
            }

            return ParsedNalGroup(
                sps = spsOut?.toByteArray(),
                pps = ppsOut?.toByteArray(),
                vclSlice = if (sliceOut.size() > 0) sliceOut.toByteArray() else null,
                containsIdr = hasIdr,
            )
        }

        /**
         * Kept for binary/unit compatibility: splits leading SPS (7) / PPS (8) from VCL video slices
         * (IDR=5, P-slice=1). wireUI.app (0x404c60) routes any packet whose first NALU is type 7 or 8
         * exclusively to wire_SetFrameSPSPPS() and returns -1 without calling wire_HantroPlay().
         */
        fun splitSpsPpsAndSlice(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
            val parsed = parseAnnexBNals(annexB, annexB.size)
            val csd = if (parsed.sps != null || parsed.pps != null) {
                ByteArrayOutputStream().apply {
                    parsed.sps?.let { write(it) }
                    parsed.pps?.let { write(it) }
                }.toByteArray()
            } else {
                null
            }
            return csd to parsed.vclSlice
        }
    }
}
