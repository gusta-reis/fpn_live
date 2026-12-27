package com.fpn.live.obs

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

class ObsWebSocketClient(
    private val listener: Listener
) {
    interface Listener {
        fun onObsConnectionStateChanged(connected: Boolean, status: String)
        fun onSceneListUpdated(scenes: List<String>)
        fun onSceneChanged(sceneName: String, isProgram: Boolean)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var active = false
    private var host: String = ""
    private var port: Int = 4455
    private var password: String = ""
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null

    fun connect(host: String, port: Int, password: String) {
        val cleanHost = host.trim()
        this.host = cleanHost
        this.port = port
        this.password = password
        this.active = cleanHost.isNotEmpty()

        reconnectJob?.cancel()
        closeSocket()

        if (!active) {
            listener.onObsConnectionStateChanged(false, "IP do OBS não definido")
            return
        }

        openSocket()
    }

    fun disconnect() {
        active = false
        reconnectJob?.cancel()
        closeSocket()
        listener.onObsConnectionStateChanged(false, "Desconectado")
    }

    fun release() {
        disconnect()
        httpClient.dispatcher.executorService.shutdown()
    }

    private fun closeSocket() {
        try {
            webSocket?.close(1000, "Reconnect")
        } catch (_: Exception) {
        }
        webSocket = null
    }

    private fun scheduleReconnect(reason: String) {
        listener.onObsConnectionStateChanged(false, reason)
        if (!active) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(3000)
            if (active) openSocket()
        }
    }

    private fun openSocket() {
        val url = "ws://$host:$port"
        listener.onObsConnectionStateChanged(false, "Conectando em $url...")
        val request = Request.Builder().url(url).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                handleMessage(ws, text)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws === webSocket) {
                    scheduleReconnect("OBS desconectado ($code)")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws === webSocket) {
                    Log.w(TAG, "OBS WS failure: ${t.message}")
                    scheduleReconnect("Falha OBS: ${t.message ?: "rede"}")
                }
            }
        })
    }

    private fun handleMessage(ws: WebSocket, text: String) {
        try {
            val json = JSONObject(text)
            val op = json.optInt("op", -1)
            val data = json.optJSONObject("d") ?: JSONObject()

            when (op) {
                0 -> handleHello(ws, data)
                2 -> handleIdentified(ws)
                5 -> handleEvent(data)
                7 -> handleRequestResponse(data)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao processar mensagem OBS WS", e)
        }
    }

    private fun handleHello(ws: WebSocket, data: JSONObject) {
        val identifyData = JSONObject().apply {
            put("rpcVersion", 1)
            // EventSubscription::Scenes (1 << 2 = 4) | EventSubscription::Ui (1 << 10 = 1024)
            put("eventSubscriptions", 4 or 1024)
        }

        val authObj = data.optJSONObject("authentication")
        if (authObj != null) {
            if (password.isEmpty()) {
                listener.onObsConnectionStateChanged(false, "OBS exige senha WebSocket")
            }
            val salt = authObj.optString("salt")
            val challenge = authObj.optString("challenge")
            identifyData.put("authentication", buildObsAuth(password, salt, challenge))
        }

        val identify = JSONObject().apply {
            put("op", 1)
            put("d", identifyData)
        }
        ws.send(identify.toString())
    }

    private fun handleIdentified(ws: WebSocket) {
        listener.onObsConnectionStateChanged(true, "OBS conectado")
        sendRequest(ws, "GetSceneList")
        sendRequest(ws, "GetCurrentProgramScene")
        sendRequest(ws, "GetCurrentPreviewScene")
    }

    private fun handleEvent(data: JSONObject) {
        val eventType = data.optString("eventType")
        val eventData = data.optJSONObject("eventData") ?: JSONObject()

        when (eventType) {
            "CurrentProgramSceneChanged" -> {
                val scene = eventData.optString("sceneName").trim()
                if (scene.isNotEmpty()) listener.onSceneChanged(scene, true)
            }
            "CurrentPreviewSceneChanged" -> {
                val scene = eventData.optString("sceneName").trim()
                if (scene.isNotEmpty()) listener.onSceneChanged(scene, false)
            }
            "SceneListChanged" -> {
                val scenes = parseScenes(eventData.optJSONArray("scenes"))
                listener.onSceneListUpdated(scenes)
            }
        }
    }

    private fun handleRequestResponse(data: JSONObject) {
        val requestType = data.optString("requestType")
        val status = data.optJSONObject("requestStatus")
        if (status?.optBoolean("result", false) != true) return
        val responseData = data.optJSONObject("responseData") ?: JSONObject()

        when (requestType) {
            "GetSceneList" -> {
                val scenes = parseScenes(responseData.optJSONArray("scenes"))
                listener.onSceneListUpdated(scenes)
                val currentProgram = responseData.optString("currentProgramSceneName").trim()
                if (currentProgram.isNotEmpty()) listener.onSceneChanged(currentProgram, true)
                val currentPreview = responseData.optString("currentPreviewSceneName").trim()
                if (currentPreview.isNotEmpty()) listener.onSceneChanged(currentPreview, false)
            }
            "GetCurrentProgramScene" -> {
                val scene = responseData.optString("currentProgramSceneName")
                    .ifEmpty { responseData.optString("sceneName") }.trim()
                if (scene.isNotEmpty()) listener.onSceneChanged(scene, true)
            }
            "GetCurrentPreviewScene" -> {
                val scene = responseData.optString("currentPreviewSceneName")
                    .ifEmpty { responseData.optString("sceneName") }.trim()
                if (scene.isNotEmpty()) listener.onSceneChanged(scene, false)
            }
        }
    }

    private fun sendRequest(ws: WebSocket, requestType: String) {
        val payload = JSONObject().apply {
            put("op", 6)
            put("d", JSONObject().apply {
                put("requestType", requestType)
                put("requestId", UUID.randomUUID().toString())
            })
        }
        ws.send(payload.toString())
    }

    private fun parseScenes(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optString("sceneName").trim()
            if (name.isNotEmpty()) list.add(name)
        }
        // OBS returns scenes bottom-to-top; reverse for natural top-to-bottom UI order
        return list.reversed()
    }

    private fun buildObsAuth(password: String, salt: String, challenge: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val secretBytes = md.digest((password + salt).toByteArray(Charsets.UTF_8))
        val secretB64 = Base64.encodeToString(secretBytes, Base64.NO_WRAP)
        md.reset()
        val authBytes = md.digest((secretB64 + challenge).toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(authBytes, Base64.NO_WRAP)
    }

    companion object {
        private const val TAG = "ObsWebSocketClient"
    }
}
