package com.mirrorlink.clean.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed interface DecodedWireUnit {
    val rawBytes: ByteArray

    data class KeepalivePing(override val rawBytes: ByteArray) : DecodedWireUnit {
        override fun equals(other: Any?): Boolean =
            other is KeepalivePing && rawBytes.contentEquals(other.rawBytes)
        override fun hashCode(): Int = rawBytes.contentHashCode()
    }

    data class MessageFrame(
        val totalLen: Int,
        val fourCc: String,
        val seqFlags: Int,
        val subtype: Int,
        val payload: ByteArray,
        override val rawBytes: ByteArray,
    ) : DecodedWireUnit {
        override fun equals(other: Any?): Boolean =
            other is MessageFrame &&
                totalLen == other.totalLen &&
                fourCc == other.fourCc &&
                seqFlags == other.seqFlags &&
                subtype == other.subtype &&
                payload.contentEquals(other.payload) &&
                rawBytes.contentEquals(other.rawBytes)

        override fun hashCode(): Int = rawBytes.contentHashCode()
    }
}

class FrameCodec(private val spec: ProtocolSpec) {
    val byteOrder: ByteOrder =
        if (spec.framing.endianness == "LITTLE_ENDIAN") ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
    private val isLittleEndian = byteOrder == ByteOrder.LITTLE_ENDIAN
    private val headerSize = spec.framing.headerSizeBytes
    private val keepaliveBytes = HexUtils.decodeHex(spec.framing.keepaliveHex)
    private val cipher = PolarCipher(spec.cipher)

    fun encodeKeepalive(): ByteArray = keepaliveBytes.copyOf()

    fun encodeFrame(
        fourCc: String,
        seqFlags: Int,
        subtype: Int,
        payload: ByteArray = ByteArray(0),
        applyCipher: Boolean = true,
    ): ByteArray {
        val fourCcBytes = fourCc.toByteArray(Charsets.US_ASCII)
        require(fourCcBytes.size == 4) { "FourCC '$fourCc' must be 4 ASCII bytes" }
        val wireFourCcInt =
            ((fourCcBytes[0].toInt() and 0xFF) shl 24) or
                ((fourCcBytes[1].toInt() and 0xFF) shl 16) or
                ((fourCcBytes[2].toInt() and 0xFF) shl 8) or
                (fourCcBytes[3].toInt() and 0xFF)

        val wirePayload = if (applyCipher) cipher.encrypt(fourCc, payload) else payload
        val totalLen = if (spec.framing.totalLenFieldIncludesHeader) {
            headerSize + wirePayload.size
        } else {
            wirePayload.size
        }
        val buf = ByteBuffer.allocate(headerSize + wirePayload.size).order(byteOrder)
        buf.putInt(totalLen)
        buf.putInt(wireFourCcInt)
        buf.putInt(seqFlags)
        buf.putInt(subtype)
        buf.put(wirePayload)
        return buf.array()
    }

    fun tryDecryptPayload(frame: DecodedWireUnit.MessageFrame): ByteArray? {
        if (!cipher.isEnabledFor(frame.fourCc)) return null
        return cipher.decrypt(frame.fourCc, frame.payload).getOrNull()
    }

    fun decodeSingle(raw: ByteArray): DecodedWireUnit {
        if (raw.contentEquals(keepaliveBytes)) {
            return DecodedWireUnit.KeepalivePing(raw)
        }
        require(raw.size >= headerSize) { "Frame too short (${raw.size} < $headerSize)" }
        val buf = ByteBuffer.wrap(raw).order(byteOrder)
        val totalLen = buf.int
        val fourCcInt = buf.int
        val fourCc = intToFourCc(fourCcInt)
        val seqFlags = buf.int
        val subtype = buf.int
        val expectedSize = if (spec.framing.totalLenFieldIncludesHeader) totalLen else headerSize + totalLen
        require(expectedSize == raw.size) {
            "Length mismatch: header=$expectedSize actual=${raw.size}"
        }
        val payload = raw.copyOfRange(headerSize, raw.size)
        return DecodedWireUnit.MessageFrame(
            totalLen = totalLen,
            fourCc = fourCc,
            seqFlags = seqFlags,
            subtype = subtype,
            payload = payload,
            rawBytes = raw,
        )
    }

    fun createStreamParser(maxFrameBytes: Int = 8 * 1024 * 1024): FrameStreamParser =
        FrameStreamParser(maxFrameBytes)

    private fun intToFourCc(v: Int): String = String(
        byteArrayOf(
            ((v ushr 24) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte(),
        ),
        Charsets.US_ASCII,
    )

    inner class FrameStreamParser(private val maxFrameBytes: Int) {
        private val buffer = ByteArrayOutputStream(8192)

        fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<DecodedWireUnit> {
            if (length <= 0) return emptyList()
            buffer.write(chunk, offset, length)
            val units = mutableListOf<DecodedWireUnit>()
            val bytes = buffer.toByteArray()
            var cursor = 0

            while (cursor + 4 <= bytes.size) {
                val firstFour = bytes.copyOfRange(cursor, cursor + 4)
                if (firstFour.contentEquals(keepaliveBytes)) {
                    units += DecodedWireUnit.KeepalivePing(firstFour)
                    cursor += 4
                    continue
                }
                if (cursor + headerSize > bytes.size) {
                    break
                }
                val hdrBuf = ByteBuffer.wrap(bytes, cursor, headerSize).order(byteOrder)
                val lenField = hdrBuf.int
                val fourCcInt = hdrBuf.int
                val fourCcBytes = byteArrayOf(
                    ((fourCcInt ushr 24) and 0xFF).toByte(),
                    ((fourCcInt ushr 16) and 0xFF).toByte(),
                    ((fourCcInt ushr 8) and 0xFF).toByte(),
                    (fourCcInt and 0xFF).toByte(),
                )
                val fourCc = String(fourCcBytes, Charsets.US_ASCII)
                val seqFlags = hdrBuf.int
                val subtype = hdrBuf.int

                val frameTotalSize = if (spec.framing.totalLenFieldIncludesHeader) {
                    lenField
                } else {
                    headerSize + lenField
                }

                if (frameTotalSize < headerSize || frameTotalSize > maxFrameBytes || !isPrintableFourCc(fourCcBytes)) {
                    cursor += 1
                    continue
                }
                if (cursor + frameTotalSize > bytes.size) {
                    break
                }
                val rawFrame = bytes.copyOfRange(cursor, cursor + frameTotalSize)
                val payload = rawFrame.copyOfRange(headerSize, frameTotalSize)
                units += DecodedWireUnit.MessageFrame(
                    totalLen = lenField,
                    fourCc = fourCc,
                    seqFlags = seqFlags,
                    subtype = subtype,
                    payload = payload,
                    rawBytes = rawFrame,
                )
                cursor += frameTotalSize
            }

            if (cursor > 0) {
                val remaining = bytes.copyOfRange(cursor, bytes.size)
                buffer.reset()
                if (remaining.isNotEmpty()) {
                    buffer.write(remaining)
                }
            }
            return units
        }

        fun reset() {
            buffer.reset()
        }

        private fun isPrintableFourCc(b: ByteArray): Boolean =
            b.all { (it.toInt() and 0xFF) in 0x20..0x7E }
    }
}
