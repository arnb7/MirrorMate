package com.mirrorlink.clean.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

data class DeviceInfo(
    val vidVer: Int,
    val pidVer: Int,
    val firmwareVersion: String,
    val otaVendor: String,
    val deviceId: String,
    val appModel: String,
    val rawHex: String,
) {
    fun normalizedVidPidKey(): String = "$vidVer:$pidVer"
    fun hexVidPidKey(): String = "0x%04X:0x%04X".format(vidVer, pidVer)
}

sealed interface ProtocolMessage {
    val summary: String

    data class KeepalivePing(
        val rawHex: String,
        val isLivePing: Boolean = false,
    ) : ProtocolMessage {
        override val summary: String = if (isLivePing) "LIVE PING ($rawHex)" else "PING (00000000)"
    }

    data class SyncFrame(val isAck: Boolean, val payloadHex: String) : ProtocolMessage {
        override val summary: String = if (isAck) "SYNC ACK ($payloadHex)" else "SYNC REQ ($payloadHex)"
    }

    data class AppSyncPacket(val isRsp: Boolean, val payloadHex: String) : ProtocolMessage {
        override val summary: String = if (isRsp) "APP_ SYNC_RSP ($payloadHex)" else "APP_ SYNC_REQ ($payloadHex)"
    }

    data class NotSyncError(val rawText: String) : ProtocolMessage {
        override val summary: String = "ERROR: $rawText"
    }

    data class DevInfoMessage(val info: DeviceInfo) : ProtocolMessage {
        override val summary: String =
            "DEV_INFO vid=${info.vidVer} pid=${info.pidVer} fw=${info.firmwareVersion} id=${info.deviceId}"
    }

    data class DongleLogMessage(val line: String) : ProtocolMessage {
        override val summary: String = "DONGLE_LOG: $line"
    }

    data class OtaMessage(val verb: String, val payload: ByteArray, val subtype: Int) : ProtocolMessage {
        override val summary: String = "OTA[$subtype] $verb (${payload.size}B)"
        override fun equals(other: Any?): Boolean =
            other is OtaMessage && verb == other.verb && subtype == other.subtype && payload.contentEquals(other.payload)
        override fun hashCode(): Int = verb.hashCode() * 31 + subtype
    }

    data class VideoPacket(val sizeBytes: Int, val subtype: Int) : ProtocolMessage {
        override val summary: String = "VDAT[$subtype] ${sizeBytes}B"
    }

    data class AppControlMessage(val typeId: Int, val isRsp: Boolean, val text: String) : ProtocolMessage {
        override val summary: String = "APP_[type=$typeId rsp=$isRsp] $text"
    }

    data class GenericFrame(
        val fourCc: String,
        val subtype: Int,
        val seqFlags: Int,
        val payloadHex: String,
        val utf8Preview: String?,
    ) : ProtocolMessage {
        override val summary: String = "$fourCc[$subtype] (${payloadHex.length / 3 + 1}B)"
    }
}

class ProtocolMessageFactory(private val spec: ProtocolSpec) {
    private val codec = FrameCodec(spec)
    private val seqCounter = AtomicInteger(1)

    private fun nextSeqFlags(): Int = (seqCounter.getAndIncrement() and 0xFFFF) shl 16

    /**
     * Outer 25-byte SYNC packet verified in libmirror.so (0x00f938 + 0x0102ac).
     * [8..11] = LE32 seqFlags (AM8251 stores pkt[10..11] = seqFlags ushr 16 into s_remote_ssid @ 16898),
     * [12..15] = magic (0), [16..24] = 9B sync payload.
     */
    fun buildSyncFrame(syncSeqFlags: Int = 1): ByteArray {
        val payload = if (spec.handshake.syncPayloadJsonTemplate.isNotBlank()) {
            spec.handshake.syncPayloadJsonTemplate.toByteArray(Charsets.UTF_8)
        } else {
            HexUtils.decodeHex(spec.handshake.syncPayloadHex)
        }
        return codec.encodeFrame(
            fourCc = spec.handshake.syncOpcode,
            seqFlags = syncSeqFlags,
            subtype = spec.handshake.syncSubtype,
            payload = payload,
        )
    }

