package com.mirrorlink.clean.transport

import com.mirrorlink.clean.protocol.DecodedWireUnit
import com.mirrorlink.clean.protocol.FrameCodec
import com.mirrorlink.clean.protocol.ProtocolMessageFactory
import com.mirrorlink.clean.protocol.ProtocolSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Synthetic runtime simulator for UI/pipeline validation (NEVER wire truth).
 * - Emits 00 00 00 00 every pingIntervalMs until SYNC is received.
 * - Replies "handle_dev_info_req,but app not sync yet!" if APP_/FACT queried pre-sync.
 * - Responds to SYNC + devInfo with synthetic vid_ver=1, pid_ver=1025, firm_ver=1.392.14012.
 * - Emits synthetic LOG_ (message_trans_log) entries and simulates FILE OTA chunk pull.
 */
class MockLd36Transport(
    private val spec: ProtocolSpec,
    private val pingIntervalMs: Long = 1000L,
    var simulatePowerBrownoutJitter: Boolean = false,
    var simulateLiveChallenge: Boolean = true,
) : MirrorTransport {

    override val kind: TransportKind = TransportKind.MOCK
    override val endpointLabel: String = "synthetic://ld36-am8251"

    private val codec = FrameCodec(spec)
    private val factory = ProtocolMessageFactory(spec)
    private val parser = codec.createStreamParser()

    private val openFlag = AtomicBoolean(false)
    private val syncedFlag = AtomicBoolean(false)
    private val sessionAddedFlag = AtomicBoolean(false)
    override val isOpen: Boolean get() = openFlag.get()

    @Volatile var remoteSsid: Int = 0
        private set
    @Volatile var localSsid: Int = 0xBEEF
        private set
    @Volatile var liveAcceptedCount: Int = 0
        private set
    @Volatile var liveRejectedKills: Int = 0
        private set
    @Volatile var mirrBeforeSyncDrops: Int = 0
        private set

    private var pingMissCount: Int = 0
    private val rxQueue = LinkedBlockingQueue<ByteArray>(512)
    private var scope: CoroutineScope? = null
    private var pingJob: Job? = null
    private var remainder: ByteArray = ByteArray(0)

    override suspend fun open() {
        if (openFlag.get()) return
        openFlag.set(true)
        syncedFlag.set(false)
        sessionAddedFlag.set(false)
        pingMissCount = 0
        liveAcceptedCount = 0
        liveRejectedKills = 0
        mirrBeforeSyncDrops = 0
        rxQueue.clear()
        remainder = ByteArray(0)
        parser.reset()

        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        pingJob = s.launch {
            var count = 0
            // Emit initial 3 keepalive pings like observed hardware capture, then 1.00s cadence
            repeat(3) {
                if (!openFlag.get() || syncedFlag.get()) return@launch
                rxQueue.offer(codec.encodeKeepalive())
                delay(8L)
            }
            while (openFlag.get() && !syncedFlag.get()) {
                val jitter = if (simulatePowerBrownoutJitter && count % 3 == 2) 480L else 0L
                delay(pingIntervalMs + jitter)
                if (openFlag.get() && !syncedFlag.get()) {
                    rxQueue.offer(codec.encodeKeepalive())
                    count++
                }
            }
        }
    }

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!openFlag.get()) throw IOException("Mock transport closed")
        while (openFlag.get()) {
            val active = if (remainder.isNotEmpty()) {
                remainder.also { remainder = ByteArray(0) }
            } else {
                rxQueue.poll(200, TimeUnit.MILLISECONDS)
            }
            if (active != null) {
                val copyLen = minOf(length, active.size)
                System.arraycopy(active, 0, buffer, offset, copyLen)
                if (copyLen < active.size) {
                    remainder = active.copyOfRange(copyLen, active.size)
                }
                return copyLen
            }
        }
        throw IOException("Mock transport closed")
    }

    override suspend fun write(bytes: ByteArray) {
        if (!openFlag.get()) throw IOException("Mock transport closed")
        val frames = parser.feed(bytes)
        for (unit in frames) {
            when (unit) {
                is DecodedWireUnit.KeepalivePing -> {
                    if (sessionAddedFlag.compareAndSet(false, true)) {
                        rxQueue.offer(factory.buildSyncFrame())
                    } else if (simulateLiveChallenge && syncedFlag.get()) {
                        pingMissCount++
                        if (pingMissCount == 2 || pingMissCount == 4) {
                            // Emit AM8251 LIVE ping using s_local_ssid (pkt[10..11] = localSsid != remoteSsid!)
                            rxQueue.offer(
                                codec.encodeFrame(
                                    fourCc = "LIVE",
                                    seqFlags = (localSsid shl 16) or 0x1234,
                                    subtype = 0,
                                    payload = ByteArray(4),
                                    applyCipher = false,
                                )
                            )
                        } else if (pingMissCount >= 5) {
                            // ping failure, resync -> aoa_remove_session()
                            syncedFlag.set(false)
                            sessionAddedFlag.set(false)
                            pingMissCount = 0
                        }
                    }
                }
                is DecodedWireUnit.MessageFrame -> {
                    if (sessionAddedFlag.get()) {
                        handleInboundFromApp(unit)
                    }
                }
            }
        }
    }

    private fun handleInboundFromApp(frame: DecodedWireUnit.MessageFrame) {
        if (!syncedFlag.get() && frame.fourCc == "MIRR") {
            mirrBeforeSyncDrops++
            return
        }
        pingMissCount = 0
        when (frame.fourCc) {
            "LIVE" -> {
                val rxRemoteSsid = (frame.seqFlags ushr 16) and 0xFFFF
                if (rxRemoteSsid != remoteSsid) {
                    liveRejectedKills++
                    syncedFlag.set(false)
                    sessionAddedFlag.set(false)
                    rxQueue.offer(codec.encodeFrame("LOG_", 0, 0, "aoa_remove_session: LIVE ssid mismatch!".toByteArray()))
                } else {
                    liveAcceptedCount++
                }
            }
            "SYNC" -> {
                remoteSsid = (frame.seqFlags ushr 16) and 0xFFFF
                syncedFlag.set(true)
                rxQueue.offer(factory.buildAppSyncPacket(isRsp = false))
                rxQueue.offer(
                    codec.encodeFrame(
                        "LOG_",
                        0,
                        0,
                        "switch aoa success. | v14012 at 2023.12.16-11:18:28 by onebit".toByteArray(),
                    )
                )
            }
            "APP_" -> {
                if (frame.payload.size >= 6) {
                    val flagsType = frame.payload[5].toInt() and 0xFF
                    val typeId = flagsType and 0x7F
                    val isRsp = (flagsType and 0x80) != 0
                    when (typeId) {
                        1 -> {
                            syncedFlag.set(true)
                            if (!isRsp) {
                                rxQueue.offer(factory.buildAppSyncPacket(isRsp = true))
                            }
                        }
                        36 -> {
                            if (!syncedFlag.get()) {
                                rxQueue.offer(
                                    codec.encodeFrame(
                                        "APP_",
                                        frame.seqFlags,
                                        0xFF,
                                        "handle_dev_info_req,but app not sync yet!".toByteArray(),
                                    )
                                )
                            } else {
                                val tlv = ProtocolMessageFactory.encodeDevInfoTlvForTest(
                                    firmwareVersion = "1.392.14012",
                                    vid = 1,
                                    pid = 1025,
                                )
                                rxQueue.offer(factory.buildAppPacket(typeId = 36, isRsp = true, innerPayload = tlv))
                            }
                        }
                        else -> {
                            val txt = String(frame.payload.copyOfRange(6, frame.payload.size), Charsets.UTF_8)
                            rxQueue.offer(codec.encodeFrame("LOG_", 0, 0, "handle_app_message type=$typeId: $txt".toByteArray()))
                        }
                    }
                } else {
                    val body = String(frame.payload, Charsets.UTF_8)
                    if (!syncedFlag.get()) {
                        rxQueue.offer(
                            codec.encodeFrame(
                                "APP_",
                                frame.seqFlags,
                                0xFF,
                                "handle_dev_info_req,but app not sync yet!".toByteArray(),
                            )
                        )
                    } else {
                        rxQueue.offer(codec.encodeFrame("LOG_", 0, 0, "handle_app_message ok: $body".toByteArray()))
                    }
                }
            }
            "FACT" -> {
                if (!syncedFlag.get()) {
                    rxQueue.offer(
                        codec.encodeFrame(
                            "FACT",
                            frame.seqFlags,
                            0xFF,
                            "handle_dev_info_req,but app not sync yet!".toByteArray(),
                        )
                    )
                } else {
                    val infoJson =
                        """{"vid":1,"pid":1025,"firm_ver":"1.392.14012","ota_vendor":"onebit","deviceid":"1234567899","app_model":"sagetech.onebit.onlymirror"}"""
                    rxQueue.offer(codec.encodeFrame("FACT", frame.seqFlags, 1, infoJson.toByteArray()))
                }
            }
            "MIRR" -> {
                if (frame.payload.size >= 4) {
                    val subTag = String(
                        byteArrayOf(frame.payload[3], frame.payload[2], frame.payload[1], frame.payload[0]),
                        Charsets.US_ASCII,
                    )
                    when (subTag) {
                        "STAR" -> {
                            rxQueue.offer(
                                codec.encodeFrame("LOG_", 0, 0, "media_video_init ok (${frame.payload.size}B)".toByteArray())
                            )
                        }
                        "VDAT" -> {
                            val h264Size = if (frame.payload.size >= 16) frame.payload.size - 16 else 0
                            rxQueue.offer(
                                codec.encodeFrame("LOG_", 0, 0, "media_video_feed ${h264Size}B".toByteArray())
                            )
                        }
                    }
                }
            }
            "STAR" -> {
                rxQueue.offer(
                    codec.encodeFrame("LOG_", 0, 0, "media_init: ${String(frame.payload)}".toByteArray())
                )
            }
            "FILE" -> {
                val text = String(frame.payload, Charsets.UTF_8)
                if (text.startsWith("request-ota") && !text.startsWith("request-ota-data")) {
                    rxQueue.offer(
                        factory.buildOtaPacket("notifyStarted", "{\"status\":\"started\"}".toByteArray())
                    )
                }
            }
        }
    }

    fun injectMockLivePing() {
        rxQueue.offer(
            codec.encodeFrame(
                fourCc = "LIVE",
                seqFlags = (localSsid shl 16) or 0x5678,
                subtype = 0,
                payload = ByteArray(4),
                applyCipher = false,
            )
        )
    }

    fun injectMockDongleResync() {
        syncedFlag.set(false)
        sessionAddedFlag.set(true)
        rxQueue.offer(factory.buildSyncFrame())
    }

    fun injectMockOtaChunkPull(offset: Long, length: Int) {
        rxQueue.offer(
            factory.buildOtaPacket(
                "requestOtaData",
                """{"offset":$offset,"length":$length}""".toByteArray(),
            )
        )
    }

    fun injectMockOtaComplete(ok: Boolean = true) {
        rxQueue.offer(
            factory.buildOtaPacket(
                "notifyComplete",
                """{"status":"${if (ok) "complete" else "error"}"}""".toByteArray(),
            )
        )
    }

    override suspend fun close() {
        openFlag.set(false)
        syncedFlag.set(false)
        pingJob?.cancel()
        scope?.cancel()
        scope = null
        rxQueue.clear()
    }
}
