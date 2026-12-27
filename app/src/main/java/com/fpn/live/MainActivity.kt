package com.fpn.live

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fpn.live.camera.CameraStreamController
import com.fpn.live.data.ConfigRepository
import com.fpn.live.databinding.ActivityMainBinding
import com.fpn.live.model.AppConfig
import com.fpn.live.model.DeviceTelemetry
import com.fpn.live.model.ScenePreset
import com.fpn.live.obs.ObsWebSocketClient
import com.fpn.live.web.ControlWebServer
import java.util.Locale

class MainActivity : AppCompatActivity(),
    ObsWebSocketClient.Listener,
    ControlWebServer.ApiHandler {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: ConfigRepository
    private lateinit var cameraController: CameraStreamController
    private lateinit var obsClient: ObsWebSocketClient
    private var webServer: ControlWebServer? = null

    @Volatile
    private var currentConfig: AppConfig = AppConfig()

    @Volatile
    private var presets: Map<String, ScenePreset> = emptyMap()

    @Volatile
    private var obsConnected: Boolean = false

    @Volatile
    private var obsStatus: String = "Desconectado"

    @Volatile
    private var currentProgramScene: String = ""

    @Volatile
    private var currentPreviewScene: String = ""

    @Volatile
    private var obsScenes: List<String> = emptyList()

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            cameraController.attachPreview(binding.openGlView, currentConfig)
        } else {
            Toast.makeText(this, "Permissão de câmera necessária", Toast.LENGTH_LONG).show()
        }
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = ConfigRepository(this)
        currentConfig = repo.loadConfig()
        presets = repo.loadPresets()

        cameraController = CameraStreamController(this) {
            runOnUiThread { refreshUi() }
        }
        obsClient = ObsWebSocketClient(this)

        setupButtons()
        startWebServer(currentConfig.webPort)
        obsClient.connect(currentConfig.obsHost, currentConfig.obsPort, currentConfig.obsPassword)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cameraController.attachPreview(binding.openGlView, currentConfig)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        refreshUi()
    }

    override fun onDestroy() {
        stopWebServer()
        obsClient.release()
        cameraController.release()
        super.onDestroy()
    }

    private fun setupButtons() {
        binding.btnStreamToggle.setOnClickListener {
            if (cameraController.isStreamActive) {
                cameraController.stopStream()
            } else {
                cameraController.startStream(currentConfig)
            }
            refreshUi()
        }

        binding.btnDimScreen.setOnClickListener {
            setDimMode(true)
        }

        binding.dimOverlay.setOnLongClickListener {
            setDimMode(false)
            true
        }
    }

    private fun setDimMode(enabled: Boolean) {
        val lp = window.attributes
        lp.screenBrightness = if (enabled) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        binding.dimOverlay.visibility = if (enabled) View.VISIBLE else View.GONE
        cameraController.setPreviewDimmed(enabled)
    }

    private fun startWebServer(port: Int) {
        stopWebServer()
        try {
            val server = ControlWebServer(this, port, this)
            server.start(5000, false)
            webServer = server
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao iniciar servidor web na porta $port: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopWebServer() {
        try {
            webServer?.stop()
        } catch (_: Exception) {
        }
        webServer = null
    }

    private fun refreshUi() {
        val ip = cameraController.getLocalIpAddress()
        val cfg = currentConfig
        val activeScene = if (cfg.sceneTriggerMode == "PREVIEW") {
            currentPreviewScene.ifEmpty { currentProgramScene }
        } else {
            currentProgramScene
        }

        binding.tvStatus.text = cameraController.statusText
        binding.tvObs.text = if (obsConnected) {
            "OBS: ${activeScene.ifEmpty { "OK" }} (${cfg.sceneTriggerMode})"
        } else {
            "OBS: $obsStatus"
        }
        binding.tvZoom.text = String.format(Locale.US, "%.2fx | %s %dfps %dM",
            cameraController.currentZoom, cfg.videoCodec, cfg.fps, cfg.bitrateMbps)
        binding.tvUrls.text = "Dock: http://$ip:${cfg.webPort}/dock  |  Config: http://$ip:${cfg.webPort}/config  |  ${cfg.streamProtocol} -> ${cfg.obsHost}:${cfg.srtPort}"

        val streaming = cameraController.isStreamActive
        binding.btnStreamToggle.text = if (streaming) "PARAR STREAM" else "INICIAR STREAM"
        binding.btnStreamToggle.setBackgroundColor(
            ContextCompat.getColor(this, if (streaming) R.color.accent_red else R.color.accent_green)
        )
        binding.statusDot.setBackgroundColor(
            ContextCompat.getColor(this, if (streaming) R.color.accent_red else R.color.text_secondary)
        )
    }

    private fun applyPresetIfMatches(sceneName: String, isProgram: Boolean) {
        val trigger = currentConfig.sceneTriggerMode
        val shouldApply = (trigger == "PROGRAM" && isProgram) || (trigger == "PREVIEW" && !isProgram)
        if (!shouldApply) return

        val preset = presets[sceneName.trim()] ?: return
        cameraController.applyPreset(preset)
    }

    // ObsWebSocketClient.Listener
    override fun onObsConnectionStateChanged(connected: Boolean, status: String) {
        obsConnected = connected
        obsStatus = status
        runOnUiThread { refreshUi() }
    }

    override fun onSceneListUpdated(scenes: List<String>) {
        obsScenes = scenes
    }

    override fun onSceneChanged(sceneName: String, isProgram: Boolean) {
        if (isProgram) {
            currentProgramScene = sceneName
        } else {
            currentPreviewScene = sceneName
        }
        applyPresetIfMatches(sceneName, isProgram)
        runOnUiThread { refreshUi() }
    }

    // ControlWebServer.ApiHandler
    override fun getConfig(): AppConfig = currentConfig

    override fun getPresets(): Map<String, ScenePreset> = presets

    override fun getTelemetry(): DeviceTelemetry {
        val (battery, tempC) = cameraController.getBatteryStats()
        return DeviceTelemetry(
            streaming = cameraController.isStreamActive,
            statusText = cameraController.statusText,
            obsConnected = obsConnected,
            obsStatus = obsStatus,
            currentProgramScene = currentProgramScene,
            currentPreviewScene = currentPreviewScene,
            obsScenes = obsScenes,
            currentZoom = cameraController.currentZoom,
            minZoom = cameraController.minZoom,
            maxZoom = cameraController.maxZoom,
            aeLocked = cameraController.aeLocked,
            awbLocked = cameraController.awbLocked,
            afLocked = cameraController.afLocked,
            bitrateKbps = cameraController.bitrateKbps,
            actualFps = cameraController.actualFps,
            droppedFrames = cameraController.droppedFrames,
            cacheItems = cameraController.cacheItems,
            batteryPct = battery,
            tempC = tempC,
            ipAddress = cameraController.getLocalIpAddress(),
            cameraInfo = cameraController.cameraDiagnostics,
            activeCameraMode = cameraController.activeCameraMode
        )
    }

    override fun onSetZoom(zoom: Float): Float = cameraController.applyZoom(zoom)

    override fun onSetLocks(ae: Boolean?, awb: Boolean?, af: Boolean?) {
        if (ae != null) cameraController.setExposureLock(ae)
        if (awb != null) cameraController.setWhiteBalanceLock(awb)
        if (af != null) cameraController.setFocusLock(af)
    }

    override fun onSetStream(start: Boolean): Boolean {
        return if (start) {
            cameraController.startStream(currentConfig)
        } else {
            cameraController.stopStream()
            true
        }
    }

    override fun onSavePreset(sceneName: String, preset: ScenePreset) {
        presets = repo.savePreset(sceneName, preset)
        runOnUiThread { refreshUi() }
    }

    override fun onDeletePreset(sceneName: String) {
        presets = repo.deletePreset(sceneName)
        runOnUiThread { refreshUi() }
    }

    override fun onUpdateConfig(config: AppConfig) {
        val previous = currentConfig
        repo.saveConfig(config)
        currentConfig = config

        val obsChanged = config.obsHost != previous.obsHost ||
            config.obsPort != previous.obsPort ||
            config.obsPassword != previous.obsPassword
        if (obsChanged) {
            obsClient.connect(config.obsHost, config.obsPort, config.obsPassword)
        }

        val webChanged = config.webPort != previous.webPort
        if (webChanged) {
            runOnUiThread { startWebServer(config.webPort) }
        }

        val cameraNeedsReload = config.cameraId != previous.cameraId ||
            config.videoCodec != previous.videoCodec ||
            config.bitrateMbps != previous.bitrateMbps ||
            config.fps != previous.fps ||
            config.iFrameIntervalSec != previous.iFrameIntervalSec

        val streamNeedsRestart = cameraController.isStreamActive && (
            config.obsHost != previous.obsHost ||
                config.srtPort != previous.srtPort ||
                config.srtLatencyMs != previous.srtLatencyMs ||
                config.streamProtocol != previous.streamProtocol ||
                cameraNeedsReload
            )
        if (streamNeedsRestart) {
            cameraController.startStream(config)
        } else if (cameraNeedsReload) {
            cameraController.reloadCamera(config)
        }

        runOnUiThread { refreshUi() }
    }
}