    /**
     * 20-byte LIVE keepalive reply verified in libmirror.so message_try_ping (0x00fb50..0x00fbe4)
     * and message_processer (0x010214..0x010268): pkt[10..11] MUST match saved s_remote_ssid (from SYNC),
     * otherwise AM8251 calls aoa_remove_session() -> mirror_stop()!
     */
    fun buildLiveReply(syncSeqFlags: Int = 1): ByteArray = codec.encodeFrame(
        fourCc = "LIVE",
        seqFlags = syncSeqFlags,
        subtype = 0,
        payload = ByteArray(4),
        applyCipher = false,
    )

    /**
     * Inner APP_ message framing verified in custom_send_message (0x019db0) & handle_app_message (0x01d434):
     *   [16..19] BE32 = innerLen (payload.size + 2)
     *   [20]     u8   = payload.size
     *   [21]     u8   = ((if (isRsp) 1 else 0) shl 7) or (typeId and 0x7F)
     *   [22..]        = payload
     */
    fun buildAppPacket(typeId: Int, isRsp: Boolean, innerPayload: ByteArray = ByteArray(0)): ByteArray {
        val innerLen = innerPayload.size + 2
        val body = ByteBuffer.allocate(6 + innerPayload.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(innerLen)
            put((innerPayload.size and 0xFF).toByte())
            val flagsType = ((if (isRsp) 1 else 0) shl 7) or (typeId and 0x7F)
            put((flagsType and 0xFF).toByte())
            put(innerPayload)
        }.array()
        return codec.encodeFrame(
            fourCc = "APP_",
            seqFlags = nextSeqFlags(),
            subtype = 0,
            payload = body,
        )
    }

    fun buildAppSyncPacket(isRsp: Boolean): ByteArray {
        val inner = HexUtils.decodeHex(spec.handshake.appSyncPayloadHex)
        return buildAppPacket(typeId = spec.handshake.appSyncType, isRsp = isRsp, innerPayload = inner)
    }

    fun buildDevInfoRequest(factory: Boolean = false): ByteArray {
        if (!factory && spec.handshake.devInfoOpcode == "APP_") {
            return buildAppPacket(
                typeId = spec.handshake.devInfoSubtype,
                isRsp = false,
                innerPayload = spec.handshake.devInfoPayloadTemplate.toByteArray(Charsets.UTF_8),
            )
        }
        val opcode = if (factory) spec.handshake.factoryDevInfoOpcode else spec.handshake.devInfoOpcode
        val subtype = if (factory) spec.handshake.factoryDevInfoSubtype else spec.handshake.devInfoSubtype
        val body = if (factory) spec.handshake.factoryDevInfoPayloadTemplate else spec.handshake.devInfoPayloadTemplate
        return codec.encodeFrame(
            fourCc = opcode,
            seqFlags = nextSeqFlags(),
            subtype = subtype,
            payload = body.toByteArray(Charsets.UTF_8),
        )
    }

    private fun fourCcToWireInt(fourCc: String): Int {
        val b = fourCc.toByteArray(Charsets.US_ASCII)
        require(b.size == 4) { "Sub-FourCC '$fourCc' must be 4 ASCII bytes" }
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    private fun wireIntToFourCc(v: Int): String = String(
        byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte(),
        ),
        Charsets.US_ASCII,
    )

    /**
     * Exact MIRR / STAR video init packet verified in libmirror.so mirror_process (0x012d98..0x013040):
     * Outer [0..15]: LE32 len=40, FourCC="MIRR", ssid, magic=0
     * Inner [16..39] (24B):
     *   [0..3]   LE32 "STAR" (0x53544152)
     *   [4..5]   LE16 videoWidth
     *   [6..7]   LE16 videoHeight
     *   [8..11]  LE32 bitrateBps
     *   [12..13] LE16 screenWidth (media_video_init w)
     *   [14..15] LE16 screenHeight (media_video_init h)
     *   [16..19] LE32 phoneType
     *   [20..23] LE32 videoFlags (fps)
     */
    fun buildVideoInit(
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int,
        screenWidth: Int = width,
        screenHeight: Int = height,
        phoneType: Int = 1,
        videoFlags: Int = fps,
    ): ByteArray {
        val body = ByteBuffer.allocate(24).order(codec.byteOrder).apply {
            putInt(fourCcToWireInt(spec.controls.videoInitSubFourCc))
            putShort(width.toShort())
            putShort(height.toShort())
            putInt(bitrateBps)
            putShort(screenWidth.toShort())
            putShort(screenHeight.toShort())
            putInt(phoneType)
            putInt(videoFlags)
        }.array()
        return codec.encodeFrame(
            fourCc = spec.controls.videoInitOpcode,
            seqFlags = nextSeqFlags(),
            subtype = spec.controls.videoInitSubtype,
            payload = body,
            applyCipher = false,
        )
    }

