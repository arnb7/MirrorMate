package com.mirrorlink.clean.mirror

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class H264SplitTest {

    @Test
    fun splitsCombinedSpsPpsIdrIntoSeparateWireUiPackets() {
        val combined = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x28, // SPS (type 7)
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(), // PPS (type 8) with 3-byte start code
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21, // IDR (type 5)
        )
        val (csd, slice) = H264EncoderPipeline.splitSpsPpsAndSlice(combined)
        assertNotNull(csd)
        assertNotNull(slice)
        assertEquals(7, csd!![4].toInt() and 0x1F)
        assertEquals(5, slice!![4].toInt() and 0x1F)
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x28,
                0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
            ),
            csd,
        )
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21),
            slice,
        )
    }

    @Test
    fun passesCleanSliceThroughWithoutCsdSplit() {
        val pSlice = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22)
        val (csd, slice) = H264EncoderPipeline.splitSpsPpsAndSlice(pSlice)
        assertNull(csd)
        assertArrayEquals(pSlice, slice)
    }

    @Test
    fun separatesSpsAndPpsIndependentlyAndStripsAud() {
        val spsOnly = byteArrayOf(0x00, 0x00, 0x01, 0x67, 0x42, 0xC0.toByte(), 0x28)
        val ppsOnly = byteArrayOf(0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val audPlusIdr = byteArrayOf(
            0x00, 0x00, 0x01, 0x09, 0x10,
            0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(),
        )

        val p1 = H264EncoderPipeline.parseAnnexBNals(spsOnly)
        val p2 = H264EncoderPipeline.parseAnnexBNals(ppsOnly)
        val p3 = H264EncoderPipeline.parseAnnexBNals(audPlusIdr)

        assertNotNull(p1.sps)
        assertNull(p1.pps)
        assertNull(p2.sps)
        assertNotNull(p2.pps)
        assertEquals(7, p1.sps!![4].toInt() and 0x1F)
        assertEquals(8, p2.pps!![4].toInt() and 0x1F)
        assertEquals(true, p3.containsIdr)
        assertArrayEquals(
            byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()),
            p3.vclSlice,
        )
    }
}
