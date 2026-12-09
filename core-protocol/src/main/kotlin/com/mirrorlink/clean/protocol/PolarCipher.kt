package com.mirrorlink.clean.protocol

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class CipherAlgorithm {
    NONE,
    AES_CBC,
    AES_ECB,
    ARC4;

    companion object {
        fun fromConfig(value: String): CipherAlgorithm = when (value.uppercase()) {
            "AES_CBC", "AES-CBC" -> AES_CBC
            "AES_ECB", "AES-ECB" -> AES_ECB
            "ARC4", "ARCFOUR", "RC4" -> ARC4
            else -> NONE
        }
    }
}

class PolarCipher(private val spec: CipherSpec) {
    private val algorithm = CipherAlgorithm.fromConfig(spec.algorithm)

    fun isEnabledFor(fourCc: String): Boolean {
        if (algorithm == CipherAlgorithm.NONE) return false
        if (spec.keyHex.isBlank()) return false
        return spec.applyToOpcodes.isEmpty() || fourCc in spec.applyToOpcodes
    }

    fun encrypt(fourCc: String, plaintext: ByteArray): ByteArray {
        if (!isEnabledFor(fourCc)) return plaintext
        return transform(Cipher.ENCRYPT_MODE, plaintext)
    }

    fun decrypt(fourCc: String, ciphertext: ByteArray): Result<ByteArray> = runCatching {
        if (!isEnabledFor(fourCc)) return@runCatching ciphertext
        transform(Cipher.DECRYPT_MODE, ciphertext)
    }

    private fun transform(mode: Int, input: ByteArray): ByteArray {
        val keyBytes = HexUtils.decodeHex(spec.keyHex)
        return when (algorithm) {
            CipherAlgorithm.NONE -> input
            CipherAlgorithm.AES_CBC -> {
                require(keyBytes.size == 16 || keyBytes.size == 24 || keyBytes.size == 32) {
                    "AES key must be 16/24/32 bytes, got ${keyBytes.size}"
                }
                val ivBytes = HexUtils.decodeHex(spec.ivHex.ifBlank { "00".repeat(16) })
                require(ivBytes.size == 16) { "AES-CBC IV must be 16 bytes, got ${ivBytes.size}" }
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(mode, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
                cipher.doFinal(input)
            }
            CipherAlgorithm.AES_ECB -> {
                require(keyBytes.size == 16 || keyBytes.size == 24 || keyBytes.size == 32) {
                    "AES key must be 16/24/32 bytes, got ${keyBytes.size}"
                }
                val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
                cipher.init(mode, SecretKeySpec(keyBytes, "AES"))
                cipher.doFinal(input)
            }
            CipherAlgorithm.ARC4 -> {
                require(keyBytes.isNotEmpty()) { "ARC4 key cannot be empty" }
                val cipher = Cipher.getInstance("ARCFOUR")
                cipher.init(mode, SecretKeySpec(keyBytes, "ARCFOUR"))
                cipher.doFinal(input)
            }
        }
    }
}

data class Asn1Node(
    val tag: Int,
    val length: Int,
    val valuePreviewHex: String,
    val children: List<Asn1Node> = emptyList(),
)

data class OtaInfoInspection(
    val rawToken: String,
    val decodedLength: Int,
    val rawHex: String,
    val printableText: String?,
    val isValidAsn1: Boolean,
    val asn1Nodes: List<Asn1Node>,
    val note: String,
)

object OtaInfoDecoder {
    fun inspect(otaInfoToken: String): OtaInfoInspection {
        val cleaned = otaInfoToken
            .replace("\\/", "/")
            .trim()
        val decoded = runCatching { Base64.getDecoder().decode(cleaned) }
            .getOrElse {
                return OtaInfoInspection(
                    rawToken = otaInfoToken,
                    decodedLength = 0,
                    rawHex = "",
                    printableText = null,
                    isValidAsn1 = false,
                    asn1Nodes = emptyList(),
                    note = "Base64 decode failed: ${it.message}",
                )
            }
        val ascii = decoded.toAsciiIfMostlyPrintable()
        val nodes = parseAsn1Nodes(decoded, 0, decoded.size, depth = 0)
        val isAsn1 = nodes.isNotEmpty() && nodes.sumOf { 2 + it.length } <= decoded.size
        val note = when {
            ascii != null -> "Decoded Base64 contains UTF-8/ASCII text"
            isAsn1 -> "Decoded ${decoded.size} bytes with valid ASN.1 DER structure (${nodes.size} top-level node(s))"
            else -> "Decoded ${decoded.size} high-entropy bytes (likely PolarSSL RSA/AES encrypted or signed blob; key unverified TODO_RE)"
        }
        return OtaInfoInspection(
            rawToken = otaInfoToken,
            decodedLength = decoded.size,
            rawHex = HexUtils.encodeHex(decoded),
            printableText = ascii,
            isValidAsn1 = isAsn1,
            asn1Nodes = nodes,
            note = note,
        )
    }

    private fun parseAsn1Nodes(
        buf: ByteArray,
        start: Int,
        end: Int,
        depth: Int,
    ): List<Asn1Node> {
        if (depth > 4 || start >= end) return emptyList()
        val list = mutableListOf<Asn1Node>()
        var pos = start
        while (pos + 2 <= end) {
            val tag = buf[pos].toInt() and 0xFF
            if (tag == 0x00) break
            var lenByte = buf[pos + 1].toInt() and 0xFF
            var hdrLen = 2
            val len = if ((lenByte and 0x80) == 0) {
                lenByte
            } else {
                val count = lenByte and 0x7F
                if (count == 0 || count > 3 || pos + 2 + count > end) return emptyList()
                var acc = 0
                for (i in 0 until count) {
                    acc = (acc shl 8) or (buf[pos + 2 + i].toInt() and 0xFF)
                }
                hdrLen += count
                acc
            }
            if (len < 0 || pos + hdrLen + len > end) return emptyList()
            val valueStart = pos + hdrLen
            val valueEnd = valueStart + len
            val constructed = (tag and 0x20) != 0
            val children = if (constructed) {
                parseAsn1Nodes(buf, valueStart, valueEnd, depth + 1)
            } else {
                emptyList()
            }
            val previewBytes = buf.copyOfRange(valueStart, minOf(valueEnd, valueStart + 24))
            list += Asn1Node(
                tag = tag,
                length = len,
                valuePreviewHex = HexUtils.encodeHex(previewBytes),
                children = children,
            )
            pos = valueEnd
        }
        return if (pos == end) list else emptyList()
    }

    private fun ByteArray.toAsciiIfMostlyPrintable(): String? {
        if (isEmpty()) return null
        val printableCount = count { b ->
            val v = b.toInt() and 0xFF
            v in 32..126 || v == 9 || v == 10 || v == 13
        }
        return if (printableCount * 10 >= size * 9) String(this, Charsets.UTF_8) else null
    }
}

object HexUtils {
    private const val HEX_CHARS = "0123456789ABCDEF"

    fun decodeHex(input: String): ByteArray {
        val clean = input.filterNot { it.isWhitespace() }
        require(clean.length % 2 == 0) { "Hex string must have even number of nibbles (got ${clean.length})" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character at offset ${i * 2}" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun encodeHex(bytes: ByteArray, separator: String = " "): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * (2 + separator.length))
        for (i in bytes.indices) {
            if (i > 0 && separator.isNotEmpty()) sb.append(separator)
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    fun toAscii(bytes: ByteArray): String = buildString(bytes.size) {
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            append(if (c in 32..126) c.toChar() else '.')
        }
    }
}
