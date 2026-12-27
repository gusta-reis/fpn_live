package com.fpn.live.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.pedro.encoder.input.sources.video.VideoSource
import java.util.concurrent.Executor

class XiaomiCamera2Source(
    private val context: Context,
    private val onModeChanged: () -> Unit = {}
) : VideoSource() {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var handlerThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeSurface: Surface? = null
    private var activeFpsRange: Range<Int> = Range(30, 30)
    private var isHighSpeedSession: Boolean = false

    @Volatile
    var isHighSpeedActive: Boolean = false
        private set

    @Volatile
    var preferredCameraId: String = "AUTO"

    @Volatile
    var activeCameraId: String = "0"
        private set

    @Volatile
    var activeSessionMode: String = "Parado"
        private set

    @Volatile
    var currentZoom: Float = 1.0f
        private set

    @Volatile
    var minZoom: Float = 0.681f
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
    private var running: Boolean = false

    private var reqWidth: Int = 1920
    private var reqHeight: Int = 1080
    private var reqFps: Int = 30
    private var fallbackTriedForAuto: Boolean = false

    private val handlerExecutor: Executor = Executor { command ->
        val h = backgroundHandler
        if (h != null) h.post(command) else command.run()
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        reqWidth = width
        reqHeight = height
        reqFps = fps
        activeCameraId = resolveCameraId(preferredCameraId)
        updateZoomRangeFor(activeCameraId)
        Log.i(TAG, "create: ${width}x${height}@${fps}fps cameraId=$activeCameraId (pref=$preferredCameraId)")
        return true
    }

    @SuppressLint("MissingPermission")
    override fun start(surfaceTexture: SurfaceTexture) {
        stop()
        running = true
        fallbackTriedForAuto = false
        activeCameraId = resolveCameraId(preferredCameraId)
        updateZoomRangeFor(activeCameraId)
        ensureThread()

        surfaceTexture.setDefaultBufferSize(reqWidth, reqHeight)
        val surface = Surface(surfaceTexture)
        activeSurface = surface

        openCameraWithFallback(activeCameraId, surface)
    }

    override fun stop() {
        running = false
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        isHighSpeedSession = false
        isHighSpeedActive = false

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        try {
            activeSurface?.release()
        } catch (_: Exception) {
        }
        activeSurface = null
        activeSessionMode = "Parado"
        onModeChanged()
    }

    override fun release() {
        stop()
        stopThread()
    }

    override fun isRunning(): Boolean = running && cameraDevice != null

    fun getZoomRange(): Range<Float> = Range(minZoom, maxZoom)

    fun setZoom(ratio: Float): Float {
        val clamped = ratio.coerceIn(minZoom, maxZoom)
        currentZoom = clamped
        updateRepeatingRequest()
        return clamped
    }

    fun setAeLock(locked: Boolean) {
        aeLocked = locked
        updateRepeatingRequest()
    }

    fun setAwbLock(locked: Boolean) {
        awbLocked = locked
        updateRepeatingRequest()
    }

    fun setAfLock(locked: Boolean) {
        afLocked = locked
        updateRepeatingRequest()
    }

    fun applyPreset(zoom: Float, ae: Boolean, awb: Boolean, af: Boolean): Float {
        val clamped = zoom.coerceIn(minZoom, maxZoom)
        currentZoom = clamped
        aeLocked = ae
        awbLocked = awb
        afLocked = af
        updateRepeatingRequest()
        return clamped
    }

    fun refreshZoomRange() {
        updateZoomRangeFor(resolveCameraId(preferredCameraId))
    }

    @SuppressLint("MissingPermission")
    private fun openCameraWithFallback(camId: String, surface: Surface) {
        val h = backgroundHandler ?: return
        activeCameraId = camId
        updateZoomRangeFor(camId)
        activeSessionMode = "Abrindo ID $camId..."
        onModeChanged()

        try {
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!running) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    Log.i(TAG, "Camera $camId aberta com sucesso")
                    configureSession(device, surface)
                }

                override fun onDisconnected(device: CameraDevice) {
                    Log.w(TAG, "Camera $camId desconectada")
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    activeSessionMode = "Câmera desconectada"
                    onModeChanged()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    Log.e(TAG, "Erro ao abrir camera $camId: code=$error")
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    if (preferredCameraId == "AUTO" && camId != "0" && !fallbackTriedForAuto && running) {
                        fallbackTriedForAuto = true
                        Log.w(TAG, "Fallback AUTO: tentando ID 0")
                        openCameraWithFallback("0", surface)
                    } else {
                        activeSessionMode = "Erro câmera ($error)"
                        onModeChanged()
                    }
                }
            }, h)
        } catch (e: Exception) {
            Log.e(TAG, "Exceção ao abrir camera $camId: ${e.message}")
            if (preferredCameraId == "AUTO" && camId != "0" && !fallbackTriedForAuto && running) {
                fallbackTriedForAuto = true
                openCameraWithFallback("0", surface)
            } else {
                activeSessionMode = "Falha abrir ID $camId"
                onModeChanged()
            }
        }
    }

    private fun configureSession(device: CameraDevice, surface: Surface) {
        if (reqFps >= 60) {
            tryXiaomi60fpsOpMode(device, surface)
        } else {
            tryRegularSession(device, surface, pickBestRegularRange(activeCameraId, reqFps), "${reqFps}fps (Regular)")
        }
    }

    @SuppressLint("WrongConstant")
    private fun tryXiaomi60fpsOpMode(device: CameraDevice, surface: Surface) {
        val outputConfig = OutputConfiguration(surface)
        val fpsRange = Range(60, 60)
        try {
            val sessionConfig = SessionConfiguration(
                XIAOMI_VIDEO_60FPS_OPMODE,
                listOf(outputConfig),
                handlerExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running || cameraDevice !== device) {
                            session.close()
                            return
                        }
                        captureSession = session
                        isHighSpeedSession = false
                        isHighSpeedActive = false
                        activeFpsRange = fpsRange
                        activeSessionMode = "60fps (opMode 0x8004)"
                        Log.i(TAG, "Sessão 60fps opMode 0x8004 configurada no ID $activeCameraId")
                        applyRepeatingOnSession(session, device, surface, fpsRange, highSpeed = false)
                        onModeChanged()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "opMode 0x8004 falhou no ID $activeCameraId, tentando HighSpeed...")
                        if (running && cameraDevice === device) {
                            tryHighSpeedSession(device, surface)
                        }
                    }
                }
            )
            // Hint the HAL about 60fps at session creation time
            val paramsBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            paramsBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            sessionConfig.sessionParameters = paramsBuilder.build()
            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.w(TAG, "Exceção opMode 0x8004: ${e.message}, tentando HighSpeed...")
            tryHighSpeedSession(device, surface)
        }
    }

    private fun tryHighSpeedSession(device: CameraDevice, surface: Surface) {
        val hsRange = pickBestHighSpeedRange(activeCameraId, Size(reqWidth, reqHeight))
        if (hsRange == null) {
            Log.w(TAG, "Sem HighSpeed para ${reqWidth}x${reqHeight} no ID $activeCameraId, usando Regular 30fps")
            tryRegularSession(device, surface, pickBestRegularRange(activeCameraId, 30), "30fps (Fallback)")
            return
        }

        try {
            val outputConfig = OutputConfiguration(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_HIGH_SPEED,
                listOf(outputConfig),
                handlerExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running || cameraDevice !== device) {
                            session.close()
                            return
                        }
                        if (session !is CameraConstrainedHighSpeedCaptureSession) {
                            Log.w(TAG, "Sessão retornada não é HighSpeed, caindo para Regular")
                            session.close()
                            tryRegularSession(device, surface, pickBestRegularRange(activeCameraId, 30), "30fps (Fallback)")
                            return
                        }
                        captureSession = session
                        isHighSpeedSession = true
                        isHighSpeedActive = true
                        activeFpsRange = hsRange
                        activeSessionMode = "60fps (HS ${hsRange.lower}-${hsRange.upper})"
                        Log.i(TAG, "Sessão HighSpeed $hsRange configurada no ID $activeCameraId")
                        applyRepeatingOnSession(session, device, surface, hsRange, highSpeed = true)
                        onModeChanged()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.w(TAG, "HighSpeed falhou no ID $activeCameraId, caindo para Regular 30fps")
                        if (running && cameraDevice === device) {
                            tryRegularSession(device, surface, pickBestRegularRange(activeCameraId, 30), "30fps (Fallback)")
                        }
                    }
                }
            )
            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.w(TAG, "Exceção HighSpeed: ${e.message}, caindo para Regular 30fps")
            tryRegularSession(device, surface, pickBestRegularRange(activeCameraId, 30), "30fps (Fallback)")
        }
    }

    private fun tryRegularSession(
        device: CameraDevice,
        surface: Surface,
        fpsRange: Range<Int>,
        modeLabel: String
    ) {
        try {
            val outputConfig = OutputConfiguration(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                handlerExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running || cameraDevice !== device) {
                            session.close()
                            return
                        }
                        captureSession = session
                        isHighSpeedSession = false
                        isHighSpeedActive = false
                        activeFpsRange = fpsRange
                        activeSessionMode = modeLabel
                        Log.i(TAG, "Sessão Regular $fpsRange configurada no ID $activeCameraId ($modeLabel)")
                        applyRepeatingOnSession(session, device, surface, fpsRange, highSpeed = false)
                        onModeChanged()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Falha ao configurar sessão Regular no ID $activeCameraId")
                        activeSessionMode = "Falha sessão"
                        onModeChanged()
                    }
                }
            )
            device.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e(TAG, "Exceção sessão Regular: ${e.message}")
            activeSessionMode = "Erro sessão"
            onModeChanged()
        }
    }

    private fun applyRepeatingOnSession(
        session: CameraCaptureSession,
        device: CameraDevice,
        surface: Surface,
        fpsRange: Range<Int>,
        highSpeed: Boolean
    ) {
        val h = backgroundHandler ?: return
        try {
            val request = buildCaptureRequest(device, surface, fpsRange)
            if (highSpeed && session is CameraConstrainedHighSpeedCaptureSession) {
                val burst = session.createHighSpeedRequestList(request)
                session.setRepeatingBurst(burst, null, h)
            } else {
                session.setRepeatingRequest(request, null, h)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao aplicar repeating request: ${e.message}")
        }
    }

    private fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val device = cameraDevice ?: return
        val surface = activeSurface ?: return
        applyRepeatingOnSession(session, device, surface, activeFpsRange, isHighSpeedSession)
    }

    private fun buildCaptureRequest(
        device: CameraDevice,
        surface: Surface,
        fpsRange: Range<Int>
    ): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        builder.addTarget(surface)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom.coerceIn(minZoom, maxZoom))
        }
        builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (afLocked) CaptureRequest.CONTROL_AF_MODE_OFF else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        )
        // Disable EIS so the HAL does not cap framerate or crop FOV
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        return builder.build()
    }

    private fun resolveCameraId(pref: String): String {
        val clean = pref.trim().uppercase()
        if (clean != "AUTO" && canAccessCamera(clean)) {
            return clean
        }
        // AUTO: prefer logical triple-lens ID 5 (0.6x + 1x + 3.2x) if accessible on Xiaomi 13 Pro
        if (canAccessCamera("5")) return "5"
        // Fallback to first back-facing public camera
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    return id
                }
            }
        } catch (_: Exception) {
        }
        return "0"
    }

    private fun canAccessCamera(id: String): Boolean {
        return try {
            val chars = cameraManager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } catch (_: Exception) {
            false
        }
    }

    private fun updateZoomRangeFor(camId: String) {
        try {
            val chars = cameraManager.getCameraCharacteristics(camId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    minZoom = range.lower
                    maxZoom = range.upper.coerceAtMost(20f)
                    currentZoom = currentZoom.coerceIn(minZoom, maxZoom)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun pickBestHighSpeedRange(camId: String, size: Size): Range<Int>? {
        return try {
            val chars = cameraManager.getCameraCharacteristics(camId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val ranges = map.getHighSpeedVideoFpsRangesFor(size) ?: return null
            // Prefer lowest upper bound with lower == 60 (e.g. [60, 120]), then [30, 120]
            ranges.filter { it.lower == 60 && it.upper >= 60 }.minByOrNull { it.upper }
                ?: ranges.filter { it.upper >= 60 }.minByOrNull { it.upper }
        } catch (_: Exception) {
            null
        }
    }

    private fun pickBestRegularRange(camId: String, targetFps: Int): Range<Int> {
        return try {
            val chars = cameraManager.getCameraCharacteristics(camId)
            val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: return Range(30, 30)
            ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }
                ?: ranges.filter { it.upper == targetFps }.maxByOrNull { it.lower }
                ?: ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: ranges.maxByOrNull { it.upper }
                ?: Range(30, 30)
        } catch (_: Exception) {
            Range(30, 30)
        }
    }

    private fun ensureThread() {
        if (handlerThread != null) return
        val thread = HandlerThread("XiaomiCamera2").apply { start() }
        handlerThread = thread
        backgroundHandler = Handler(thread.looper)
    }

    private fun stopThread() {
        try {
            handlerThread?.quitSafely()
            handlerThread?.join(500)
        } catch (_: Exception) {
        }
        handlerThread = null
        backgroundHandler = null
    }

    companion object {
        private const val TAG = "XiaomiCamera2Source"
        // Qualcomm/Xiaomi vendor session operating mode for 60fps video streaming
        private const val XIAOMI_VIDEO_60FPS_OPMODE = 0x8004 // 32772
    }
}
