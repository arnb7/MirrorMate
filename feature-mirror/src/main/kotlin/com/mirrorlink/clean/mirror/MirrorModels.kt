package com.mirrorlink.clean.mirror

enum class ResolutionPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val firmwareResId: Int,
) {
    P480("480p", 848, 480, 0),    // 16-macroblock aligned (848%16==0, 480%16==0)
    P720("720p", 1280, 720, 0),   // resolution_list.conf: 1280,720,60,0
    P1080("1080p", 1920, 1080, 2), // resolution_list.conf: 1920,1080,60,2
    AUTO("Auto", 1280, 720, 4),   // resolution_list.conf: 0,0,0,4
}

enum class AudioRouteMode(val label: String) {
    AOA_INTERNAL("AOA Capture"),
    UAC_USB_BYPASS("UAC / ADB Bypass"),
    VIDEO_ONLY("Video Only"),
}

enum class MirrorQualityMode(
    val label: String,
    val modeId: Int,
    val qualityId: Int,
) {
    BATTERY("Battery", 0, 0),
    BALANCED("Balanced", 1, 1),
    HIGH_FIDELITY("High Fidelity", 2, 2),
}

enum class H264ProfileOption(val label: String) {
    BASELINE("Constrained Baseline"),
    MAIN("Main Profile"),
}

enum class MonitorAspect(val label: String, val ratioW: Int, val ratioH: Int) {
    RATIO_16_9("16:9", 16, 9),
    RATIO_16_10("16:10", 16, 10),
    RATIO_21_9("21:9", 21, 9),
    RATIO_4_3("4:3", 4, 3),
    PHONE_NATIVE("Native", 0, 0),
}

enum class AspectScaleMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    STRETCH("Stretch"),
}

enum class AudioCaptureStatus(val label: String) {
    IDLE("Idle"),
    STREAMING("AOA Capture Active"),
    UAC_ROUTED("Hardware UAC Active"),
    BLOCKED_BY_APP("App Blocked Capture (FLAG_SECURE/No-Capture)"),
    PERMISSION_MISSING("RECORD_AUDIO Denied (Video-Only Fallback)"),
    DISABLED("Video Only"),
}

data class MirrorConfig(
    val resolutionPreset: ResolutionPreset = ResolutionPreset.P720,
    val monitorAspect: MonitorAspect = MonitorAspect.RATIO_16_9,
    val aspectScaleMode: AspectScaleMode = AspectScaleMode.FIT,
    val bitrateBps: Int = 4_000_000,
    val fps: Int = 30,
    val h264Profile: H264ProfileOption = H264ProfileOption.BASELINE,
    val qualityMode: MirrorQualityMode = MirrorQualityMode.BALANCED,
    val forceLandscape: Boolean = false,
    val rotationDegrees: Int = 0,
    val fullScreenMode: Boolean = false,
    val audioRouteMode: AudioRouteMode = AudioRouteMode.AOA_INTERNAL,
    val avOffsetMs: Int = 0,
    val sampleRateHz: Int = 48_000,
)

data class MirrorTelemetry(
    val isMirroring: Boolean = false,
    val measuredFps: Float = 0f,
    val measuredKbps: Int = 0,
    val effectiveBitrateBps: Int = 4_000_000,
    val writeLatencyMs: Long = 0L,
    val latencySparklineMs: List<Long> = emptyList(),
    val droppedFrames: Long = 0L,
    val idrCount: Long = 0L,
    val adaptiveBackoffCount: Int = 0,
    val audioStatus: AudioCaptureStatus = AudioCaptureStatus.IDLE,
    val uacHardwareDetected: Boolean = false,
    val lastCodecNote: String = "Ready",
)
