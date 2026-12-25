package com.airdive.agent.live

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GeminiLiveClient(
    private val listener: Listener
) {
    interface Listener {
        fun onConnected()
        fun onSetupComplete()
        fun onEvent(event: GeminiLiveProtocol.ServerEvent)
        fun onClosed(code: Int, reason: String)
        fun onFailure(error: Throwable, detail: String, httpCode: Int?)
    }

    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    private val isReady = AtomicBoolean(false)
    private val generation = AtomicInteger(0)

    fun connect(apiKey: String, setupConfig: GeminiLiveProtocol.SetupConfig) {
        val myGen = generation.incrementAndGet()
        closeCurrentSocketOnly()

        val url = GeminiLiveProtocol.buildWebSocketUrl(apiKey)
        val request = Request.Builder().url(url).build()

        val closedReported = AtomicBoolean(false)

        webSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (generation.get() != myGen) {
                    ws.close(1000, null)
                    return
                }
                listener.onConnected()
                val setupJson = GeminiLiveProtocol.buildSetupMessage(setupConfig)
                ws.send(setupJson)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (generation.get() != myGen) return
                handleIncomingJson(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (generation.get() != myGen) return
                handleIncomingJson(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (generation.get() != myGen) return
                isReady.set(false)
                ws.close(1000, null)
                if (closedReported.compareAndSet(false, true)) {
                    listener.onClosed(code, reason)
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (generation.get() != myGen) return
                isReady.set(false)
                if (closedReported.compareAndSet(false, true)) {
                    listener.onClosed(code, reason)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (generation.get() != myGen) return
                isReady.set(false)
                val body = try {
                    response?.body?.string()?.take(300)
                } catch (_: Exception) {
                    null
                }
                val detail = buildString {
                    append(t.message ?: "Socket error")
                    if (response != null) {
                        append(" (HTTP ${response.code})")
                    }
                    if (!body.isNullOrBlank()) {
                        append(": $body")
                    }
                }
                listener.onFailure(t, detail, response?.code)
            }
        })
    }

    private fun handleIncomingJson(raw: String) {
        try {
            val events = GeminiLiveProtocol.parseServerMessage(raw)
            for (event in events) {
                if (event is GeminiLiveProtocol.ServerEvent.SetupComplete) {
                    isReady.set(true)
                    listener.onSetupComplete()
                } else {
                    listener.onEvent(event)
                }
            }
        } catch (e: Exception) {
            listener.onFailure(e, "Failed to parse Gemini Live message: ${e.message}", null)
        }
    }

    fun isSessionReady(): Boolean = isReady.get() && webSocket != null

    /**
     * Drops stale audio chunks only if mobile uplink is severely congested (>256 KB queued)
     * so voice stays real-time without crashing the socket.
     */
    fun sendAudioChunk(base64Pcm16k: String): Boolean {
        val ws = webSocket ?: return false
        if (!isReady.get()) return false
        if (ws.queueSize() > MAX_AUDIO_QUEUE_BYTES) return false
        return ws.send(GeminiLiveProtocol.buildAudioInputMessage(base64Pcm16k))
    }

    /**
     * Skips non-essential background video frames whenever mobile uplink has >96 KB queued,
     * while priority post-action frames use a 384 KB cap so Gemini never misses a post-tap screen on 4G.
     */
    fun sendVideoFrame(base64Jpeg: String, priority: Boolean = false): Boolean {
        val ws = webSocket ?: return false
        if (!isReady.get()) return false
        val limit = if (priority) MAX_PRIORITY_VIDEO_QUEUE_BYTES else MAX_VIDEO_QUEUE_BYTES
        if (ws.queueSize() > limit) return false
        return ws.send(GeminiLiveProtocol.buildVideoFrameMessage(base64Jpeg))
    }

    fun sendText(text: String): Boolean {
        if (!isSessionReady()) return false
        return webSocket?.send(GeminiLiveProtocol.buildTextInputMessage(text)) == true
    }

    fun sendToolResponse(id: String, name: String, result: JSONObject): Boolean {
        if (!isSessionReady()) return false
        return webSocket?.send(GeminiLiveProtocol.buildToolResponseMessage(id, name, result)) == true
    }

    fun disconnect() {
        generation.incrementAndGet()
        closeCurrentSocketOnly()
    }

    private fun closeCurrentSocketOnly() {
        isReady.set(false)
        val ws = webSocket
        webSocket = null
        try {
            ws?.close(1000, "Session ended")
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val MAX_VIDEO_QUEUE_BYTES = 96_000L
        private const val MAX_PRIORITY_VIDEO_QUEUE_BYTES = 384_000L
        private const val MAX_AUDIO_QUEUE_BYTES = 256_000L
    }
}
