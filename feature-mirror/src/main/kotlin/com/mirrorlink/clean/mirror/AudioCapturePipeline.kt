package com.mirrorlink.clean.mirror

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Dual-path audio pipeline:
 * 1) AOA Internal Capture via AudioPlaybackCapture (lazy RECORD_AUDIO check; falls back cleanly).
 * 2) UAC / ADB Hardware Audio Detection (am7xx_dac.ko / getDacTime.app) bypassing app capture restrictions.
 */
class AudioCapturePipeline(
    private val context: Context,
    private val onAudioChunk: (pcmBytes: ByteArray, ptsUs: Long) -> Unit,
    private val onStatusChanged: (AudioCaptureStatus) -> Unit,
) {
    private var record: AudioRecord? = null
    private var captureJob: Job? = null
    @Volatile private var avOffsetUs: Long = 0L

    fun setAvOffsetMs(offsetMs: Int) {
        avOffsetUs = offsetMs.toLong() * 1000L
    }

    fun isUsbAudioSinkConnected(): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { dev ->
            dev.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    fun start(scope: CoroutineScope, projection: MediaProjection, config: MirrorConfig) {
        stop()
        setAvOffsetMs(config.avOffsetMs)

        when (config.audioRouteMode) {
            AudioRouteMode.VIDEO_ONLY -> {
                onStatusChanged(AudioCaptureStatus.DISABLED)
                return
            }
            AudioRouteMode.UAC_USB_BYPASS -> {
                onStatusChanged(AudioCaptureStatus.UAC_ROUTED)
                return
            }
            AudioRouteMode.AOA_INTERNAL -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    onStatusChanged(AudioCaptureStatus.DISABLED)
                    return
                }
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    onStatusChanged(AudioCaptureStatus.PERMISSION_MISSING)
                    return
                }
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onStatusChanged(AudioCaptureStatus.DISABLED)
            return
        }

        val sampleRate = config.sampleRateHz
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(4096)

        val recorder = try {
            Api29PlaybackCapture.buildRecorder(projection, sampleRate, channelMask, encoding, minBuf)
        } catch (_: SecurityException) {
            onStatusChanged(AudioCaptureStatus.PERMISSION_MISSING)
            return
        } catch (_: Exception) {
            onStatusChanged(AudioCaptureStatus.BLOCKED_BY_APP)
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onStatusChanged(AudioCaptureStatus.BLOCKED_BY_APP)
            return
        }

        record = recorder
        recorder.startRecording()
        onStatusChanged(AudioCaptureStatus.STREAMING)

        captureJob = scope.launch(Dispatchers.IO) {
            val chunkSize = 3840 // ~20ms @ 48kHz stereo 16-bit
            val buf = ByteArray(chunkSize)
            var silentReads = 0
            while (isActive) {
                val n = recorder.read(buf, 0, buf.size)
                if (n > 0) {
                    val isAllZero = buf.take(n).all { it == 0.toByte() }
                    if (isAllZero) {
                        silentReads++
                        if (silentReads == 100) {
                            onStatusChanged(AudioCaptureStatus.BLOCKED_BY_APP)
                        }
                    } else {
                        if (silentReads >= 100) {
                            onStatusChanged(AudioCaptureStatus.STREAMING)
                        }
                        silentReads = 0
                    }
                    val ptsUs = (System.nanoTime() / 1000L) + avOffsetUs
                    onAudioChunk(buf.copyOf(n), ptsUs)
                }
            }
        }
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        onStatusChanged(AudioCaptureStatus.IDLE)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29PlaybackCapture {
        fun buildRecorder(
            projection: MediaProjection,
            sampleRate: Int,
            channelMask: Int,
            encoding: Int,
            minBuf: Int,
        ): AudioRecord {
            val captureCfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            return AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureCfg)
                .build()
        }
    }
}
