package com.mirrorlink.clean.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.mirrorlink.clean.transport.DongleSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MirrorForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): MirrorForegroundService = this@MirrorForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var projection: MediaProjection? = null
    private var encoderPipeline: H264EncoderPipeline? = null
    private var audioPipeline: AudioCapturePipeline? = null
    private var sessionRef: DongleSession? = null

    private var config: MirrorConfig = MirrorConfig()
    private var frameCounter = 0L
    private var byteCounter = 0L
    private var txSentTotal = 0L
    private var txBlockedTotal = 0L
    private var baseCodecNote = "Ready"
    private var tickerJob: kotlinx.coroutines.Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var caffeineWakeLock: PowerManager.WakeLock? = null

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    encoderPipeline?.setPaused(true)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    encoderPipeline?.setPaused(false)
                    recoverEncoderAfterWake(forceRebuild = false)
                }
            }
        }
    }

    private val _telemetry = MutableStateFlow(MirrorTelemetry())
    val telemetry: StateFlow<MirrorTelemetry> = _telemetry.asStateFlow()

    fun currentConfig(): MirrorConfig = config

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenStateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(screenStateReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopMirroring(stopLinkService = true)
            ACTION_FORCE_IDR -> forceKeyframe()
            ACTION_KEEP_LINK -> promoteConnectedLink()
            ACTION_TOGGLE_CAFFEINE -> setCaffeineActive(!caffeineFlow.value, fromTileOrCommand = true)
            ACTION_SET_CAFFEINE -> {
                val en = intent.getBooleanExtra(EXTRA_CAFFEINE_ENABLED, false)
                setCaffeineActive(en, fromTileOrCommand = true)
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep USB accessory link & foreground mirror alive when user swipes Recents card away
        super.onTaskRemoved(rootIntent)
    }

    private fun promoteConnectedLink() {
        acquireWakeLock()
        if (_telemetry.value.isMirroring) return
        val notif = buildNotification(
            if (caffeineFlow.value) "USB link active • Caffeine Stay-Awake ON"
            else "USB link active — shielded from background kill"
        )
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    fun startMirroring(
        session: DongleSession,
        resultCode: Int,
        resultData: Intent,
        initialConfig: MirrorConfig,
    ) {
        tickerJob?.cancel()
        encoderPipeline?.stop()
        audioPipeline?.stop()
        runCatching { projection?.stop() }
        acquireWakeLock()

        sessionRef = session
        config = initialConfig
        setCaffeineActive(initialConfig.caffeineKeepAwake, fromTileOrCommand = false)
        frameCounter = 0L
        byteCounter = 0L
        txSentTotal = 0L
        txBlockedTotal = 0L
        baseCodecNote = "Starting encoder..."

        val notif = buildNotification("Streaming ${initialConfig.resolutionPreset.label} @ ${initialConfig.fps}fps")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, resultData) ?: run {
            stopSelf()
            return
        }
        projection = mp

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopMirroring()
            }
        }, null)

        val dm = resources.displayMetrics
        val phoneW = dm.widthPixels.coerceAtLeast(320)
        val phoneH = dm.heightPixels.coerceAtLeast(320)
        sendVideoInitForConfig(session, initialConfig, phoneW, phoneH)

        val h264 = H264EncoderPipeline(
            projection = mp,
            densityDpi = dm.densityDpi,
            phoneWidth = phoneW,
            phoneHeight = phoneH,
            onEncodedFrame = { annexB, isKey, _ ->
                val pkt = session.getMessageFactory().buildVideoData(
                    annexBFrame = annexB,
                    isKeyFrame = isKey,
                    // GlFrameBridge performs GPU rotation/aspect-scaling before H.264 encode, so VDAT rotation=0.
                    rotationDegrees = 0,
                )
                val ok = session.sendVideoPacket(
                    pkt,
                    session.getProtocolSpec().controls.videoDataSubtype,
                    isKey,
                )
                if (ok) {
                    frameCounter++
                    byteCounter += pkt.size
                    txSentTotal++
                } else {
                    txBlockedTotal++
                }
                if (isKey) {
                    _telemetry.update { it.copy(idrCount = it.idrCount + 1) }
                }
            },
            onStatusNote = { note ->
                baseCodecNote = note
                _telemetry.update { it.copy(lastCodecNote = note) }
            },
            onEncoderStalled = {
                recoverEncoderAfterWake(forceRebuild = true)
            },
        )
        encoderPipeline = h264
        h264.start(serviceScope, initialConfig)

        // AM8251 AOA audio reads raw 48kHz PCM via USB Audio Class (/dev/usb_accessory), NOT bulk MIRR/VDAT.
        // Do not push PCM bytes through bulk control/video queues or hx170dec will corrupt video decode.
        val audio = AudioCapturePipeline(
            context = this,
            onAudioChunk = { _, _ -> },
            onStatusChanged = { st ->
                _telemetry.update { it.copy(audioStatus = st) }
            },
        )
        audioPipeline = audio
        audio.start(serviceScope, mp, initialConfig)

        _telemetry.update {
            MirrorTelemetry(
                isMirroring = true,
                effectiveBitrateBps = initialConfig.bitrateBps,
                audioStatus = it.audioStatus,
                uacHardwareDetected = audio.isUsbAudioSinkConnected(),
                lastCodecNote = baseCodecNote,
            )
        }
        startTelemetryTicker(session)
    }

    private fun currentPhoneDims(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(320) to dm.heightPixels.coerceAtLeast(320)
    }

    private fun sendVideoInitForConfig(
        session: DongleSession,
        cfg: MirrorConfig,
        phoneW: Int,
        phoneH: Int,
    ) {
        val (w, h) = GlFrameBridge.computeTargetDimensions(cfg, phoneW, phoneH)
        val factory = session.getMessageFactory()
        session.sendControlPacket(
            factory.buildVideoInit(w, h, cfg.bitrateBps, cfg.fps),
            session.getProtocolSpec().controls.videoInitOpcode,
            session.getProtocolSpec().controls.videoInitSubtype,
            "MIRR[STAR] ${w}x${h}@${cfg.fps}",
        )
    }

    private val configMutex = kotlinx.coroutines.sync.Mutex()

    fun applyLiveConfig(newConfig: MirrorConfig) {
        val prev = config
        config = newConfig
        if (prev.caffeineKeepAwake != newConfig.caffeineKeepAwake) {
            setCaffeineActive(newConfig.caffeineKeepAwake, fromTileOrCommand = false)
        }
        val session = sessionRef
        if (session != null) {
            sendChangedControlTunables(session, prev, newConfig)
        }
        val (phoneW, phoneH) = currentPhoneDims()
        val prevDims = GlFrameBridge.computeTargetDimensions(prev, phoneW, phoneH)
        val nextDims = GlFrameBridge.computeTargetDimensions(newConfig, phoneW, phoneH)

        val encoderRestartNeeded =
            prevDims != nextDims ||
                prev.fps != newConfig.fps ||
                prev.h264Profile != newConfig.h264Profile

        if (encoderRestartNeeded) {
            val mp = projection
            val pipeline = encoderPipeline
            if (mp != null && pipeline != null && _telemetry.value.isMirroring) {
                serviceScope.launch(Dispatchers.Default) {
                    configMutex.lock()
                    try {
                        pipeline.stopEncoderOnly()
                        session?.clearVideoQueue()
                        val latestCfg = config
                        val (pw, ph) = currentPhoneDims()
                        if (session != null && _telemetry.value.isMirroring) {
                            sendVideoInitForConfig(session, latestCfg, pw, ph)
                        }
                        pipeline.startOrReconfigure(serviceScope, latestCfg)
                    } finally {
                        configMutex.unlock()
                    }
                }
            }
        } else {
            if (prev.bitrateBps != newConfig.bitrateBps) {
                encoderPipeline?.updateBitrateBps(newConfig.bitrateBps)
                _telemetry.update { it.copy(effectiveBitrateBps = newConfig.bitrateBps) }
            }
            if (prev.aspectScaleMode != newConfig.aspectScaleMode ||
                prev.rotationDegrees != newConfig.rotationDegrees ||
                prev.forceLandscape != newConfig.forceLandscape ||
                prev.fullScreenMode != newConfig.fullScreenMode
            ) {
                encoderPipeline?.updateLiveTransform(newConfig)
            }
        }

        audioPipeline?.setAvOffsetMs(newConfig.avOffsetMs)
        if (prev.audioRouteMode != newConfig.audioRouteMode) {
            val mp = projection
            if (mp != null && _telemetry.value.isMirroring) {
                audioPipeline?.start(serviceScope, mp, newConfig)
            }
        }
    }

    fun forceKeyframe() {
        encoderPipeline?.requestSyncFrame()
    }

    private fun recoverEncoderAfterWake(forceRebuild: Boolean) {
        val pipeline = encoderPipeline ?: return
        if (!_telemetry.value.isMirroring) return
        if (!forceRebuild && pipeline.isHealthy()) {
            pipeline.invalidateCsdAndRequestIdr()
            return
        }
        serviceScope.launch {
            configMutex.lock()
            try {
                if (!_telemetry.value.isMirroring) return@launch
                if (!forceRebuild && pipeline.isHealthy()) {
                    pipeline.invalidateCsdAndRequestIdr()
                    return@launch
                }
                val session = sessionRef
                pipeline.stopEncoderOnly()
                session?.clearVideoQueue()
                val latestCfg = config
                val (pw, ph) = currentPhoneDims()
                if (session != null) {
                    sendVideoInitForConfig(session, latestCfg, pw, ph)
                }
                pipeline.startOrReconfigure(serviceScope, latestCfg)
            } finally {
                configMutex.unlock()
            }
        }
    }

    private fun sendChangedControlTunables(session: DongleSession, prev: MirrorConfig, cfg: MirrorConfig) {
        val factory = session.getMessageFactory()
        val op = session.getProtocolSpec().controls.controlOpcode
        val tpl = session.getProtocolSpec().controls.templates

        fun sendTpl(key: String, params: Map<String, String>) {
            val specTpl = tpl[key] ?: return
            val bytes = factory.buildControlCommand(key, params)
            session.sendControlPacket(bytes, op, specTpl.subtype, "$key $params")
        }

        // NOTE: Do NOT send APP_ type=14 (setResolution) on H.264 stream preset switches: libmirror.so
        // treats type=14 as persistent HDMI TV timing reconfiguration (/mnt/vram/sage_force_format.data),
        // whereas MIRR[STAR] + wire_HantroPlay cleanly scales any H.264 stream resolution.
        if (prev.qualityMode != cfg.qualityMode) {
            sendTpl(
                "setMirrorMode",
                mapOf("mode" to cfg.qualityMode.modeId.toString(), "qua" to cfg.qualityMode.qualityId.toString()),
            )
        }
        if (prev.forceLandscape != cfg.forceLandscape) {
            sendTpl("forceLandscape", mapOf("enabled" to if (cfg.forceLandscape) "1" else "0"))
        }
        if (prev.fullScreenMode != cfg.fullScreenMode) {
            sendTpl("setFullScreen", mapOf("enabled" to if (cfg.fullScreenMode) "1" else "0"))
        }
    }

    private fun startTelemetryTicker(session: DongleSession) {
        tickerJob?.cancel()
        tickerJob = serviceScope.launch {
            while (isActive && _telemetry.value.isMirroring) {
                delay(1000L)
                val fps = frameCounter.toFloat()
                val kbps = ((byteCounter * 8L) / 1000L).toInt()
                frameCounter = 0L
                byteCounter = 0L

                val snap = session.snapshot.value
                val latency = snap.lastWriteLatencyMs
                // Adaptive bitrate backoff if USB write latency spikes > 80ms
                if (latency > 80L && _telemetry.value.effectiveBitrateBps > 1_000_000) {
                    val lowered = (_telemetry.value.effectiveBitrateBps * 3) / 4
                    encoderPipeline?.updateBitrateBps(lowered)
                    _telemetry.update {
                        it.copy(
                            effectiveBitrateBps = lowered,
                            adaptiveBackoffCount = it.adaptiveBackoffCount + 1,
                        )
                    }
                }
                _telemetry.update { cur ->
                    val nextSpark = (cur.latencySparklineMs + latency).takeLast(32)
                    cur.copy(
                        measuredFps = fps,
                        measuredKbps = kbps,
                        writeLatencyMs = latency,
                        latencySparklineMs = nextSpark,
                        droppedFrames = snap.droppedVideoFrames,
                        uacHardwareDetected = audioPipeline?.isUsbAudioSinkConnected() == true,
                        lastCodecNote = "$baseCodecNote • TX:$txSentTotal / Err:$txBlockedTotal",
                    )
                }
            }
        }
    }

    fun stopMirroring(stopLinkService: Boolean = false) {
        tickerJob?.cancel()
        tickerJob = null
        encoderPipeline?.stop()
        audioPipeline?.stop()
        runCatching { projection?.stop() }
        encoderPipeline = null
        audioPipeline = null
        projection = null
        if (stopLinkService) {
            setCaffeineActive(false, fromTileOrCommand = false)
        }
        val keepCaffeine = !stopLinkService && caffeineFlow.value
        _telemetry.update { MirrorTelemetry(caffeineActive = keepCaffeine) }
        val linkReady = !stopLinkService &&
            sessionRef?.snapshot?.value?.state == com.mirrorlink.clean.transport.ConnectionState.READY
        if (linkReady) {
            promoteConnectedLink()
        } else if (keepCaffeine) {
            promoteCaffeineOnly()
        } else {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun promoteCaffeineOnly() {
        val notif = buildNotification("Caffeine Stay-Awake ON — screen won't lock")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    @Suppress("DEPRECATION")
    private fun setCaffeineActive(enabled: Boolean, fromTileOrCommand: Boolean) {
        if (enabled) {
            if (caffeineWakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                caffeineWakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "MirrorMate::CaffeineWakeLock",
                ).apply {
                    setReferenceCounted(false)
                    acquire(12 * 60 * 60 * 1000L) // 12h max safety timeout
                }
            }
            caffeineFlow.value = true
            _telemetry.update { it.copy(caffeineActive = true) }
            if (fromTileOrCommand && !_telemetry.value.isMirroring) {
                val linkReady = sessionRef?.snapshot?.value?.state == com.mirrorlink.clean.transport.ConnectionState.READY
                if (linkReady) promoteConnectedLink() else promoteCaffeineOnly()
            }
        } else {
            runCatching {
                if (caffeineWakeLock?.isHeld == true) caffeineWakeLock?.release()
            }
            caffeineWakeLock = null
            caffeineFlow.value = false
            _telemetry.update { it.copy(caffeineActive = false) }
            if (fromTileOrCommand && !_telemetry.value.isMirroring) {
                val linkReady = sessionRef?.snapshot?.value?.state == com.mirrorlink.clean.transport.ConnectionState.READY
                if (!linkReady) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    promoteConnectedLink()
                }
            }
        }
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(
                this,
                android.content.ComponentName(this, CaffeineTileService::class.java),
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MirrorLinkClean::CastWakeLock").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L) // 12h max safety timeout
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenStateReceiver) }
        setCaffeineActive(false, fromTileOrCommand = false)
        stopMirroring(stopLinkService = true)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Mirror Mate Casting",
                NotificationManager.IMPORTANCE_LOW,
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val idrIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, MirrorForegroundService::class.java).setAction(ACTION_FORCE_IDR),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder
            .setContentTitle("Mirror Mate Active")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(Notification.Action.Builder(null, "Force IDR", idrIntent).build())
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "mirrorlink_cast"
        const val NOTIF_ID = 7001
        const val ACTION_STOP = "com.mirrorlink.clean.mirror.STOP"
        const val ACTION_FORCE_IDR = "com.mirrorlink.clean.mirror.FORCE_IDR"
        const val ACTION_KEEP_LINK = "com.mirrorlink.clean.mirror.KEEP_LINK"
        const val ACTION_TOGGLE_CAFFEINE = "com.mirrorlink.clean.mirror.TOGGLE_CAFFEINE"
        const val ACTION_SET_CAFFEINE = "com.mirrorlink.clean.mirror.SET_CAFFEINE"
        const val EXTRA_CAFFEINE_ENABLED = "caffeine_enabled"

        val caffeineFlow = MutableStateFlow(false)
    }
}
