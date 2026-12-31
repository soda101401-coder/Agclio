package com.agclio.data.local

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/** Existing Rust /ws envelopes wake the serial video worker; no polling or separate MCP transport. */
fun RustLocalBridge.Session.videoJobEvents() = callbackFlow {
    check(isAlive)
    val request = Request.Builder().url(baseUrl.trimEnd('/') + "/ws")
        .header(authHeaderName, "1").build()
    val socket = RustLocalBridge.localWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching { JSONObject(text) }.getOrNull() ?: return
            when (event.optString("type")) {
                "connected", "WsResyncRequired",
                "video.export.requested", "video.export.cancelled",
                "video.frames.requested", "video.frames.cancelled",
                "video.voiceover.requested", "video.voiceover.cancelled",
                "video.transcribe.requested", "video.transcribe.cancelled",
                "video.activity.updated", "video.plan.updated" ->
                    if (!trySend(event).isSuccess) close(IllegalStateException("Video event consumer unavailable"))
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            close()
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { close() }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { close(t) }
    })
    awaitClose { if (!socket.close(1000, null)) socket.cancel() }
}
