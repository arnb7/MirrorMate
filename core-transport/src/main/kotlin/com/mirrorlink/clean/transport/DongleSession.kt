package com.mirrorlink.clean.transport

import com.mirrorlink.clean.protocol.DecodedWireUnit
import com.mirrorlink.clean.protocol.DeviceInfo
import com.mirrorlink.clean.protocol.FrameCodec
import com.mirrorlink.clean.protocol.HexUtils
import com.mirrorlink.clean.protocol.ProtocolMessage
import com.mirrorlink.clean.protocol.ProtocolMessageFactory
import com.mirrorlink.clean.protocol.ProtocolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

enum class ConnectionState {
    WAIT_ATTACH,
    PERMISSION_PENDING,
    OPEN,
    PING_DETECTED,
    SYNCING,
    READY,
    ERROR,
}

data class KeepaliveMetrics(
    val pingCount: Long = 0L,
    val lastPingTimestampMs: Long = 0L,
    val lastIntervalMs: Long = 0L,
    val jitterMs: Long = 0L,
    val brownoutWarning: Boolean = false,
    val timedOut: Boolean = false,
    val suppressedAfterSync: Boolean = false,
)

data class SessionSnapshot(
    val state: ConnectionState = ConnectionState.WAIT_ATTACH,
    val transportKind: TransportKind? = null,
    val endpointLabel: String = "",
    val deviceInfo: DeviceInfo? = null,
    val keepalive: KeepaliveMetrics = KeepaliveMetrics(),
    val lastError: String? = null,
    val devInfoStatusNote: String? = null,
    val lastWriteLatencyMs: Long = 0L,
    val droppedVideoFrames: Long = 0L,
)

/**
 * Single exclusive owner of the active MirrorTransport.
 * Owns one RX coroutine, a prioritized bounded TX queue (control/audio ahead of drop-oldest video),
 * non-blocking duplex SnifferTap, 1.00s ping watchdog, and pre-sync guard.
 */
