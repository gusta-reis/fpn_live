package com.fpn.live.data

import android.content.Context
import com.fpn.live.model.AppConfig
import com.fpn.live.model.ScenePreset
import org.json.JSONObject

class ConfigRepository(context: Context) {

    private val prefs = context.getSharedPreferences("fpn_live_prefs", Context.MODE_PRIVATE)

    fun loadConfig(): AppConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return AppConfig()
        return try {
            val json = JSONObject(raw)
            AppConfig(
                obsHost = json.optString("obsHost", "192.168.0.100"),
                obsPort = json.optInt("obsPort", 4455).coerceIn(1, 65535),
                obsPassword = json.optString("obsPassword", ""),
                srtPort = json.optInt("srtPort", 19350).coerceIn(1024, 65535),
                srtLatencyMs = json.optInt("srtLatencyMs", 200).coerceIn(40, 2000),
                webPort = json.optInt("webPort", 18765).coerceIn(1024, 65535),
                videoCodec = json.optString("videoCodec", "H264").uppercase().let {
                    if (it == "H265" || it == "HEVC") "H265" else "H264"
                },
                bitrateMbps = json.optInt("bitrateMbps", 15).coerceIn(2, 40),
                fps = if (json.optInt("fps", 60) == 30) 30 else 60,
                iFrameIntervalSec = json.optInt("iFrameIntervalSec", 1).coerceIn(1, 4),
                sceneTriggerMode = json.optString("sceneTriggerMode", "PROGRAM").uppercase().let {
                    if (it == "PREVIEW") "PREVIEW" else "PROGRAM"
                },
                cameraId = json.optString("cameraId", "AUTO").trim().ifEmpty { "AUTO" },
                streamProtocol = json.optString("streamProtocol", "SRT").uppercase().let {
                    if (it == "UDP") "UDP" else "SRT"
                }
            )
        } catch (_: Exception) {
            AppConfig()
        }
    }

    fun saveConfig(config: AppConfig) {
        val json = JSONObject().apply {
            put("obsHost", config.obsHost.trim())
            put("obsPort", config.obsPort.coerceIn(1, 65535))
            put("obsPassword", config.obsPassword)
            put("srtPort", config.srtPort.coerceIn(1024, 65535))
            put("srtLatencyMs", config.srtLatencyMs.coerceIn(40, 2000))
            put("webPort", config.webPort.coerceIn(1024, 65535))
            put("videoCodec", if (config.videoCodec.uppercase() == "H265") "H265" else "H264")
            put("bitrateMbps", config.bitrateMbps.coerceIn(2, 40))
            put("fps", if (config.fps == 30) 30 else 60)
            put("iFrameIntervalSec", config.iFrameIntervalSec.coerceIn(1, 4))
            put("sceneTriggerMode", if (config.sceneTriggerMode == "PREVIEW") "PREVIEW" else "PROGRAM")
            put("cameraId", config.cameraId.trim().ifEmpty { "AUTO" })
            put("streamProtocol", if (config.streamProtocol.equals("UDP", ignoreCase = true)) "UDP" else "SRT")
        }
        prefs.edit().putString(KEY_CONFIG, json.toString()).apply()
    }

    fun loadPresets(): Map<String, ScenePreset> {
        val raw = prefs.getString(KEY_PRESETS, null) ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            val result = linkedMapOf<String, ScenePreset>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val scene = keys.next()
                val obj = json.optJSONObject(scene) ?: continue
                result[scene.trim()] = ScenePreset(
                    zoom = obj.optDouble("zoom", 1.0).toFloat(),
                    aeLock = obj.optBoolean("aeLock", false),
                    awbLock = obj.optBoolean("awbLock", false),
                    afLock = obj.optBoolean("afLock", false)
                )
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun savePreset(sceneName: String, preset: ScenePreset): Map<String, ScenePreset> {
        val key = sceneName.trim()
        val mutable = loadPresets().toMutableMap()
        mutable[key] = preset
        persistPresets(mutable)
        return mutable
    }

    fun deletePreset(sceneName: String): Map<String, ScenePreset> {
        val key = sceneName.trim()
        val mutable = loadPresets().toMutableMap()
        mutable.remove(key)
        persistPresets(mutable)
        return mutable
    }

    private fun persistPresets(presets: Map<String, ScenePreset>) {
        val json = JSONObject()
        presets.forEach { (scene, preset) ->
            json.put(
                scene,
                JSONObject().apply {
                    put("zoom", preset.zoom.toDouble())
                    put("aeLock", preset.aeLock)
                    put("awbLock", preset.awbLock)
                    put("afLock", preset.afLock)
                }
            )
        }
        prefs.edit().putString(KEY_PRESETS, json.toString()).apply()
    }

    companion object {
        private const val KEY_CONFIG = "app_config_json"
        private const val KEY_PRESETS = "scene_presets_json"
    }
}
