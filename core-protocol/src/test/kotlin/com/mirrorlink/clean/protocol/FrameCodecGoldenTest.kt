package com.mirrorlink.clean.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FrameCodecGoldenTest {

    private fun loadBundledProtocol(): ProtocolSpec {
        val candidates = listOf(
            File("src/main/assets/protocol.json"),
            File("core-protocol/src/main/assets/protocol.json"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate protocol.json from ${File(".").absolutePath}")
        return ProtocolLoader.parseAndValidate(file.readText()).getOrThrow()
    }

    @Test
    fun keepaliveGoldenRoundTrip() {
        val spec = loadBundledProtocol()
        val codec = FrameCodec(spec)
        val ping = codec.encodeKeepalive()
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), ping)
        val decoded = codec.decodeSingle(ping)
        assertTrue(decoded is DecodedWireUnit.KeepalivePing)
    }

    @Test
    fun messageSendGoldenHeaderLayoutMatchesLibmirror() {
        val spec = loadBundledProtocol()
        val codec = FrameCodec(spec)
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val raw = codec.encodeFrame(
            fourCc = "LIVE",
            seqFlags = 0x00010000,
            subtype = 0,
            payload = payload,
            applyCipher = false,
        )
        // Golden bytes (MIPS32 Little-Endian swl/swr): total_len=20 (14 00 00 00), FourCC="LIVE" ('E''V''I''L' = 45 56 49 4C), seqFlags=0x00010000 (00 00 01 00), subtype=0, payload
        val expected = byteArrayOf(
            0x14, 0x00, 0x00, 0x00,
            0x45, 0x56, 0x49, 0x4C,
            0x00, 0x00, 0x01, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x01, 0x02, 0x03, 0x04,
        )
        assertArrayEquals(expected, raw)
        val frame = codec.decodeSingle(raw) as DecodedWireUnit.MessageFrame
        assertEquals(20, frame.totalLen)
        assertEquals("LIVE", frame.fourCc)
        assertEquals(0x00010000, frame.seqFlags)
        assertEquals(0, frame.subtype)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun fragmentedAndCoalescedStreamRoundTripAllOpcodes() {
        val spec = loadBundledProtocol()
        val codec = FrameCodec(spec)
        val factory = ProtocolMessageFactory(spec)

        val frames = listOf(
            codec.encodeKeepalive(),
            factory.buildSyncFrame(),
            factory.buildDevInfoRequest(factory = false),
            factory.buildDevInfoRequest(factory = true),
            factory.buildVideoInit(1280, 720, 4_000_000, 30),
            factory.buildVideoData(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte()), isKeyFrame = true),
            factory.buildControlCommand("setResolution", mapOf("resId" to "0")),
            factory.buildRawFramed("LOG_", 0, "switch aoa success.".toByteArray()),
            factory.buildOtaPacket("requestOta", "{\"ver\":\"1.392.14012\"}".toByteArray()),
        )
        val concatenated = frames.fold(ByteArray(0)) { acc, b -> acc + b }

        // Feed in awkward 3-byte chunks to verify streaming reassembly
        val parser = codec.createStreamParser()
        val parsed = mutableListOf<DecodedWireUnit>()
        var idx = 0
        while (idx < concatenated.size) {
            val end = minOf(idx + 3, concatenated.size)
            parsed += parser.feed(concatenated, idx, end - idx)
            idx = end
        }
        assertEquals(frames.size, parsed.size)
        assertTrue(parsed[0] is DecodedWireUnit.KeepalivePing)
        assertEquals("SYNC", (parsed[1] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("APP_", (parsed[2] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("FACT", (parsed[3] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("MIRR", (parsed[4] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("MIRR", (parsed[5] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("APP_", (parsed[6] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("LOG_", (parsed[7] as DecodedWireUnit.MessageFrame).fourCc)
        assertEquals("FILE", (parsed[8] as DecodedWireUnit.MessageFrame).fourCc)
    }

    @Test
    fun polarCipherAesAndArc4RoundTrip() {
        val base = loadBundledProtocol()
        val aesSpec = base.copy(
            cipher = CipherSpec(
                algorithm = "AES_CBC",
                keyHex = "00112233445566778899AABBCCDDEEFF",
                ivHex = "102030405060708090A0B0C0D0E0F000",
                applyToOpcodes = listOf("CUST"),
            )
        )
        val aesCodec = FrameCodec(aesSpec)
        val secret = "{\"cmd\":\"custom_test\",\"val\":42}".toByteArray()
        val wire = aesCodec.encodeFrame("CUST", 0x00020000, 7, secret)
        val decoded = aesCodec.decodeSingle(wire) as DecodedWireUnit.MessageFrame
        val decrypted = aesCodec.tryDecryptPayload(decoded)
        assertNotNull(decrypted)
        assertEquals("{\"cmd\":\"custom_test\",\"val\":42}", String(decrypted!!))

        val rc4Cipher = PolarCipher(
            CipherSpec(
                algorithm = "ARC4",
                keyHex = "AABBCCDDEEFF00112233445566778899",
                applyToOpcodes = listOf("FILE"),
            )
        )
        val enc = rc4Cipher.encrypt("FILE", "request-ota-data".toByteArray())
        val dec = rc4Cipher.decrypt("FILE", enc).getOrThrow()
        assertEquals("request-ota-data", String(dec))
    }

    @Test
    fun realEtcOtaBinBase64InspectionDoesNotCrash() {
        // Sample directly extracted from DM01_1.392.14012.gz /etc/ota.bin
        val realToken =
            "VqMCY5TVNuw7erXriz2hR4pEKh8Pp3ukZFs+pnSSlbgFxfDzIq+hNG9IlgKtt2V4aXqiBP9j6wJ548dZ5OiscwrbKG0RjSqAAI\\/1hGObnneB\\/\\/SYEEnWg2KJ3ZlvmFk+"
        val result = OtaInfoDecoder.inspect(realToken)
        assertEquals(96, result.decodedLength)
    }

    @Test
    fun deviceInfoDecimalAndHexParsing() {
        val jsonInfo = ProtocolMessageFactory.parseDeviceInfoText(
            """{"vid":1,"pid":1025,"firm_ver":"1.392.14012","ota_vendor":"onebit","deviceid":"1234567899"}""",
            "AABB",
        )!!
        assertEquals("1:1025", jsonInfo.normalizedVidPidKey())
        assertEquals("0x0001:0x0401", jsonInfo.hexVidPidKey())

        val hexConf = ProtocolMessageFactory.parseDeviceInfoText(
            "vid_ver=0x0001\npid_ver=0x0401\nfirm_ver=1.392.14012\n",
            "CCDD",
        )!!
        assertEquals("1:1025", hexConf.normalizedVidPidKey())
    }

    @Test
    fun realLibmirrorSync25BAndDevInfoTlvRoundTrip() {
        val spec = loadBundledProtocol()
        val codec = FrameCodec(spec)
        val factory = ProtocolMessageFactory(spec)

        val syncPkt = factory.buildSyncFrame()
        assertEquals(25, syncPkt.size)
        val syncFrame = codec.decodeSingle(syncPkt) as DecodedWireUnit.MessageFrame
        assertEquals("SYNC", syncFrame.fourCc)
        assertEquals(1, syncFrame.seqFlags)

        val tlvBytes = ProtocolMessageFactory.encodeDevInfoTlvForTest("1.392.14012", 1, 1025)
        val appRsp = factory.buildAppPacket(typeId = 36, isRsp = true, innerPayload = tlvBytes)
        val decoded = codec.decodeSingle(appRsp)
        val interpreted = factory.interpret(decoded) as ProtocolMessage.DevInfoMessage
        assertEquals(1, interpreted.info.vidVer)
        assertEquals(1025, interpreted.info.pidVer)
        assertEquals("1.392.14012", interpreted.info.firmwareVersion)
    }

    @Test
    fun mirrStarAndVdatMatchLibmirrorOffsets() {
        val spec = loadBundledProtocol()
        val codec = FrameCodec(spec)
        val factory = ProtocolMessageFactory(spec)

        val starPkt = factory.buildVideoInit(width = 1280, height = 720, bitrateBps = 4_000_000, fps = 30)
        assertEquals(40, starPkt.size)
        val starBuf = java.nio.ByteBuffer.wrap(starPkt).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(40, starBuf.getInt(0))
        assertEquals(0x4D495252, starBuf.getInt(4)) // "MIRR" LE
        assertEquals(0x53544152, starBuf.getInt(16)) // "STAR" LE
        assertEquals(1280, starBuf.getShort(20).toInt() and 0xFFFF)
        assertEquals(720, starBuf.getShort(22).toInt() and 0xFFFF)
        assertEquals(4_000_000, starBuf.getInt(24))
        assertEquals(1280, starBuf.getShort(28).toInt() and 0xFFFF)
        assertEquals(720, starBuf.getShort(30).toInt() and 0xFFFF)
        assertEquals(30, starBuf.getInt(36))

        val nal = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())
        val vdatPkt = factory.buildVideoData(nal, isKeyFrame = true, rotationDegrees = 90)
        assertEquals(32 + nal.size, vdatPkt.size)
        val vdatBuf = java.nio.ByteBuffer.wrap(vdatPkt).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(32 + nal.size, vdatBuf.getInt(0))
        assertEquals(0x4D495252, vdatBuf.getInt(4)) // "MIRR" LE
        assertEquals(0x56444154, vdatBuf.getInt(16)) // "VDAT" LE
        assertEquals(1, vdatBuf.getInt(20)) // keyframe flag
        assertEquals(90, vdatBuf.getInt(24)) // rotation
        assertEquals(nal.size, vdatBuf.getInt(28)) // H.264 len
        assertArrayEquals(nal, vdatPkt.copyOfRange(32, vdatPkt.size))
        val msg = factory.interpret(codec.decodeSingle(vdatPkt)) as ProtocolMessage.VideoPacket
        assertEquals(nal.size, msg.sizeBytes)

        // Binary U8 / U8_PAIR controls: type 14 (res=2), type 42 (mode=2, qua=1)
        val resFrame = codec.decodeSingle(factory.buildControlCommand("setResolution", mapOf("resId" to "2"))) as DecodedWireUnit.MessageFrame
        assertEquals(0x0E, resFrame.payload[5].toInt() and 0x7F)
        assertEquals(2, resFrame.payload[6].toInt() and 0xFF)
        val modeFrame = codec.decodeSingle(factory.buildControlCommand("setMirrorMode", mapOf("mode" to "2", "qua" to "1"))) as DecodedWireUnit.MessageFrame
        assertEquals(42, modeFrame.payload[5].toInt() and 0x7F)
        assertEquals(2, modeFrame.payload[6].toInt() and 0xFF)
        assertEquals(1, modeFrame.payload[7].toInt() and 0xFF)

        // 32B header + 480B NAL = 512B exact USB multiple -> padded to 513B while inner [28..31] stays 480
        val nal480 = ByteArray(480) { 0x65 }.apply { this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1 }
        val paddedPkt = factory.buildVideoData(nal480, isKeyFrame = true, rotationDegrees = 0)
        assertEquals(513, paddedPkt.size)
        val paddedBuf = java.nio.ByteBuffer.wrap(paddedPkt).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(513, paddedBuf.getInt(0))
        assertEquals(480, paddedBuf.getInt(28))
    }
}
