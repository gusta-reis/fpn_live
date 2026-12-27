package com.fpn.live.camera

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import android.util.Size
import com.fpn.live.model.AppConfig
import com.fpn.live.model.ScenePreset
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.utils.CodecUtil
import com.pedro.library.generic.GenericStream
import com.pedro.library.view.OpenGlView
import java.net.Inet4Address
import java.net.NetworkInterface

class CameraStreamController(
    private val context: Context,
    private val onStateChanged: () -> Unit
) : ConnectChecker {

    private val cameraSource = XiaomiCamera2Source(context) {
        syncFpsLimiter()
        onStateChanged()
    }
    private val genericStream = GenericStream(context, this, cameraSource, NoAudioSource())

    @Volatile
    var isStreaming: Boolean = false
        private set

    val isStreamActive: Boolean
        get() = isStreaming || genericStream.isStreaming

    @Volatile
    var statusText: String = "Pronto"
        private set

    @Volatile
    var currentZoom: Float = 1.0f
        private set

    @Volatile
    var minZoom: Float = 1.0f
        private set

    @Volatile
    var maxZoom: Float = 10.0f
        private set

    @Volatile
    var aeLocked: Boolean = false
        private set

    @Volatile
    var awbLocked: Boolean = false
        private set

    @Volatile
    var afLocked: Boolean = false
        private set

    @Volatile
    var bitrateKbps: Long = 0L
        private set

    val activeCameraMode: String
        get() = "ID ${cameraSource.activeCameraId} • ${cameraSource.activeSessionMode}"

    @Volatile
    var actualFps: Int = 0
        private set

    val droppedFrames: Long
        get() = try {
            genericStream.getStreamClient().getDroppedVideoFrames()
        } catch (_: Exception) {
            0L
        }

    val cacheItems: Int
        get() = try {
            genericStream.getStreamClient().getItemsInCache()
        } catch (_: Exception) {
            0
        }

    @Volatile
    private var lastDroppedCount: Long = 0L

    @Volatile
    private var lastRawBitrateBps: Long = 0L

    @Volatile
    private var lastBitrateSampleMs: Long = 0L

    @Volatile
    private var previewPausedForDim: Boolean = false

    private var previewView: OpenGlView? = null
    private var prepared = false
    private var lastConfig: AppConfig? = null

    val cameraDiagnostics: String by lazy { buildCameraDiagnostics() }

    init {
        genericStream.setFpsListener { fps -> actualFps = fps }
        refreshZoomRange()
    }

    fun attachPreview(view: OpenGlView, config: AppConfig) {
        previewView = view
        prepareIfNeeded(config, force = false)
        try {
            if (!genericStream.isOnPreview) {
                genericStream.startPreview(view)
            }
            refreshZoomRange()
            statusText = "Preview ativo"
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao iniciar preview", e)
            statusText = "Erro preview: ${e.message}"
        }
        onStateChanged()
    }

    fun detachPreview() {
        try {
            if (genericStream.isOnPreview) {
                genericStream.stopPreview()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao parar preview: ${e.message}")
        }
        previewView = null
    }

    fun startStream(config: AppConfig): Boolean {
        if (config.obsHost.isBlank()) {
            statusText = "Configure o IP do PC/OBS"
            onStateChanged()
            return false
        }
        if (isStreamActive) {
            stopStream()
        }

        val ok = prepareIfNeeded(config, force = videoParamsChanged(lastConfig, config))
        if (!ok) {
            statusText = "Falha ao preparar vídeo (${config.videoCodec} ${config.fps}fps)"
            onStateChanged()
            return false
        }

        val view = previewView
        if (view != null && !genericStream.isOnPreview) {
            try {
                genericStream.startPreview(view)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao retomar preview antes do stream: ${e.message}")
            }
        }

        try {
            // Video-only stream with 24-frame ceiling (~400ms max at 60fps); GOP-aware flush triggers at 12 frames
            val client = genericStream.getStreamClient()
            client.setOnlyVideo(true)
            client.resizeCache(24)
            client.resetDroppedVideoFrames()
            lastDroppedCount = 0L
            lastRawBitrateBps = 0L
            lastBitrateSampleMs = 0L
        } catch (e: Exception) {
            Log.w(TAG, "Não foi possível ajustar cliente SRT/UDP: ${e.message}")
        }

        val streamUrl = config.buildStreamUrl()
        val proto = config.streamProtocol.uppercase()
        Log.i(TAG, "Iniciando $proto: $streamUrl (${config.videoCodec}, ${config.bitrateMbps}Mbps, ${config.fps}fps, GOP ${config.iFrameIntervalSec}s)")
        return try {
            statusText = "Conectando $proto..."
            genericStream.startStream(streamUrl)
            lastConfig = config
            onStateChanged()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao iniciar $proto", e)
            isStreaming = false
            statusText = "Erro $proto: ${e.message}"
            onStateChanged()
            false
        }
    }

    fun stopStream() {
        try {
            genericStream.stopStream()
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao parar stream: ${e.message}")
        }
        isStreaming = false
        bitrateKbps = 0L
        actualFps = 0
        lastDroppedCount = 0L
        lastRawBitrateBps = 0L
        lastBitrateSampleMs = 0L
        val view = previewView
        if (!previewPausedForDim && view != null && !genericStream.isOnPreview) {
            try {
                genericStream.startPreview(view)
            } catch (_: Exception) {
            }
        }
        statusText = if (genericStream.isOnPreview) "Preview ativo" else "Parado"
        onStateChanged()
    }

    fun setPreviewDimmed(dimmed: Boolean) {
        if (dimmed) {
            if (isStreamActive && genericStream.isOnPreview) {
                try {
                    genericStream.stopPreview()
                    previewPausedForDim = true
                    Log.i(TAG, "Preview GPU pausado durante Tela Escura (stream SRT permanece ativo)")
                } catch (e: Exception) {
                    Log.w(TAG, "Erro ao pausar preview na Tela Escura: ${e.message}")
                }
            }
        } else {
            if (previewPausedForDim) {
                previewPausedForDim = false
                val view = previewView
                if (view != null && !genericStream.isOnPreview) {
                    try {
                        genericStream.startPreview(view)
                        Log.i(TAG, "Preview GPU retomado ao sair da Tela Escura")
                    } catch (e: Exception) {
                        Log.w(TAG, "Erro ao retomar preview: ${e.message}")
                    }
                }
            }
        }
        onStateChanged()
    }

    fun applyPreset(preset: ScenePreset): Float {
        refreshZoomRange()
        val applied = cameraSource.applyPreset(preset.zoom, preset.aeLock, preset.awbLock, preset.afLock)
        currentZoom = applied
        aeLocked = preset.aeLock
        awbLocked = preset.awbLock
        afLocked = preset.afLock
        onStateChanged()
        return applied
    }

    private fun syncFpsLimiter() {
        try {
            // Only cap encoder FPS if camera fell back to 120fps HighSpeed session;
            // native opMode 0x8004 and 30fps Regular sessions already pace frames cleanly.
            genericStream.forceFpsLimit(cameraSource.isHighSpeedActive)
        } catch (_: Exception) {
        }
    }

    fun applyZoom(ratio: Float): Float {
        refreshZoomRange()
        val applied = cameraSource.setZoom(ratio)
        currentZoom = applied
        onStateChanged()
        return currentZoom
    }

    fun setExposureLock(locked: Boolean) {
        cameraSource.setAeLock(locked)
        aeLocked = locked
        onStateChanged()
    }

    fun setWhiteBalanceLock(locked: Boolean) {
        cameraSource.setAwbLock(locked)
        awbLocked = locked
        onStateChanged()
    }

    fun setFocusLock(locked: Boolean) {
        cameraSource.setAfLock(locked)
        afLocked = locked
        onStateChanged()
    }

    fun release() {
        stopStream()
        detachPreview()
        try {
            genericStream.release()
        } catch (_: Exception) {
        }
    }

    fun getBatteryStats(): Pair<Int, Float> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val tempC = tempTenths / 10f
        return pct to tempC
    }

    fun getLocalIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.")) return ip
                    }
                }
            }
            "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }

    fun reloadCamera(config: AppConfig) {
        prepareIfNeeded(config, force = true)
        onStateChanged()
    }

    private fun videoParamsChanged(a: AppConfig?, b: AppConfig): Boolean {
        if (a == null) return true
        return a.videoCodec != b.videoCodec ||
            a.bitrateMbps != b.bitrateMbps ||
            a.fps != b.fps ||
            a.iFrameIntervalSec != b.iFrameIntervalSec ||
            a.cameraId != b.cameraId
    }

    private fun prepareIfNeeded(config: AppConfig, force: Boolean): Boolean {
        if (prepared && !force && !videoParamsChanged(lastConfig, config)) return true

        val view = previewView
        val wasOnPreview = genericStream.isOnPreview
        return try {
            // RootEncoder StreamBase.prepareVideo requires stream and preview to be stopped first
            if (genericStream.isStreaming) {
                genericStream.stopStream()
            }
            if (wasOnPreview) {
                genericStream.stopPreview()
            }

            cameraSource.preferredCameraId = config.cameraId
            val isHevc = config.videoCodec.equals("H265", ignoreCase = true) ||
                config.videoCodec.equals("HEVC", ignoreCase = true)
            val codec = if (isHevc) VideoCodec.H265 else VideoCodec.H264
            genericStream.setVideoCodec(codec)
            try {
                genericStream.forceCodecType(CodecUtil.CodecType.HARDWARE, CodecUtil.CodecType.HARDWARE)
            } catch (e: Exception) {
                Log.w(TAG, "forceCodecType HARDWARE falhou: ${e.message}")
            }
            val bitrateBps = config.bitrateMbps.coerceIn(2, 40) * 1_000_000
            val iFrameSec = config.iFrameIntervalSec.coerceIn(1, 4)
            val targetProfile = if (isHevc) {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            } else {
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            }
            // Landscape rotation = 0 on back camera mounted horizontally
            var ok = try {
                genericStream.prepareVideo(
                    1920,
                    1080,
                    bitrateBps,
                    config.fps,
                    iFrameSec,
                    0,
                    targetProfile,
                    -1
                )
            } catch (e: Exception) {
                Log.w(TAG, "prepareVideo com profile $targetProfile falhou: ${e.message}")
                false
            }
            if (!ok) {
                Log.w(TAG, "Fallback prepareVideo sem profile explícito")
                ok = genericStream.prepareVideo(
                    1920,
                    1080,
                    bitrateBps,
                    config.fps,
                    iFrameSec,
                    0
                )
            }
            // Start without software FPS limiter; syncFpsLimiter() enables it only for 120fps HighSpeed fallback
            genericStream.forceFpsLimit(false)
            prepared = ok
            if (ok) lastConfig = config
            if (wasOnPreview && view != null && !previewPausedForDim) {
                genericStream.startPreview(view)
            }
            refreshZoomRange()
            ok
        } catch (e: Exception) {
            Log.e(TAG, "Erro prepareVideo", e)
            prepared = false
            false
        }
    }

    private fun refreshZoomRange() {
        cameraSource.refreshZoomRange()
        val range = cameraSource.getZoomRange()
        minZoom = range.lower
        maxZoom = range.upper.coerceAtMost(20f)
    }

    private fun buildCameraDiagnostics(): String {
        val sb = StringBuilder()
        sb.appendLine("Aparelho: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val publicIds = cm.cameraIdList.toSet()
            val candidateIds = linkedSetOf<String>()
            candidateIds.addAll(publicIds)
            // Collect physical IDs exposed by logical cameras
            for (id in publicIds) {
                try {
                    val chars = cm.getCameraCharacteristics(id)
                    candidateIds.addAll(chars.physicalCameraIds)
                } catch (_: Exception) {
                }
            }
            // Probe common Xiaomi hidden/aux IDs
            candidateIds.addAll(listOf("0", "1", "2", "3", "4", "5", "6", "20", "21", "22", "23"))

            val target1080p = Size(1920, 1080)
            for (id in candidateIds) {
                val chars = try {
                    cm.getCameraCharacteristics(id)
                } catch (_: Exception) {
                    continue
                }
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "Traseira"
                    CameraCharacteristics.LENS_FACING_FRONT -> "Frontal"
                    else -> "Externa"
                }
                if (facing != "Traseira") continue

                val origin = if (id in publicIds) "pública" else "física/oculta"
                val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.toString() ?: "n/a"
                } else "n/a"
                val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.joinToString(", ") { "${it}mm" } ?: "n/a"
                val physicalIds = chars.physicalCameraIds.joinToString(", ").ifEmpty { "única" }
                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.joinToString(", ") { "[${it.lower}-${it.upper}]" } ?: "n/a"

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val capFlags = buildList {
                    if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)) add("HS_VIDEO")
                    if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) add("LOGICAL")
                }.joinToString(", ").ifEmpty { "nenhuma" }

                val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val max1080pFps = try {
                    val ns = streamMap?.getOutputMinFrameDuration(SurfaceTexture::class.java, target1080p) ?: 0L
                    if (ns > 0L) String.format(java.util.Locale.US, "%.1f fps", 1_000_000_000.0 / ns) else "n/a"
                } catch (_: Exception) {
                    "n/a"
                }
                val hs1080p = try {
                    streamMap?.getHighSpeedVideoFpsRangesFor(target1080p)
                        ?.joinToString(", ") { "[${it.lower}-${it.upper}]" }
                        ?.ifEmpty { "nenhum" } ?: "nenhum"
                } catch (_: Exception) {
                    "não suportado"
                }
                val hsSizes = try {
                    streamMap?.highSpeedVideoSizes?.joinToString(", ") { "${it.width}x${it.height}" }
                        ?.ifEmpty { "nenhum" } ?: "nenhum"
                } catch (_: Exception) {
                    "n/a"
                }

                sb.appendLine("ID $id ($facing, $origin) | Zoom: $zoomRange | Focal: $focals | Físicas: $physicalIds")
                sb.appendLine("  Caps: $capFlags | Max1080p: $max1080pFps")
                sb.appendLine("  FPS padrão: $fpsRanges")
                sb.appendLine("  HighSpeed 1080p: $hs1080p | HS sizes: $hsSizes")
            }
        } catch (e: Exception) {
            sb.appendLine("Erro ao inspecionar câmeras: ${e.message}")
        }
        return sb.toString().trimEnd()
    }

    // ConnectChecker callbacks
    override fun onConnectionStarted(url: String) {
        statusText = "Conectando SRT..."
        onStateChanged()
    }

    override fun onConnectionSuccess() {
        isStreaming = true
        statusText = "Transmitindo ao vivo"
        onStateChanged()
    }

    override fun onConnectionFailed(reason: String) {
        Log.e(TAG, "SRT failed: $reason")
        try {
            if (genericStream.isStreaming) genericStream.stopStream()
        } catch (_: Exception) {
        }
        isStreaming = false
        bitrateKbps = 0L
        statusText = "Falha SRT: $reason"
        onStateChanged()
    }

    override fun onNewBitrate(bitrate: Long) {
        val now = System.currentTimeMillis()
        val prevRaw = lastRawBitrateBps
        val prevMs = lastBitrateSampleMs
        val targetBps = (lastConfig?.bitrateMbps ?: 15) * 1_000_000L
        // Workaround for RootEncoder 2.5.x SrtSender accumulating bytesSend monotonically:
        // convert to per-second delta when reported value exceeds 1.4x target and grows monotonically.
        val effectiveBps = if (prevRaw > 0L && prevMs > 0L && bitrate >= prevRaw && bitrate > (targetBps * 14L) / 10L) {
            val dtMs = (now - prevMs).coerceAtLeast(200L)
            ((bitrate - prevRaw) * 1000L) / dtMs
        } else {
            bitrate
        }
        lastRawBitrateBps = bitrate
        lastBitrateSampleMs = now
        bitrateKbps = (effectiveBps / 1000L).coerceAtLeast(0L)

        val queued = cacheItems
        if (queued >= FLUSH_QUEUE_THRESHOLD) {
            Log.w(TAG, "GOP-aware flush: fila em $queued frames, limpando e pedindo keyframe")
            try {
                genericStream.getStreamClient().clearCache()
                genericStream.requestKeyframe()
            } catch (_: Exception) {
            }
            return
        }
        val currentDropped = droppedFrames
        if (currentDropped > lastDroppedCount) {
            lastDroppedCount = currentDropped
            try {
                genericStream.requestKeyframe()
            } catch (_: Exception) {
            }
        }
    }

    override fun onDisconnect() {
        isStreaming = false
        bitrateKbps = 0L
        statusText = "SRT desconectado"
        onStateChanged()
    }

    override fun onAuthError() {
        isStreaming = false
        statusText = "Erro de autenticação SRT"
        onStateChanged()
    }

    override fun onAuthSuccess() {
        statusText = "SRT autenticado"
        onStateChanged()
    }

    companion object {
        private const val TAG = "CameraStreamController"
        private const val FLUSH_QUEUE_THRESHOLD = 12
    }
}
