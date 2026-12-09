package com.mirrorlink.clean.ota

import com.mirrorlink.clean.protocol.HexUtils
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class ActionsPartitionEntry(
    val name: String,
    val offset: Long,
    val size: Long,
)

data class InspectedFirmwareImage(
    val fileName: String,
    val totalBytes: Long,
    val md5Hex: String,
    val sha256Hex: String,
    val isActionsFirmware: Boolean,
    val updateVersion: String,
    val hasChecksumHeader: Boolean,
    val partitions: List<ActionsPartitionEntry>,
    val detectedVidVer: Int?,
    val detectedPidVer: Int?,
    val detectedFirmVer: String?,
)

object ActionsImageParser {

    fun inspectBytes(fileName: String, bytes: ByteArray): InspectedFirmwareImage {
        val md5 = MessageDigest.getInstance("MD5").digest(bytes)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
        return parseHeaderAndMetadata(
            fileName = fileName,
            totalBytes = bytes.size.toLong(),
            header = bytes.copyOf(minOf(bytes.size, 1024)),
            md5Hex = HexUtils.encodeHex(md5, separator = "").lowercase(),
            sha256Hex = HexUtils.encodeHex(sha256, separator = "").lowercase(),
        )
    }

    fun inspectStream(fileName: String, input: InputStream): InspectedFirmwareImage {
        val md5 = MessageDigest.getInstance("MD5")
        val sha256 = MessageDigest.getInstance("SHA-256")
        val header = ByteArray(1024)
        var headerFilled = 0
        var total = 0L
        val buf = ByteArray(16384)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (headerFilled < header.size) {
                val copy = minOf(n, header.size - headerFilled)
                System.arraycopy(buf, 0, header, headerFilled, copy)
                headerFilled += copy
            }
            md5.update(buf, 0, n)
            sha256.update(buf, 0, n)
            total += n
        }
        return parseHeaderAndMetadata(
            fileName = fileName,
            totalBytes = total,
            header = header.copyOf(headerFilled),
            md5Hex = HexUtils.encodeHex(md5.digest(), separator = "").lowercase(),
            sha256Hex = HexUtils.encodeHex(sha256.digest(), separator = "").lowercase(),
        )
    }

    private fun parseHeaderAndMetadata(
        fileName: String,
        totalBytes: Long,
        header: ByteArray,
        md5Hex: String,
        sha256Hex: String,
    ): InspectedFirmwareImage {
        val magic = if (header.size >= 15) String(header, 0, 15, Charsets.US_ASCII) else ""
        val isActions = magic == "ActionsFirmware"
        val updateVer = if (header.size >= 32) {
            String(header, 16, 16, Charsets.US_ASCII).substringBefore('\u0000')
        } else {
            ""
        }
        val checksumStr = if (header.size >= 40) {
            String(header, 32, 8, Charsets.US_ASCII).substringBefore('\u0000')
        } else {
            ""
        }

        val partitions = mutableListOf<ActionsPartitionEntry>()
        if (isActions && header.size >= 0x200) {
            var pos = 0x40
            while (pos + 32 <= 0x200) {
                val nameBytes = header.copyOfRange(pos, pos + 16)
                val rawName = String(nameBytes, Charsets.US_ASCII).substringBefore('\u0000')
                if (rawName.isNotBlank() && rawName.all { it.code in 32..126 }) {
                    val bb = ByteBuffer.wrap(header, pos + 16, 16).order(ByteOrder.LITTLE_ENDIAN)
                    val offset = bb.int.toLong() and 0xFFFFFFFFL
                    val size = bb.int.toLong() and 0xFFFFFFFFL
                    partitions += ActionsPartitionEntry(rawName, offset, size)
                }
                pos += 32
            }
        }

        // Also parse standard SageTech filename hint e.g. DM01_1.392.14012.gz if present
        val verMatch = Regex("""_(\d+\.\d+\.\d+(?:\.\d+)?)""").find(fileName)?.groupValues?.get(1)

        return InspectedFirmwareImage(
            fileName = fileName,
            totalBytes = totalBytes,
            md5Hex = md5Hex,
            sha256Hex = sha256Hex,
            isActionsFirmware = isActions,
            updateVersion = updateVer,
            hasChecksumHeader = checksumStr == "CHECKSUM",
            partitions = partitions,
            detectedVidVer = null,
            detectedPidVer = null,
            detectedFirmVer = verMatch,
        )
    }
}
