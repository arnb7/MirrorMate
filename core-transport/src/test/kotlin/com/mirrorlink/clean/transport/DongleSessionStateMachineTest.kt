package com.mirrorlink.clean.transport

import com.mirrorlink.clean.protocol.FrameCodec
import com.mirrorlink.clean.protocol.ProtocolLoader
import com.mirrorlink.clean.protocol.ProtocolSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class DongleSessionStateMachineTest {

    private fun loadProtocol(): ProtocolSpec {
        val candidates = listOf(
            File("../core-protocol/src/main/assets/protocol.json"),
            File("core-protocol/src/main/assets/protocol.json"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Cannot find protocol.json")
        return ProtocolLoader.parseAndValidate(file.readText()).getOrThrow()
    }

    @Test
    fun blocksDevInfoBeforeSyncAndPopulatesFingerprintAfterSync() = runBlocking {
        val spec = loadProtocol()
        val mock = MockLd36Transport(spec, pingIntervalMs = 150L)
        val session = DongleSession(
            protocolSpec = spec,
            autoHandshakeOnFirstPing = false,
        )

        session.attach(mock)
        // Wait for initial keepalive pings (00 00 00 00)
        delay(200L)
        assertEquals(ConnectionState.PING_DETECTED, session.snapshot.value.state)
        assertTrue(session.snapshot.value.keepalive.pingCount >= 1)

        // Pre-sync guard MUST reject dev_info_req before SYNC ACK
        val preSyncResult = session.queryDeviceInfo()
        assertTrue(preSyncResult.isFailure)

        // Now perform SYNC handshake -> READY -> auto dev_info query -> populated <= 3s
        assertTrue(session.sendSyncHandshake())
        val devInfo = session.awaitReady(timeoutMs = 2000L)
        assertNotNull(devInfo)
        assertEquals(1, devInfo!!.vidVer)
        assertEquals(1025, devInfo.pidVer)
        assertEquals("1.392.14012", devInfo.firmwareVersion)
        assertTrue(session.snapshot.value.keepalive.suppressedAfterSync)

        session.detach()
    }

    @Test
    fun detectsAppNotSyncYetErrorIfRawDevInfoInjectedEarly() = runBlocking {
        val spec = loadProtocol()
        val mock = MockLd36Transport(spec, pingIntervalMs = 200L)
        val session = DongleSession(
            protocolSpec = spec,
            autoHandshakeOnFirstPing = false,
        )
        session.attach(mock)
        delay(100L)

        // Trigger usb_recv_thread 4-byte session bootstrap before SYNC ACK, then inject early APP_ devinfo
        assertTrue(session.sendRawBytesUnchecked(FrameCodec(spec).encodeKeepalive(), "bootstrap_4b_ping"))
        delay(50L)
        val earlyFrame = session.getMessageFactory().buildDevInfoRequest(factory = false)
        assertTrue(session.sendRawBytesUnchecked(earlyFrame, "early_devinfo"))
        delay(200L)
        assertEquals(ConnectionState.ERROR, session.snapshot.value.state)
        assertTrue(session.snapshot.value.lastError?.contains("not sync yet", ignoreCase = true) == true)

        session.detach()
    }

    @Test
    fun detectsPowerBrownoutJitterAndTimeout() = runBlocking {
        val spec = loadProtocol().let {
            it.copy(
                framing = it.framing.copy(
                    keepaliveExpectedIntervalMs = 100L,
                    keepaliveJitterWarnMs = 40L,
                    keepaliveTimeoutMs = 450L,
                )
            )
        }
        val fakeClock = AtomicLong(1000L)
        val transport = object : MirrorTransport {
            override val kind = TransportKind.MOCK
            override val endpointLabel = "fake://jitter"
            override var isOpen = false
            private var step = 0
            override suspend fun open() { isOpen = true }
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val ping = FrameCodec(spec).encodeKeepalive()
                when (step++) {
                    0 -> { delay(40L); fakeClock.addAndGet(100L) }
                    1 -> { delay(40L); fakeClock.addAndGet(220L) } // 120ms jitter > 40ms threshold
                    else -> delay(2000L)
                }
                System.arraycopy(ping, 0, buffer, offset, ping.size)
                return ping.size
            }
            override suspend fun write(bytes: ByteArray) = Unit
            override suspend fun close() { isOpen = false }
        }

        val session = DongleSession(
            protocolSpec = spec,
            clockMs = { fakeClock.get() },
            autoHandshakeOnFirstPing = false,
        )
        session.attach(transport)
        delay(250L)
        assertTrue(session.snapshot.value.keepalive.brownoutWarning)
        // Advance clock past keepaliveTimeoutMs
        fakeClock.addAndGet(600L)
        delay(600L)
        assertTrue(session.snapshot.value.keepalive.timedOut)
        session.detach()
    }

    @Test
    fun livePingPreservesSessionAndAllowsMirrVideo() = runBlocking {
        val spec = loadProtocol()
        val mock = MockLd36Transport(spec, pingIntervalMs = 150L, simulateLiveChallenge = true)
        val session = DongleSession(
            protocolSpec = spec,
            autoHandshakeOnFirstPing = true,
        )
        session.attach(mock)
        val devInfo = session.awaitReady(timeoutMs = 2500L)
        assertNotNull(devInfo)

        // Inject dongle LIVE challenge whose [10..11] is localSsid (0xBEEF != remoteSsid 0x0000)
        mock.injectMockLivePing()
        delay(200L)
        assertEquals(0, mock.liveRejectedKills)
        assertTrue(mock.liveAcceptedCount >= 1)

        // Now send MIRR[STAR] and MIRR[VDAT] — AM8251 session must still be synced
        val f = session.getMessageFactory()
        assertTrue(session.sendControlPacket(f.buildVideoInit(1280, 720, 4_000_000, 30), "MIRR", 0, "STAR"))
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte())
        assertTrue(session.sendVideoPacket(f.buildVideoData(idr, isKeyFrame = true), 0, true))
        delay(200L)
        assertEquals(0, mock.mirrBeforeSyncDrops)
        assertEquals(ConnectionState.READY, session.snapshot.value.state)

        session.detach()
    }

    @Test
    fun resyncsGracefullyWhenDongleReopensSessionAfterReady() = runBlocking {
        val spec = loadProtocol()
        val mock = MockLd36Transport(spec, pingIntervalMs = 150L, simulateLiveChallenge = true)
        val session = DongleSession(
            protocolSpec = spec,
            autoHandshakeOnFirstPing = true,
        )
        session.attach(mock)
        assertNotNull(session.awaitReady(timeoutMs = 2500L))

        // Simulate dongle resetting its AOA session and sending a fresh SYNC while app is already READY
        mock.injectMockDongleResync()
        delay(300L)

        val f = session.getMessageFactory()
        assertTrue(session.sendControlPacket(f.buildVideoInit(848, 480, 1_500_000, 24), "MIRR", 0, "STAR"))
        delay(200L)
        assertEquals(0, mock.mirrBeforeSyncDrops)

        session.detach()
    }
}
