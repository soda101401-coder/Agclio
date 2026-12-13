package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * A concrete, pinned Rust session. No reconnect may start another process.
 * A failed/retired binding is never interchangeable with a Go session.
 */
class RustClaudeSessionBinding internal constructor(
    private val context: Context,
    internal val host: RustLocalBridge.Session,
    val id: String,
    val generation: Long,
    internal val runtime: RuntimeEnvironmentIdentity,
    private val startSequence: Long
) {
    fun isCurrent(): Boolean = !AuthPreferences.isRemoteEndpoint() &&
        RustClaudeRuntime.ownsBinding(context, this) && LocalServerManager.isCurrentRustHost(host)

    private fun requireCurrent() {
        check(isCurrent()) { "Claude Rust binding was retired; explicitly reopen the session." }
    }

    suspend fun history(full: Boolean): String = withContext(Dispatchers.IO) {
        requireCurrent()
        host.call("/api/local/claude/$id/history?generation=$generation&full=$full").also {
            requireCurrent()
        }.toString()
    }

    suspend fun control(operation: String): String = withContext(Dispatchers.IO) {
        require(operation in setOf("stop", "restart"))
        requireCurrent()
        host.call("/api/local/claude/$id/$operation", JSONObject().put("generation", generation)).also {
            requireCurrent()
        }.toString()
    }

    /** Raw native control reply, resolved by the existing Rust session. */
    suspend fun requestControl(request: JSONObject, timeoutMs: Long): JSONObject = withContext(Dispatchers.IO) {
        requireCurrent()
        host.call("/api/local/claude/$id/control",
            JSONObject().put("generation", generation).put("request", request).put("timeout_ms", timeoutMs),
            (timeoutMs + 999) / 1000 + 15
        ).also { requireCurrent() }
    }

    fun connect(since: Long, listener: WebSocketListener): WebSocket {
        requireCurrent()
        // -1 is the legacy no-replay sentinel. For a fresh Rust generation
        // use its captured initial sequence; later cursors must be exact.
        val cursor = if (since < 0) startSequence else since
        val request = Request.Builder()
            .url(host.baseUrl + "/api/local/claude/$id/socket?generation=$generation&since=$cursor")
            .header(host.authHeaderName, "1")
            .build()
        return socketClient.newWebSocket(request, listener)
    }

    companion object {
        private val socketClient by lazy {
            SharedHttpClient.root.newBuilder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false)
                .readTimeout(0, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
        }
    }
}
