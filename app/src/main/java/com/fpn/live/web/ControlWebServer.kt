package com.fpn.live.web

import android.content.Context
import android.util.Log
import com.fpn.live.model.AppConfig
import com.fpn.live.model.DeviceTelemetry
import com.fpn.live.model.ScenePreset
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

class ControlWebServer(
    private val context: Context,
    port: Int,
    private val handler: ApiHandler
) : NanoHTTPD(port) {

    interface ApiHandler {
        fun getConfig(): AppConfig
        fun getPresets(): Map<String, ScenePreset>
        fun getTelemetry(): DeviceTelemetry
        fun onSetZoom(zoom: Float): Float
        fun onSetLocks(ae: Boolean?, awb: Boolean?, af: Boolean?)
        fun onSetStream(start: Boolean): Boolean
        fun onSavePreset(sceneName: String, preset: ScenePreset)
        fun onDeletePreset(sceneName: String)
        fun onUpdateConfig(config: AppConfig)
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        val method = session.method

        return try {
            when {
                method == Method.OPTIONS -> corsOk()
                method == Method.GET && uri == "/dock" -> serveAsset("web/dock.html", "text/html; charset=utf-8")
                method == Method.GET && (uri == "/" || uri == "/config") -> serveAsset("web/config.html", "text/html; charset=utf-8")
                method == Method.GET && uri == "/api/status" -> jsonResponse(buildStatusJson())
                method == Method.POST && uri == "/api/zoom" -> handleZoom(session)
                method == Method.POST && uri == "/api/locks" -> handleLocks(session)
                method == Method.POST && uri == "/api/stream" -> handleStream(session)
                method == Method.POST && uri == "/api/preset/save" -> handleSavePreset(session)
                method == Method.POST && uri == "/api/preset/delete" -> handleDeletePreset(session)
                method == Method.POST && uri == "/api/config" -> handleUpdateConfig(session)
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found: $uri")
            }
        } catch (e: Exception) {
            Log.e(TAG, "HTTP error on $method $uri", e)
            jsonResponse(
                JSONObject().put("ok", false).put("error", e.message ?: "internal error"),
                Response.Status.INTERNAL_ERROR
            )
        }
    }

    private fun handleZoom(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val zoom = body.optDouble("zoom", 1.0).toFloat()
        val applied = handler.onSetZoom(zoom)
        return jsonResponse(JSONObject().put("ok", true).put("zoom", applied.toDouble()))
    }

    private fun handleLocks(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val ae = if (body.has("aeLocked")) body.optBoolean("aeLocked") else null
        val awb = if (body.has("awbLocked")) body.optBoolean("awbLocked") else null
        val af = if (body.has("afLocked")) body.optBoolean("afLocked") else null
        handler.onSetLocks(ae, awb, af)
        return jsonResponse(JSONObject().put("ok", true))
    }

    private fun handleStream(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val start = body.optBoolean("start", false)
        val ok = handler.onSetStream(start)
        return jsonResponse(JSONObject().put("ok", ok))
    }

    private fun handleSavePreset(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val sceneName = body.optString("sceneName").trim()
        if (sceneName.isEmpty()) {
            return jsonResponse(
                JSONObject().put("ok", false).put("error", "sceneName obrigatório"),
                Response.Status.BAD_REQUEST
            )
        }
        val telemetry = handler.getTelemetry()
        val preset = ScenePreset(
            zoom = body.optDouble("zoom", telemetry.currentZoom.toDouble()).toFloat(),
            aeLock = body.optBoolean("aeLock", telemetry.aeLocked),
            awbLock = body.optBoolean("awbLock", telemetry.awbLocked),
            afLock = body.optBoolean("afLock", telemetry.afLocked)
        )
        handler.onSavePreset(sceneName, preset)
        return jsonResponse(JSONObject().put("ok", true).put("sceneName", sceneName))
    }

    private fun handleDeletePreset(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val sceneName = body.optString("sceneName").trim()
        if (sceneName.isEmpty()) {
            return jsonResponse(
                JSONObject().put("ok", false).put("error", "sceneName obrigatório"),
                Response.Status.BAD_REQUEST
            )
        }
        handler.onDeletePreset(sceneName)
        return jsonResponse(JSONObject().put("ok", true))
    }

    private fun handleUpdateConfig(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val cur = handler.getConfig()
        val updated = AppConfig(
            obsHost = body.optString("obsHost", cur.obsHost).trim(),
            obsPort = body.optInt("obsPort", cur.obsPort).coerceIn(1, 65535),
            obsPassword = if (body.has("obsPassword")) body.optString("obsPassword") else cur.obsPassword,
            srtPort = body.optInt("srtPort", cur.srtPort).coerceIn(1024, 65535),
            srtLatencyMs = body.optInt("srtLatencyMs", cur.srtLatencyMs).coerceIn(40, 2000),
            webPort = body.optInt("webPort", cur.webPort).coerceIn(1024, 65535),
            videoCodec = body.optString("videoCodec", cur.videoCodec).uppercase().let {
                if (it == "H265" || it == "HEVC") "H265" else "H264"
            },
            bitrateMbps = body.optInt("bitrateMbps", cur.bitrateMbps).coerceIn(2, 40),
            fps = if (body.optInt("fps", cur.fps) == 30) 30 else 60,
            iFrameIntervalSec = body.optInt("iFrameIntervalSec", cur.iFrameIntervalSec).coerceIn(1, 4),
            sceneTriggerMode = body.optString("sceneTriggerMode", cur.sceneTriggerMode).uppercase().let {
                if (it == "PREVIEW") "PREVIEW" else "PROGRAM"
            },
            cameraId = body.optString("cameraId", cur.cameraId).trim().ifEmpty { "AUTO" },
            streamProtocol = body.optString("streamProtocol", cur.streamProtocol).uppercase().let {
                if (it == "UDP") "UDP" else "SRT"
            }
        )
        handler.onUpdateConfig(updated)
        return jsonResponse(JSONObject().put("ok", true).put("restartRequired", updated.webPort != cur.webPort))
    }

    private fun buildStatusJson(): JSONObject {
        val t = handler.getTelemetry()
        val cfg = handler.getConfig()
        val presets = handler.getPresets()

        val presetsJson = JSONObject()
        presets.forEach { (scene, p) ->
            presetsJson.put(
                scene,
                JSONObject()
                    .put("zoom", p.zoom.toDouble())
                    .put("aeLock", p.aeLock)
                    .put("awbLock", p.awbLock)
                    .put("afLock", p.afLock)
            )
        }

        val configJson = JSONObject()
            .put("obsHost", cfg.obsHost)
            .put("obsPort", cfg.obsPort)
            .put("obsPasswordSet", cfg.obsPassword.isNotEmpty())
            .put("srtPort", cfg.srtPort)
            .put("srtLatencyMs", cfg.srtLatencyMs)
            .put("webPort", cfg.webPort)
            .put("videoCodec", cfg.videoCodec)
            .put("bitrateMbps", cfg.bitrateMbps)
            .put("fps", cfg.fps)
            .put("iFrameIntervalSec", cfg.iFrameIntervalSec)
            .put("sceneTriggerMode", cfg.sceneTriggerMode)
            .put("cameraId", cfg.cameraId)
            .put("streamProtocol", cfg.streamProtocol)
            .put("srtUrl", cfg.buildStreamUrl())
            .put("obsListenerUrl", cfg.buildObsListenerHint())

        return JSONObject()
            .put("streaming", t.streaming)
            .put("statusText", t.statusText)
            .put("obsConnected", t.obsConnected)
            .put("obsStatus", t.obsStatus)
            .put("currentProgramScene", t.currentProgramScene)
            .put("currentPreviewScene", t.currentPreviewScene)
            .put("obsScenes", JSONArray(t.obsScenes))
            .put("currentZoom", t.currentZoom.toDouble())
            .put("minZoom", t.minZoom.toDouble())
            .put("maxZoom", t.maxZoom.toDouble())
            .put("aeLocked", t.aeLocked)
            .put("awbLocked", t.awbLocked)
            .put("afLocked", t.afLocked)
            .put("bitrateKbps", t.bitrateKbps)
            .put("actualFps", t.actualFps)
            .put("droppedFrames", t.droppedFrames)
            .put("cacheItems", t.cacheItems)
            .put("batteryPct", t.batteryPct)
            .put("tempC", t.tempC.toDouble())
            .put("ipAddress", t.ipAddress)
            .put("cameraInfo", t.cameraInfo)
            .put("activeCameraMode", t.activeCameraMode)
            .put("config", configJson)
            .put("presets", presetsJson)
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"] ?: "{}"
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    private fun serveAsset(path: String, mimeType: String): Response {
        val text = context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val res = newFixedLengthResponse(Response.Status.OK, mimeType, text)
        addCors(res)
        return res
    }

    private fun jsonResponse(json: JSONObject, status: Response.Status = Response.Status.OK): Response {
        val res = newFixedLengthResponse(status, "application/json; charset=utf-8", json.toString())
        addCors(res)
        return res
    }

    private fun corsOk(): Response {
        val res = newFixedLengthResponse(Response.Status.OK, "text/plain", "")
        addCors(res)
        return res
    }

    private fun addCors(res: Response) {
        res.addHeader("Access-Control-Allow-Origin", "*")
        res.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        res.addHeader("Access-Control-Allow-Headers", "Content-Type")
        res.addHeader("Cache-Control", "no-store")
    }

    companion object {
        private const val TAG = "ControlWebServer"
    }
}
