package com.mirrorlink.clean.ota

import com.mirrorlink.clean.data.db.FirmwareRollbackEntity
import com.mirrorlink.clean.protocol.DeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CatalogAndMd5GateTest {

    @Test
    fun parsesTolerantCatalogWithUnknownFieldsAndMatchesDecimalAndHexVidPid() {
        val sampleJson = """
            {
              "device": [
                {
                  "name": "DM01",
                  "vid": 1,
                  "pid": 1025,
                  "version": ["1.392.14012"],
                  "updateInfo": "优化固件升级",
                  "imageUrl": "/mirror.dl/device/DM01/DM01_1.392.14012.gz",
                  "patchUrl": "/",
                  "imageFileMd5Value": "4a3e0a66ff660f4e9f8ef9c3dd872b2a",
                  "patchFileMd5Value": "",
                  "futureField": "keep_tolerant"
                },
                {
                  "name": "HEX_SAMPLE",
                  "vid": "0x0003",
                  "pid": "0x0905",
                  "version": ["1.341.11741"],
                  "imageUrl": "/mirror.dl/device/FBS01/FBS01_1.341.11741.gz",
                  "imageFileMd5Value": "deadbeef"
                }
              ]
            }
        """.trimIndent()

        val entries = CatalogParser.parseDevUpdate(sampleJson)
        assertEquals(2, entries.size)
        assertTrue(entries[0].extraFields.containsKey("futureField"))

        val live = DeviceInfo(
            vidVer = 1,
            pidVer = 1025,
            firmwareVersion = "1.390.13000",
            otaVendor = "onebit",
            deviceId = "1234567899",
            appModel = "sagetech.onebit.onlymirror",
            rawHex = "",
        )
        val matched = CatalogParser.matchCatalog(
            devices = entries,
            history = emptyList(),
            targetVidRaw = null,
            targetPidRaw = null,
            liveDeviceInfo = live,
            showAll = false,
        )
        assertEquals(1, matched.size)
        assertEquals("DM01", matched[0].entry.name)
        assertTrue(matched[0].isExactMatch)
        assertTrue(matched[0].versionDeltaLabel.contains("Update available"))

        // Manual hex lookup for second entry
        val hexMatch = CatalogParser.matchCatalog(
            devices = entries,
            history = emptyList(),
            targetVidRaw = "0x0003",
            targetPidRaw = "2309",
            liveDeviceInfo = null,
            showAll = false,
        )
        assertEquals(1, hexMatch.size)
        assertEquals("HEX_SAMPLE", hexMatch[0].entry.name)
    }

    @Test
    fun actionsImageParserAndQuarantineGateBlockCorruptedImages() {
        val header = ByteArray(512)
        "ActionsFirmware\u0000UpdateVer:v1.40\u0000CHECKSUM".toByteArray(Charsets.US_ASCII)
            .copyInto(header, 0)
        "rootfs".toByteArray(Charsets.US_ASCII).copyInto(header, 0x40)
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0x000ec200).putInt(0x0020e000)
            .array().copyInto(header, 0x40 + 16)

        val inspected = ActionsImageParser.inspectBytes("DM01_1.392.14012.gz", header)
        assertTrue(inspected.isActionsFirmware)
        assertTrue(inspected.hasChecksumHeader)
        assertEquals("UpdateVer:v1.40", inspected.updateVersion)
        assertEquals("1.392.14012", inspected.detectedFirmVer)

        val dev = DeviceInfo(1, 1025, "1.392.14012", "onebit", "DEV99", "sagetech.onebit.onlymirror", "")
        val backup = FirmwareRollbackEntity(
            "1:1025:1.392.14012", 1, 1025, "DM01", "1.392.14012",
            "DOWNLOADED", inspected.md5Hex, inspected.md5Hex, "content://downloads/1", "stock.gz", 1L,
        )

        // Quarantined image MUST be blocked unconditionally even if all other gates pass
        val quarantinedEval = LocalOtaPusher.evaluateGates(
            F5GateInputs(
                developerModeEnabled = true,
                brickWarningAccepted = true,
                inspectedImage = inspected,
                liveDevice = dev,
                verifiedBackupInRoom = backup,
                typedFlashConfirm = "FLASH DEV99",
                brickRiskCheckboxAccepted = true,
                batteryLevelPct = 80,
                isQuarantinedImage = true,
            )
        )
        assertFalse(quarantinedEval.allPassed)
        assertEquals(TargetMatchVerdict.BLOCK, quarantinedEval.gate2Verdict)

        // Missing typed confirmation blocks Gate 4
        val badConfirmEval = LocalOtaPusher.evaluateGates(
            F5GateInputs(
                developerModeEnabled = true,
                brickWarningAccepted = true,
                inspectedImage = inspected,
                liveDevice = dev,
                verifiedBackupInRoom = backup,
                typedFlashConfirm = "FLASH WRONG",
                brickRiskCheckboxAccepted = true,
                batteryLevelPct = 80,
            )
        )
        assertFalse(badConfirmEval.allPassed)
        assertFalse(badConfirmEval.gate4TypedConfirmReady)

        // All 6 gates satisfied -> PASS
        val validEval = LocalOtaPusher.evaluateGates(
            F5GateInputs(
                developerModeEnabled = true,
                brickWarningAccepted = true,
                inspectedImage = inspected,
                liveDevice = dev,
                verifiedBackupInRoom = backup,
                typedFlashConfirm = "FLASH DEV99",
                brickRiskCheckboxAccepted = true,
                batteryLevelPct = 80,
            )
        )
        assertTrue(validEval.allPassed)
    }

    @Test
    fun md5ComputationDetectsCorruption() {
        val tmp = File.createTempFile("fw_test_", ".bin")
        try {
            tmp.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
            val md5 = OtaHttpClient.computeMd5Hex(tmp)
            assertEquals("7cfdd07889b3295d6a550914ab35e068", md5)
        } finally {
            tmp.delete()
        }
    }
}