    fun buildAudioInit(sampleRate: Int, channels: Int): ByteArray {
        val body = spec.controls.audioInitTemplate
            .replace("{sampleRate}", sampleRate.toString())
            .replace("{channels}", channels.toString())
        val opcode = spec.controls.audioInitOpcode.takeIf { it.length == 4 } ?: "APP_"
        return codec.encodeFrame(
            fourCc = opcode,
            seqFlags = nextSeqFlags(),
            subtype = spec.controls.audioInitSubtype,
            payload = body.toByteArray(Charsets.UTF_8),
        )
    }

    /**
     * Exact MIRR / VDAT video frame packet verified in libmirror.so feed_async_task (0x013328..0x013468):
     * Outer [0..15]: LE32 len=32+annexB.size, FourCC="MIRR", ssid/flags, subtype=0
     * Inner [16..31] (16B header) + Annex-B H.264:
     *   [0..3]   LE32 "VDAT" (0x56444154)
     *   [4..7]   LE32 flags (1=keyframe, 0=delta)
     *   [8..11]  LE32 rotationDegrees (0/90/180/270 -> spi_set_phone_rotate)
     *   [12..15] LE32 annexBFrame.size (-> media_video_feed a2)
     *   [16..]   raw H.264 Annex-B NALUs (-> media_video_feed a1 = pkt + 32)
     */
    fun buildVideoData(
        annexBFrame: ByteArray,
        isKeyFrame: Boolean,
        rotationDegrees: Int = 0,
    ): ByteArray {
        val rawTotal = 32 + annexBFrame.size
        val needsUsbShortPacketPad = (rawTotal % 512) == 0
        val innerSize = 16 + annexBFrame.size + (if (needsUsbShortPacketPad) 1 else 0)
        val payload = ByteBuffer.allocate(innerSize).order(codec.byteOrder).apply {
            putInt(fourCcToWireInt(spec.controls.videoDataSubFourCc))
            putInt(if (isKeyFrame) 1 else 0)
            putInt(rotationDegrees)
            putInt(annexBFrame.size)
            put(annexBFrame)
            if (needsUsbShortPacketPad) put(0)
        }.array()
        val flags = nextSeqFlags() or (if (isKeyFrame) 1 else 0)
        return codec.encodeFrame(
            fourCc = spec.controls.videoDataOpcode,
            seqFlags = flags,
            subtype = spec.controls.videoDataSubtype,
            payload = payload,
            applyCipher = false,
        )
    }

