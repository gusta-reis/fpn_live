package com.fpn.live.model

data class AppConfig(
    val obsHost: String = "192.168.0.100",
    val obsPort: Int = 4455,
    val obsPassword: String = "",
    val srtPort: Int = 19350,
    val srtLatencyMs: Int = 200,
    val webPort: Int = 18765,
    val videoCodec: String = "H264", // "H264" or "H265"
    val bitrateMbps: Int = 15,
    val fps: Int = 60,
    val iFrameIntervalSec: Int = 1,
    val sceneTriggerMode: String = "PROGRAM", // "PROGRAM" or "PREVIEW"
    val cameraId: String = "AUTO", // "AUTO", "0", "2", "4", "5", "6"
    val streamProtocol: String = "SRT" // "SRT" or "UDP"
) {
    fun buildStreamUrl(): String {
        return if (streamProtocol.equals("UDP", ignoreCase = true)) {
            "udp://$obsHost:$srtPort"
        } else {
            "srt://$obsHost:$srtPort/live"
        }
    }

    fun buildSrtUrl(): String = buildStreamUrl()

    fun buildObsListenerHint(): String {
        if (streamProtocol.equals("UDP", ignoreCase = true)) {
            return "udp://0.0.0.0:$srtPort?fifo_size=65536&overrun_nonfatal=1"
        }
        val latencyUs = srtLatencyMs.coerceIn(40, 2000) * 1000
        return "srt://0.0.0.0:$srtPort?mode=listener&transtype=live&latency=$latencyUs&tlpktdrop=1"
    }
}

data class ScenePreset(
    val zoom: Float = 1.0f,
    val aeLock: Boolean = false,
    val awbLock: Boolean = false,
    val afLock: Boolean = false
)

data class DeviceTelemetry(
    val streaming: Boolean,
    val statusText: String,
    val obsConnected: Boolean,
    val obsStatus: String,
    val currentProgramScene: String,
    val currentPreviewScene: String,
    val obsScenes: List<String>,
    val currentZoom: Float,
    val minZoom: Float,
    val maxZoom: Float,
    val aeLocked: Boolean,
    val awbLocked: Boolean,
    val afLocked: Boolean,
    val bitrateKbps: Long,
    val actualFps: Int,
    val droppedFrames: Long,
    val cacheItems: Int,
    val batteryPct: Int,
    val tempC: Float,
    val ipAddress: String,
    val cameraInfo: String,
    val activeCameraMode: String
)
