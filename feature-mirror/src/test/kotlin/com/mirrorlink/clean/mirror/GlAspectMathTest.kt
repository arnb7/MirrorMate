package com.mirrorlink.clean.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlAspectMathTest {

    @Test
    fun targetDimensionsAlignTo16AcrossAllMonitorAspects() {
        val phoneW = 1080
        val phoneH = 2400

        assertEquals(
            848 to 480,
            GlFrameBridge.computeTargetDimensions(
                MirrorConfig(resolutionPreset = ResolutionPreset.P480, monitorAspect = MonitorAspect.RATIO_16_9),
                phoneW,
                phoneH,
            ),
        )
        assertEquals(
            1280 to 720,
            GlFrameBridge.computeTargetDimensions(
                MirrorConfig(resolutionPreset = ResolutionPreset.P720, monitorAspect = MonitorAspect.RATIO_16_9),
                phoneW,
                phoneH,
            ),
        )
        assertEquals(
            1920 to 1080,
            GlFrameBridge.computeTargetDimensions(
                MirrorConfig(resolutionPreset = ResolutionPreset.P1080, monitorAspect = MonitorAspect.RATIO_16_9),
                phoneW,
                phoneH,
            ),
        )
        assertEquals(
            1152 to 720,
            GlFrameBridge.computeTargetDimensions(
                MirrorConfig(resolutionPreset = ResolutionPreset.P720, monitorAspect = MonitorAspect.RATIO_16_10),
                phoneW,
                phoneH,
            ),
        )
        assertEquals(
            1680 to 720,
            GlFrameBridge.computeTargetDimensions(
                MirrorConfig(resolutionPreset = ResolutionPreset.P720, monitorAspect = MonitorAspect.RATIO_21_9),
                phoneW,
                phoneH,
            ),
        )
        assertEquals(
            960 to 720,
            GlFrameBridge.computeTargetDimensions(
                MirrorConfig(resolutionPreset = ResolutionPreset.P720, monitorAspect = MonitorAspect.RATIO_4_3),
                phoneW,
                phoneH,
            ),
        )

        val (nativeW, nativeH) = GlFrameBridge.computeTargetDimensions(
            MirrorConfig(resolutionPreset = ResolutionPreset.P720, monitorAspect = MonitorAspect.PHONE_NATIVE),
            phoneW,
            phoneH,
        )
        assertEquals(720, nativeW)
        assertEquals(1600, nativeH)
        assertEquals(0, nativeW % 16)
        assertEquals(0, nativeH % 16)
    }

    @Test
    fun forceLandscapeAndAspectScaleModesComputeExactVertexScales() {
        val effRot = GlFrameBridge.computeEffectiveRotation(
            captureWidth = 1080,
            captureHeight = 2400,
            rotationDegrees = 0,
            forceLandscape = true,
        )
        assertEquals(90, effRot)

        // Rotated 2400x1080 (2.222) into 1280x720 (1.777)
        val (fitX, fitY) = GlFrameBridge.computeAspectVertexScale(
            captureWidth = 1080,
            captureHeight = 2400,
            encWidth = 1280,
            encHeight = 720,
            effectiveRotationDegrees = effRot,
            scaleMode = AspectScaleMode.FIT,
        )
        assertEquals(1.0f, fitX, 0.001f)
        assertTrue(fitY < 1.0f)

        val (fillX, fillY) = GlFrameBridge.computeAspectVertexScale(
            captureWidth = 1080,
            captureHeight = 2400,
            encWidth = 1280,
            encHeight = 720,
            effectiveRotationDegrees = effRot,
            scaleMode = AspectScaleMode.FILL,
        )
        assertTrue(fillX > 1.0f)
        assertEquals(1.0f, fillY, 0.001f)

        val (stretchX, stretchY) = GlFrameBridge.computeAspectVertexScale(
            captureWidth = 1080,
            captureHeight = 2400,
            encWidth = 1280,
            encHeight = 720,
            effectiveRotationDegrees = effRot,
            scaleMode = AspectScaleMode.STRETCH,
        )
        assertEquals(1.0f, stretchX, 0.001f)
        assertEquals(1.0f, stretchY, 0.001f)
    }
}