    fun buildAudioData(pcmBytes: ByteArray, ptsUs: Long): ByteArray {
        val ptsPrefix = ByteArray(8 + pcmBytes.size)
        for (i in 0 until 8) {
            ptsPrefix[i] = ((ptsUs ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
        System.arraycopy(pcmBytes, 0, ptsPrefix, 8, pcmBytes.size)
        val opcode = spec.controls.audioDataOpcode.takeIf { it.length == 4 } ?: "APP_"
        return codec.encodeFrame(
            fourCc = opcode,
            seqFlags = nextSeqFlags(),
            subtype = spec.controls.audioDataSubtype,
            payload = ptsPrefix,
            applyCipher = false,
        )
    }

    fun buildControlCommand(templateKey: String, params: Map<String, String>): ByteArray {
        val tpl = spec.controls.templates[templateKey]
            ?: error("Missing control template '$templateKey' in protocol.json")
        var body = tpl.body
        params.forEach { (k, v) -> body = body.replace("{$k}", v) }
        val innerBytes = when (tpl.encoding) {
            "U8" -> byteArrayOf(((parseFlexibleInt(body) ?: 0) and 0xFF).toByte())
            "U8_PAIR" -> {
                val parts = body.split(',').map { ((parseFlexibleInt(it) ?: 0) and 0xFF).toByte() }
                byteArrayOf(parts.getOrElse(0) { 0 }, parts.getOrElse(1) { 0 })
            }
            else -> body.toByteArray(Charsets.UTF_8)
        }
        return if (spec.controls.controlOpcode == "APP_") {
            buildAppPacket(typeId = tpl.subtype, isRsp = false, innerPayload = innerBytes)
        } else {
            codec.encodeFrame(
                fourCc = spec.controls.controlOpcode,
                seqFlags = nextSeqFlags(),
                subtype = tpl.subtype,
                payload = innerBytes,
            )
        }
    }

    fun buildOtaPacket(verbKey: String, payload: ByteArray): ByteArray {
        val verb = spec.ota.verbs[verbKey] ?: verbKey
        val subtype = spec.ota.otaSubtypes[verbKey] ?: 0
        val headered = ("$verb\n").toByteArray(Charsets.UTF_8) + payload
        return codec.encodeFrame(
            fourCc = spec.ota.otaOpcode,
            seqFlags = nextSeqFlags(),
            subtype = subtype,
            payload = headered,
        )
    }

    fun buildRawFramed(fourCc: String, subtype: Int, payload: ByteArray): ByteArray =
        codec.encodeFrame(fourCc = fourCc, seqFlags = nextSeqFlags(), subtype = subtype, payload = payload)

    fun interpret(unit: DecodedWireUnit): ProtocolMessage = when (unit) {
        is DecodedWireUnit.KeepalivePing -> ProtocolMessage.KeepalivePing(HexUtils.encodeHex(unit.rawBytes))
        is DecodedWireUnit.MessageFrame -> interpretFrame(unit)
    }

    private fun interpretFrame(frame: DecodedWireUnit.MessageFrame): ProtocolMessage {
        val decrypted = codec.tryDecryptPayload(frame) ?: frame.payload
        val utf8 = decrypted.toUtf8IfText()
        if (utf8 != null && utf8.contains("not sync yet", ignoreCase = true)) {
            return ProtocolMessage.NotSyncError(utf8)
        }
        return when (frame.fourCc) {
            "LIVE" -> ProtocolMessage.KeepalivePing(HexUtils.encodeHex(frame.rawBytes), isLivePing = true)
            "SYNC" -> ProtocolMessage.SyncFrame(
                isAck = true,
                payloadHex = HexUtils.encodeHex(decrypted),
            )
            "LOG_" -> ProtocolMessage.DongleLogMessage(utf8 ?: HexUtils.encodeHex(decrypted))
            "MIRR" -> interpretMirrFrame(decrypted, frame.subtype)
            "VDAT" -> ProtocolMessage.VideoPacket(decrypted.size, frame.subtype)
            "FILE" -> {
                val text = utf8 ?: ""
                val firstLine = text.substringBefore('\n').trim()
                ProtocolMessage.OtaMessage(
                    verb = firstLine.ifBlank { "FILE" },
                    payload = decrypted,
                    subtype = frame.subtype,
                )
            }
            "APP_" -> interpretAppFrame(frame.rawBytes, decrypted, utf8)
            "FACT" -> {
                val parsed = utf8?.let { parseDeviceInfoText(it, HexUtils.encodeHex(frame.rawBytes)) }
                if (parsed != null) ProtocolMessage.DevInfoMessage(parsed)
                else ProtocolMessage.AppControlMessage(frame.subtype, false, utf8 ?: HexUtils.encodeHex(decrypted))
            }
            else -> ProtocolMessage.GenericFrame(
                fourCc = frame.fourCc,
                subtype = frame.subtype,
                seqFlags = frame.seqFlags,
                payloadHex = HexUtils.encodeHex(decrypted),
                utf8Preview = utf8,
            )
        }
    }

    private fun interpretMirrFrame(payload: ByteArray, subtype: Int): ProtocolMessage {
        if (payload.size >= 4) {
            val subInt = ByteBuffer.wrap(payload, 0, 4).order(codec.byteOrder).int
            val subTag = wireIntToFourCc(subInt)
            if (subTag == "VDAT" && payload.size >= 16) {
                val h264Len = ByteBuffer.wrap(payload, 12, 4).order(codec.byteOrder).int
                return ProtocolMessage.VideoPacket(h264Len, subtype)
            }
            if (subTag == "STAR" && payload.size >= 16) {
                val buf = ByteBuffer.wrap(payload).order(codec.byteOrder)
                val vw = buf.getShort(4).toInt() and 0xFFFF
                val vh = buf.getShort(6).toInt() and 0xFFFF
                val br = buf.getInt(8)
                return ProtocolMessage.GenericFrame(
                    fourCc = "MIRR",
                    subtype = subtype,
                    seqFlags = 0,
                    payloadHex = HexUtils.encodeHex(payload),
                    utf8Preview = "STAR ${vw}x${vh}@${br}bps",
                )
            }
        }
        return ProtocolMessage.VideoPacket(payload.size, subtype)
    }

    private fun interpretAppFrame(rawBytes: ByteArray, payload: ByteArray, utf8Fallback: String?): ProtocolMessage {
        // Check 6-byte handle_app_message header: [BE32 innerLen][u8 payloadLen][u8 flagsType]
        if (payload.size >= 6) {
            val innerLenBe = ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.BIG_ENDIAN).int
            val innerLenLe = ByteBuffer.wrap(payload, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val pLen = payload[4].toInt() and 0xFF
            val flagsType = payload[5].toInt() and 0xFF
            val isRsp = (flagsType and 0x80) != 0
            val typeId = flagsType and 0x7F
            if ((innerLenBe == pLen + 2 || innerLenLe == pLen + 2) && payload.size >= 6 + pLen) {
                val inner = payload.copyOfRange(6, 6 + pLen)
                if (typeId == spec.handshake.appSyncType) {
                    return ProtocolMessage.AppSyncPacket(isRsp = isRsp, payloadHex = HexUtils.encodeHex(inner))
                }
                if (typeId == spec.handshake.devInfoSubtype) {
                    val tlvInfo = parseDevInfoTlv(inner, HexUtils.encodeHex(rawBytes))
                        ?: inner.toUtf8IfText()?.let { parseDeviceInfoText(it, HexUtils.encodeHex(rawBytes)) }
                    if (tlvInfo != null) return ProtocolMessage.DevInfoMessage(tlvInfo)
                }
                val innerText = inner.toUtf8IfText() ?: HexUtils.encodeHex(inner)
                return ProtocolMessage.AppControlMessage(typeId, isRsp, innerText)
            }
        }
        val parsed = utf8Fallback?.let { parseDeviceInfoText(it, HexUtils.encodeHex(rawBytes)) }
        if (parsed != null) return ProtocolMessage.DevInfoMessage(parsed)
        return ProtocolMessage.AppControlMessage(0, false, utf8Fallback ?: HexUtils.encodeHex(payload))
    }

    companion object {
        /**
         * Parses add_from_dev_info TLV payload verified in libmirror.so handle_dev_info_req (0x01c7c4..0x01c894):
         *   Tag 1: firmwareVersion ASCII
         *   Tag 5: vidVer (LE16)
         *   Tag 4: pidVer (LE16)
         *   Tag 2: deviceId / MAC (6B)
         *   Tag 6: flags (4B)
         */
        fun parseDevInfoTlv(inner: ByteArray, rawHex: String): DeviceInfo? {
            if (inner.size < 4) return null
            var firmVer: String? = null
            var vid: Int? = null
            var pid: Int? = null
            var macOrId: String? = null
            var pos = 0
            while (pos + 2 <= inner.size) {
                val tag = inner[pos].toInt() and 0xFF
                val len = inner[pos + 1].toInt() and 0xFF
                pos += 2
                if (pos + len > inner.size) break
                val slice = inner.copyOfRange(pos, pos + len)
                pos += len
                when (tag) {
                    1 -> firmVer = String(slice, Charsets.UTF_8).trimEnd('\u0000')
                    5 -> if (len >= 2) vid = (slice[0].toInt() and 0xFF) or ((slice[1].toInt() and 0xFF) shl 8)
                    4 -> if (len >= 2) pid = (slice[0].toInt() and 0xFF) or ((slice[1].toInt() and 0xFF) shl 8)
                    2 -> macOrId = HexUtils.encodeHex(slice, separator = "")
                }
            }
            if (firmVer == null && vid == null && pid == null && macOrId == null) return null
            val resolvedVid = vid ?: 0
            val resolvedPid = pid ?: 0
            return DeviceInfo(
                vidVer = resolvedVid,
                pidVer = resolvedPid,
                firmwareVersion = firmVer?.ifBlank { "unknown" } ?: "unknown",
                otaVendor = "onebit",
                deviceId = macOrId ?: "AM8251_${resolvedVid}_$resolvedPid",
                appModel = "sagetech.onebit.onlymirror",
                rawHex = rawHex,
            )
        }

        fun encodeDevInfoTlvForTest(
            firmwareVersion: String,
            vid: Int,
            pid: Int,
            deviceId6Bytes: ByteArray = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0x11, 0x22, 0x33),
        ): ByteArray {
            val fw = firmwareVersion.toByteArray(Charsets.UTF_8)
            val out = mutableListOf<Byte>()
            fun add(tag: Int, v: ByteArray) {
                out += tag.toByte()
                out += v.size.toByte()
                v.forEach { out += it }
            }
            add(1, fw)
            add(5, byteArrayOf((vid and 0xFF).toByte(), ((vid ushr 8) and 0xFF).toByte()))
            add(4, byteArrayOf((pid and 0xFF).toByte(), ((pid ushr 8) and 0xFF).toByte()))
            add(2, deviceId6Bytes)
            add(6, byteArrayOf(1, 0, 0, 0))
            return out.toByteArray()
        }

        fun parseDeviceInfoText(text: String, rawHex: String): DeviceInfo? {
            val trimmed = text.trim()
            if (trimmed.startsWith("{")) {
                val obj = runCatching { ProtocolLoader.json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
                if (obj != null) {
                    val vid = obj.intField("vid", "vid_ver", "vidVer") ?: return null
                    val pid = obj.intField("pid", "pid_ver", "pidVer") ?: return null
                    return DeviceInfo(
                        vidVer = vid,
                        pidVer = pid,
                        firmwareVersion = obj.strField("firm_ver", "firmware_version", "version", "fw") ?: "unknown",
                        otaVendor = obj.strField("ota_vendor", "vendor", "otaVendor") ?: "onebit",
                        deviceId = obj.strField("deviceid", "deviceId", "serial") ?: "unknown",
                        appModel = obj.strField("app_model", "model") ?: "sagetech.onebit.onlymirror",
                        rawHex = rawHex,
                    )
                }
            }
            val kv = mutableMapOf<String, String>()
            trimmed.lines().forEach { line ->
                val eq = line.indexOf('=')
                if (eq > 0) kv[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            val vid = kv["vid_ver"]?.let(::parseFlexibleInt) ?: kv["vid"]?.let(::parseFlexibleInt)
            val pid = kv["pid_ver"]?.let(::parseFlexibleInt) ?: kv["pid"]?.let(::parseFlexibleInt)
            if (vid != null && pid != null) {
                return DeviceInfo(
                    vidVer = vid,
                    pidVer = pid,
                    firmwareVersion = kv["firm_ver"] ?: kv["firmware_version"] ?: "unknown",
                    otaVendor = kv["ota_vendor"] ?: "onebit",
                    deviceId = kv["deviceid"] ?: kv["serial"] ?: "unknown",
                    appModel = kv["app_model"] ?: "sagetech.onebit.onlymirror",
                    rawHex = rawHex,
                )
            }
            return null
        }

        fun parseFlexibleInt(raw: String): Int? {
            val s = raw.trim()
            return if (s.startsWith("0x", ignoreCase = true)) {
                s.substring(2).toIntOrNull(16)
            } else {
                s.toIntOrNull(10)
            }
        }

        private fun JsonObject.strField(vararg names: String): String? =
            names.firstNotNullOfOrNull { k ->
                this[k]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
            }

        private fun JsonObject.intField(vararg names: String): Int? =
            strField(*names)?.let(::parseFlexibleInt)

        private fun ByteArray.toUtf8IfText(): String? {
            if (isEmpty()) return ""
            val printable = count { b ->
                val v = b.toInt() and 0xFF
                v in 32..126 || v == 9 || v == 10 || v == 13
            }
            return if (printable * 10 >= size * 8) String(this, Charsets.UTF_8) else null
        }
    }
}
