package ai.antigem.data.agent.opencode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.net.URLEncoder

/** Official v2 PTY wire protocol: UTF-8 terminal data, NUL-prefixed cursor metadata,
 * one-use connect ticket. This is a fixed offline fixture, never a general tool executor. */
internal object OpenCodeNativePtyTransport {
    val fixture = """
        test -t 0 && test -t 1 || exit 9
        stty -echo || exit 9
        printf 'agclio-ready\n'
        while IFS= read -r line; do
            case "${'$'}line" in
                size) stty size ;;
                quit) exit 23 ;;
                *) printf 'reply:%s\n' "${'$'}line" ;;
            esac
        done
        exit 9
    """.trimIndent()

    fun cursor(bytes: ByteString): Long? {
        if (bytes.size < 2 || bytes.size > 1024 || bytes[0] != 0.toByte()) return null
        val obj = runCatching { Json.parseToJsonElement(bytes.substring(1).utf8()) }.getOrNull() as? JsonObject
        return (obj?.get("cursor") as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    }

    suspend fun inspect(id: String, directory: String,
        call: suspend (String, String, JsonObject?) -> JsonElement,
        connect: suspend (String, WebSocketListener) -> WebSocket): Boolean {
        val query = "?location%5Bdirectory%5D=" + URLEncoder.encode(directory, "UTF-8")
        val token = call("POST", "/pty/$id/connect-token$query", buildJsonObject {})
        val data = (token as? JsonObject)?.get("data") as? JsonObject ?: return false
        val ticket = (data["ticket"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        if (ticket.isBlank() || ticket.length > 4096) return false
        val output = StringBuilder()
        val lock = Any()
        val attached = CompletableDeferred<Boolean>()
        val overflow = java.util.concurrent.atomic.AtomicBoolean(false)
        val closed = CompletableDeferred<Int>()
        val listener = object : WebSocketListener() {
            private fun append(text: String) = synchronized(lock) {
                if (output.length + text.length <= 16384) output.append(text)
                else { overflow.set(true); attached.complete(false) }
                Unit
            }
            override fun onMessage(webSocket: WebSocket, text: String) { append(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size > 0 && bytes[0] == 0.toByte()) attached.complete(cursor(bytes) != null)
                else append(bytes.utf8())
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                attached.complete(false)
                closed.complete(code)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                attached.complete(false)
                closed.complete(-1)
            }
        }
        val socket = connect(ticket, listener)
        suspend fun contains(vararg expected: String): Boolean = withTimeoutOrNull(3500) {
            while (!synchronized(lock) { expected.all { output.contains(it) } }) {
                if (closed.isCompleted || overflow.get()) return@withTimeoutOrNull false
                delay(25)
            }
            !overflow.get()
        } ?: false
        try {
            if (withTimeoutOrNull(3500) { attached.await() } != true || !contains("agclio-ready")) return false
            if (!socket.send("text\n") || !socket.send("binary\n".encodeUtf8()) ||
                !contains("reply:text", "reply:binary")) return false
            call("PUT", "/pty/$id$query", buildJsonObject {
                put("size", buildJsonObject { put("rows", 31); put("cols", 93) })
            })
            if (!socket.send("size\n") || !contains("31 93")) return false
            if (!socket.send("quit\n")) return false
            return withTimeoutOrNull(3500) { closed.await() } == 1000 && !overflow.get()
        } finally {
            socket.cancel()
        }
    }
}