class DongleSession(
    @Volatile private var protocolSpec: ProtocolSpec,
    val snifferTap: SnifferTap = SnifferTap(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val autoHandshakeOnFirstPing: Boolean = true,
) {
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _snapshot = MutableStateFlow(SessionSnapshot())
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val _dongleLogs = MutableSharedFlow<String>(
        replay = 32,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val dongleLogs: SharedFlow<String> = _dongleLogs.asSharedFlow()

    private val _otaEvents = MutableSharedFlow<ProtocolMessage.OtaMessage>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val otaEvents: SharedFlow<ProtocolMessage.OtaMessage> = _otaEvents.asSharedFlow()

    private val frameCounter = AtomicLong(1L)
    private val lastTxTimestampMs = AtomicLong(0L)
    private val lastVideoTxTimestampMs = AtomicLong(0L)
    private val syncSessionSeqFlags = 1

    @Volatile private var activeTransport: MirrorTransport? = null
    @Volatile private var codec = FrameCodec(protocolSpec)
    @Volatile private var factory = ProtocolMessageFactory(protocolSpec)
    @Volatile private var rxJob: Job? = null
    @Volatile private var txJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var resyncInProgress = false

    private val controlTxQueue = Channel<TxPacket>(capacity = 128)
    private val videoTxQueue = Channel<TxPacket>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private data class TxPacket(
        val bytes: ByteArray,
        val fourCc: String?,
        val subtype: Int?,
        val summary: String,
    )

    fun updateProtocolSpec(newSpec: ProtocolSpec) {
        protocolSpec = newSpec
        codec = FrameCodec(newSpec)
        factory = ProtocolMessageFactory(newSpec)
    }

    fun getProtocolSpec(): ProtocolSpec = protocolSpec

    fun getMessageFactory(): ProtocolMessageFactory = factory

    fun markPermissionPending(label: String) {
        _snapshot.update {
            it.copy(
                state = ConnectionState.PERMISSION_PENDING,
                endpointLabel = label,
                lastError = null,
            )
        }
    }

    fun markError(message: String) {
        _snapshot.update { it.copy(state = ConnectionState.ERROR, lastError = message) }
    }

    suspend fun attach(transport: MirrorTransport) {
        detach()
        activeTransport = transport
        resyncInProgress = false
        lastVideoTxTimestampMs.set(0L)
        _snapshot.value = SessionSnapshot(
            state = ConnectionState.OPEN,
            transportKind = transport.kind,
            endpointLabel = transport.endpointLabel,
        )
        runCatching {
            transport.open()
        }.onFailure { err ->
            _snapshot.update {
                it.copy(state = ConnectionState.ERROR, lastError = err.message ?: err.javaClass.simpleName)
            }
            activeTransport = null
            return
        }

        startTxLoop(transport)
        startRxLoop(transport)
        startWatchdogLoop()
    }

    suspend fun detach() {
        rxJob?.cancel()
        txJob?.cancel()
        watchdogJob?.cancel()
        rxJob = null
        txJob = null
        watchdogJob = null
        drainQueues()
        runCatching { activeTransport?.close() }
        activeTransport = null
        resyncInProgress = false
        lastVideoTxTimestampMs.set(0L)
        _snapshot.value = SessionSnapshot(state = ConnectionState.WAIT_ATTACH)
    }

    fun clearTxQueueOnAbort() {
        drainQueues()
    }

    fun clearVideoQueue() {
        while (videoTxQueue.tryReceive().isSuccess) { /* drained */ }
    }

    private fun drainQueues() {
        while (controlTxQueue.tryReceive().isSuccess) { /* drained */ }
        while (videoTxQueue.tryReceive().isSuccess) { /* drained */ }
    }

    private fun startTxLoop(transport: MirrorTransport) {
        txJob = sessionScope.launch {
            while (isActive && transport.isOpen) {
                val ctrlPkt = controlTxQueue.tryReceive().getOrNull()
                if (ctrlPkt != null) {
                    sendNow(transport, ctrlPkt)
                    // AM8251 message_processer (0x00fe20) processes only 1 packet per usbio_recv_sync() read and
                    // sgfree()s trailing bytes; wait 20ms so control/STAR/SYNC/LIVE URBs never coalesce with next write.
                    delay(20L)
                    continue
                }
                val vidPkt = videoTxQueue.tryReceive().getOrNull()
                if (vidPkt != null) {
                    sendNow(transport, vidPkt)
                    // Keep short CSD (SPS/PPS) packet separated from IDR URB on AM8251 usbio_recv_sync().
                    val gapMs = if (vidPkt.bytes.size < 512) 12L else 3L
                    delay(gapMs)
                    continue
                }
                kotlinx.coroutines.selects.select<TxPacket> {
                    controlTxQueue.onReceive { it }
                    videoTxQueue.onReceive { it }
                }.let { pkt ->
                    sendNow(transport, pkt)
                    val gapMs = when {
                        pkt.fourCc != protocolSpec.controls.videoDataOpcode -> 20L
                        pkt.bytes.size < 512 -> 12L
                        else -> 3L
                    }
                    delay(gapMs)
                }
            }
        }
    }

    private suspend fun sendNow(transport: MirrorTransport, pkt: TxPacket) {
        val t0 = clockMs()
        lastTxTimestampMs.set(t0)
        if (pkt.fourCc == protocolSpec.controls.videoDataOpcode) {
            lastVideoTxTimestampMs.set(t0)
        }
        runCatching {
            transport.write(pkt.bytes)
            val nowDone = clockMs()
            lastTxTimestampMs.set(nowDone)
            if (pkt.fourCc == protocolSpec.controls.videoDataOpcode) {
                lastVideoTxTimestampMs.set(nowDone)
            }
            val latency = (nowDone - t0).coerceAtLeast(0L)
            _snapshot.update { it.copy(lastWriteLatencyMs = latency) }
            snifferTap.tryEmit(
                SnifferTapEvent(
                    id = frameCounter.getAndIncrement(),
                    timestampMs = nowDone,
                    transport = transport.kind,
                    direction = SnifferDirection.TX,
                    rawBytes = pkt.bytes,
                    fourCc = pkt.fourCc,
                    subtype = pkt.subtype,
                    decodedSummary = pkt.summary,
                    isPing = pkt.bytes.size == 4 && pkt.bytes.all { it == 0.toByte() },
                )
            )
        }.onFailure { err ->
            if (err !is CancellationException) {
                _snapshot.update {
                    it.copy(state = ConnectionState.ERROR, lastError = "TX failed: ${err.message}")
                }
            }
        }
    }

    private fun startRxLoop(transport: MirrorTransport) {
        rxJob = sessionScope.launch {
            val parser = codec.createStreamParser()
            val buf = ByteArray(16384)
            while (isActive && transport.isOpen) {
                val n = try {
                    transport.read(buf, 0, buf.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _snapshot.update {
                        it.copy(state = ConnectionState.ERROR, lastError = e.message ?: "RX closed")
                    }
                    break
                }
                if (n <= 0) continue
                val units = parser.feed(buf, 0, n)
                for (unit in units) {
                    handleInboundUnit(transport, unit)
                }
            }
        }
    }

    private fun handleInboundUnit(transport: MirrorTransport, unit: DecodedWireUnit) {
        val now = clockMs()
        val msg = factory.interpret(unit)
        val fourCc = (unit as? DecodedWireUnit.MessageFrame)?.fourCc
        val subtype = (unit as? DecodedWireUnit.MessageFrame)?.subtype
        val decrypted = (unit as? DecodedWireUnit.MessageFrame)?.let { codec.tryDecryptPayload(it) }
        val direction = if (msg is ProtocolMessage.DongleLogMessage) {
            SnifferDirection.DONGLE_LOG
        } else {
            SnifferDirection.RX
        }

        snifferTap.tryEmit(
            SnifferTapEvent(
                id = frameCounter.getAndIncrement(),
                timestampMs = now,
                transport = transport.kind,
                direction = direction,
                rawBytes = unit.rawBytes,
                fourCc = fourCc,
                subtype = subtype,
                decodedSummary = msg.summary,
                decryptedBytes = decrypted,
                isPing = msg is ProtocolMessage.KeepalivePing,
            )
        )

        when (msg) {
            is ProtocolMessage.KeepalivePing -> {
                onPingReceived(now, msg.rawHex, msg.isLivePing)
            }
            is ProtocolMessage.SyncFrame -> {
                // Dongle's message_add_session() sends 25B SYNC after 4B 00000000 or session recovery!
                // Always reply with our 25B SYNC (keeping syncSessionSeqFlags aligned with s_remote_ssid @ 16898).
                if (_snapshot.value.state == ConnectionState.SYNCING || autoHandshakeOnFirstPing) {
                    val syncBytes = factory.buildSyncFrame(syncSessionSeqFlags)
                    controlTxQueue.trySend(
                        TxPacket(
                            bytes = syncBytes,
                            fourCc = protocolSpec.handshake.syncOpcode,
                            subtype = protocolSpec.handshake.syncSubtype,
                            summary = "SYNC Reply (${syncBytes.size}B)",
                        )
                    )
                    resyncInProgress = true
                    sessionScope.launch {
                        delay(80L)
                        if (resyncInProgress && activeTransport?.isOpen == true) {
                            val appSyncBytes = factory.buildAppSyncPacket(isRsp = false)
                            controlTxQueue.trySend(
                                TxPacket(
                                    bytes = appSyncBytes,
                                    fourCc = "APP_",
                                    subtype = protocolSpec.handshake.appSyncType,
                                    summary = "APP_ SYNC_REQ (0x01)",
                                )
                            )
                        }
                    }
                }
            }
            is ProtocolMessage.AppSyncPacket -> {
                resyncInProgress = false
                if (!msg.isRsp) {
                    val ackBytes = factory.buildAppSyncPacket(isRsp = true)
                    controlTxQueue.trySend(
                        TxPacket(
                            bytes = ackBytes,
                            fourCc = "APP_",
                            subtype = protocolSpec.handshake.appSyncType,
                            summary = "APP_ SYNC_RSP (0x81)",
                        )
                    )
                }
                onSyncCompleted()
            }
            is ProtocolMessage.NotSyncError -> {
                if (autoHandshakeOnFirstPing && activeTransport?.isOpen == true) {
                    _snapshot.update { it.copy(lastError = "Re-syncing after: ${msg.rawText}") }
                    sendSyncHandshake()
                } else {
                    _snapshot.update {
                        it.copy(
                            state = ConnectionState.ERROR,
                            lastError = "Protocol order violation: ${msg.rawText}",
                        )
                    }
                }
            }
            is ProtocolMessage.DevInfoMessage -> {
                _snapshot.update {
                    it.copy(
                        state = ConnectionState.READY,
                        deviceInfo = msg.info,
                        lastError = null,
                        devInfoStatusNote = "DEV_INFO RX: fw=${msg.info.firmwareVersion} vid=${msg.info.vidVer} pid=${msg.info.pidVer} id=${msg.info.deviceId}",
                    )
                }
            }
            is ProtocolMessage.AppControlMessage -> {
                if (msg.typeId == protocolSpec.handshake.devInfoSubtype || fourCc == protocolSpec.handshake.factoryDevInfoOpcode) {
                    _snapshot.update {
                        it.copy(devInfoStatusNote = "${fourCc ?: "APP_"}[${msg.typeId}] RX: ${msg.text.take(120)}")
                    }
                }
            }
            is ProtocolMessage.DongleLogMessage -> {
                _dongleLogs.tryEmit(msg.line)
            }
            is ProtocolMessage.OtaMessage -> {
                _otaEvents.tryEmit(msg)
            }
            else -> Unit
        }
    }

    private fun onSyncCompleted() {
        val alreadyReady = _snapshot.value.state == ConnectionState.READY && _snapshot.value.deviceInfo != null
        _snapshot.update {
            it.copy(
                state = ConnectionState.READY,
                keepalive = it.keepalive.copy(suppressedAfterSync = true, timedOut = false),
                lastError = null,
            )
        }
        if (!alreadyReady) {
            queryDeviceInfoInternal(forceBypassPreSync = false)
        }
    }

    private fun onPingReceived(nowMs: Long, rawHex: String, isLivePing: Boolean) {
        var shouldTriggerSync = false
        val is4BytePing = !isLivePing && rawHex.replace(" ", "") == "00000000"
        _snapshot.update { snap ->
            val prev = snap.keepalive
            val interval = if (prev.lastPingTimestampMs > 0L) nowMs - prev.lastPingTimestampMs else 0L
            val expected = protocolSpec.framing.keepaliveExpectedIntervalMs
            val isPreSync = snap.state != ConnectionState.READY
            val jitter = if (isPreSync && interval > 200L) kotlin.math.abs(interval - expected) else 0L
            val warn = isPreSync && jitter > protocolSpec.framing.keepaliveJitterWarnMs
            val nextState = when (snap.state) {
                ConnectionState.OPEN, ConnectionState.WAIT_ATTACH, ConnectionState.PERMISSION_PENDING -> {
                    shouldTriggerSync = autoHandshakeOnFirstPing
                    ConnectionState.PING_DETECTED
                }
                else -> snap.state
            }
            snap.copy(
                state = nextState,
                keepalive = prev.copy(
                    pingCount = prev.pingCount + 1,
                    lastPingTimestampMs = nowMs,
                    lastIntervalMs = interval,
                    jitterMs = jitter,
                    brownoutWarning = prev.brownoutWarning || warn,
                    timedOut = false,
                ),
            )
        }
        if (isLivePing) {
            // AM8251 message_processer (0x010214..0x010268) verifies pkt[10..11] == s_remote_ssid (saved from SYNC).
            // Never echo AM8251's raw LIVE packet (which contains s_local_ssid) or aoa_remove_session() fires!
            val liveReply = factory.buildLiveReply(syncSessionSeqFlags)
            controlTxQueue.trySend(
                TxPacket(
                    bytes = liveReply,
                    fourCc = "LIVE",
                    subtype = 0,
                    summary = "LIVE Reply (${liveReply.size}B, ssid-matched)",
                )
            )
        } else if (is4BytePing && !shouldTriggerSync && (_snapshot.value.state == ConnectionState.SYNCING || autoHandshakeOnFirstPing)) {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            val videoActiveRecently = !videoTxQueue.isEmpty ||
                (lastVideoTxTimestampMs.get() > 0L && (nowMs - lastVideoTxTimestampMs.get()) < 500L)
            if (!videoActiveRecently) {
                controlTxQueue.trySend(
                    TxPacket(
                        bytes = codec.encodeKeepalive(),
                        fourCc = null,
                        subtype = null,
                        summary = "PING ECHO (00000000)",
                    )
                )
            }
        }
        if (shouldTriggerSync) {
            sendSyncHandshake()
        }
    }

    private fun startWatchdogLoop() {
        watchdogJob = sessionScope.launch {
            while (isActive) {
                delay(500L)
                val now = clockMs()
                val snap = _snapshot.value
                val lastPing = snap.keepalive.lastPingTimestampMs
                if ((snap.state == ConnectionState.PING_DETECTED || snap.state == ConnectionState.SYNCING) && lastPing > 0L) {
                    val elapsed = now - lastPing
                    if (elapsed > protocolSpec.framing.keepaliveTimeoutMs) {
                        _snapshot.update {
                            it.copy(
                                keepalive = it.keepalive.copy(
                                    timedOut = true,
                                    brownoutWarning = true,
                                ),
                            )
                        }
                    }
                }
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                if (autoHandshakeOnFirstPing &&
                    activeTransport?.isOpen == true &&
                    (snap.state == ConnectionState.READY || snap.state == ConnectionState.SYNCING) &&
                    controlTxQueue.isEmpty &&
                    videoTxQueue.isEmpty
                ) {
                    val lastTx = lastTxTimestampMs.get()
                    if (lastTx > 0L && (now - lastTx) >= 1500L) {
                        controlTxQueue.trySend(
                            TxPacket(
                                bytes = codec.encodeKeepalive(),
                                fourCc = null,
                                subtype = null,
                                summary = "AOA Heartbeat (00000000)",
                            )
                        )
                    }
                }
            }
        }
    }

    fun sendSyncHandshake(): Boolean {
        if (activeTransport?.isOpen != true) return false
        _snapshot.update { it.copy(state = ConnectionState.SYNCING) }
        // Step 1 (libmirror.so 0x011b98): MUST send 4-byte 00 00 00 00 first so usb_recv_thread calls message_add_session()!
        val ok = controlTxQueue.trySend(
            TxPacket(
                bytes = codec.encodeKeepalive(),
                fourCc = null,
                subtype = null,
                summary = "AOA Session Init Ping (00000000)",
            )
        ).isSuccess
        // Step 2: After message_add_session() unlocks message_processer, send 25B SYNC in separate USB write if not sent yet
        sessionScope.launch {
            delay(150L)
            if (_snapshot.value.state == ConnectionState.SYNCING && activeTransport?.isOpen == true) {
                val syncBytes = factory.buildSyncFrame(syncSessionSeqFlags)
                controlTxQueue.trySend(
                    TxPacket(
                        bytes = syncBytes,
                        fourCc = protocolSpec.handshake.syncOpcode,
                        subtype = protocolSpec.handshake.syncSubtype,
                        summary = "SYNC Handshake (${syncBytes.size}B)",
                    )
                )
            }
            delay(250L)
            if (_snapshot.value.state == ConnectionState.SYNCING && activeTransport?.isOpen == true) {
                val appSyncBytes = factory.buildAppSyncPacket(isRsp = false)
                controlTxQueue.trySend(
                    TxPacket(
                        bytes = appSyncBytes,
                        fourCc = "APP_",
                        subtype = protocolSpec.handshake.appSyncType,
                        summary = "APP_ SYNC_REQ (0x01)",
                    )
                )
            }
        }
        return ok
    }

    /**
     * Enforces pre-sync guard: handle_dev_info_req is never sent before SYNC ACK.
     */
    fun queryDeviceInfo(factoryCmd: Boolean = false): Result<Unit> {
        val currentState = _snapshot.value.state
        if (currentState != ConnectionState.READY) {
            _snapshot.update {
                it.copy(devInfoStatusNote = "DevInfo blocked: link state is $currentState (wait for READY)")
            }
            return Result.failure(
                IllegalStateException("Blocked dev_info_req before SYNC ACK (state=$currentState)")
            )
        }
        val sentApp = queryDeviceInfoInternal(factoryCmd = factoryCmd, forceBypassPreSync = false)
        val sentFact = if (!factoryCmd) queryDeviceInfoInternal(factoryCmd = true, forceBypassPreSync = false) else false
        _snapshot.update {
            it.copy(
                devInfoStatusNote = if (sentApp || sentFact) {
                    "DevInfo query queued (APP_[${protocolSpec.handshake.devInfoSubtype}]=$sentApp, FACT=$sentFact)..."
                } else {
                    "DevInfo TX failed (queue full or transport closed)"
                }
            )
        }
        return if (sentApp || sentFact) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("TX queue full or transport closed"))
        }
    }

    private fun queryDeviceInfoInternal(
        factoryCmd: Boolean = false,
        forceBypassPreSync: Boolean,
    ): Boolean {
        if (!forceBypassPreSync && _snapshot.value.state != ConnectionState.READY) return false
        val bytes = factory.buildDevInfoRequest(factory = factoryCmd)
        val opcode = if (factoryCmd) protocolSpec.handshake.factoryDevInfoOpcode else protocolSpec.handshake.devInfoOpcode
        val subtype = if (factoryCmd) protocolSpec.handshake.factoryDevInfoSubtype else protocolSpec.handshake.devInfoSubtype
        return controlTxQueue.trySend(
            TxPacket(bytes, opcode, subtype, if (factoryCmd) "FACT dev_info_req" else "APP_ dev_info_req")
        ).isSuccess
    }

    fun sendControlPacket(bytes: ByteArray, fourCc: String?, subtype: Int?, summary: String): Boolean {
        if (activeTransport?.isOpen != true) return false
        return controlTxQueue.trySend(TxPacket(bytes, fourCc, subtype, summary)).isSuccess
    }

    fun sendVideoPacket(bytes: ByteArray, subtype: Int, isKeyFrame: Boolean): Boolean {
        if (activeTransport?.isOpen != true) return false
        val result = videoTxQueue.trySend(
            TxPacket(
                bytes = bytes,
                fourCc = protocolSpec.controls.videoDataOpcode,
                subtype = subtype,
                summary = if (isKeyFrame) "MIRR[VDAT] IDR (${bytes.size}B)" else "MIRR[VDAT] P (${bytes.size}B)",
            )
        )
        if (!result.isSuccess) {
            _snapshot.update { it.copy(droppedVideoFrames = it.droppedVideoFrames + 1) }
        }
        return result.isSuccess
    }

    fun sendAudioPacket(bytes: ByteArray, subtype: Int): Boolean {
        if (activeTransport?.isOpen != true) return false
        return controlTxQueue.trySend(
            TxPacket(
                bytes = bytes,
                fourCc = protocolSpec.controls.audioDataOpcode,
                subtype = subtype,
                summary = "AUDIO (${bytes.size}B)",
            )
        ).isSuccess
    }

    fun sendRawBytesUnchecked(bytes: ByteArray, summary: String = "RAW (${bytes.size}B)"): Boolean {
        if (activeTransport?.isOpen != true) return false
        return controlTxQueue.trySend(TxPacket(bytes, null, null, summary)).isSuccess
    }

    suspend fun awaitReady(timeoutMs: Long = 3000L): DeviceInfo? {
        return withTimeoutOrNull(timeoutMs) {
            while (snapshot.value.deviceInfo == null) {
                delay(50L)
            }
            snapshot.value.deviceInfo
        }
    }
}
