package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** Routes the supported Agent paths in isolated previews. The Go process remains the upstream. */
object RustBridgeRelay {
    object CodexAccountRequest
    private class Relay(val go: HttpUrl, val session: RustLocalBridge.Session, val openCodeEndpoint: File?) {
        val target = session.baseUrl.toHttpUrl()
    }

    @Volatile private var previewEnabled = false
    private val active = AtomicReference<Relay?>()

    fun configurePreview(enabled: Boolean) {
        previewEnabled = enabled
    }

    private val probeClient by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false).build()
    }

    private fun enabled(context: Context): Boolean =
        previewEnabled && !AuthPreferences.currentRemoteMode && RustLocalBridge.packaged(context)

    internal fun newOpenCodeEndpoint(context: Context): File? {
        if (!enabled(context)) return null
        return try {
            Files.createTempDirectory(context.cacheDir.toPath(), "opencode-upstream-")
                .resolve("endpoint.json").toFile()
        } catch (failure: java.io.IOException) {
            Log.w("RustBridgeRelay", "Could not prepare the OpenCode endpoint handoff", failure)
            null
        }
    }

    internal fun removeOpenCodeEndpoint(file: File) {
        file.delete()
        file.parentFile?.delete()
    }

    internal suspend fun monitorPreview(context: Context, goUrl: String, endpoint: File?) {
        if (!enabled(context)) return
        val go = goUrl.toHttpUrlOrNull()?.takeIf {
            it.scheme == "http" && it.host in setOf("localhost", "127.0.0.1") && it.encodedPath == "/"
        } ?: return
        var relay: Relay? = null
        try {
            while (enabled(context)) {
                currentCoroutineContext().ensureActive()
                val current = relay
                if (current != null && !upstreamReady(current)) {
                    close(current)
                    relay = null
                }
                if (relay == null) {
                    try {
                        relay = start(context, go, endpoint)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w("RustBridgeRelay", "Preview relay could not attach to the Go bridge", failure)
                    }
                }
                delay(5_000)
            }
        } finally {
            relay?.let(::close)
        }
    }

    private fun start(context: Context, go: HttpUrl, endpoint: File?): Relay {
        val token = File.createTempFile("go-relay-", ".token", context.cacheDir)
        val session = try {
            token.writeText(AuthPreferences.getInstance(context).getSecurityTokenSync())
            RustLocalBridge.start(
                context, opencodeEndpointFile = endpoint,
                legacyGo = RustLocalBridge.LegacyGoUpstream(go.port, token)
            )
        } finally {
            token.delete()
        }
        val relay = Relay(go, session, endpoint)
        active.getAndSet(relay)?.let(::close)
        return relay
    }

    private fun upstreamReady(relay: Relay): Boolean {
        if (!relay.session.isAlive) return false
        val request = Request.Builder().url("${relay.session.baseUrl}/api/bridge/upstream")
            .header(relay.session.authHeaderName, "1").build()
        return runCatching { probeClient.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)
    }

    private fun close(relay: Relay) {
        active.compareAndSet(relay, null)
        try {
            relay.session.close()
        } catch (failure: java.io.IOException) {
            Log.w("RustBridgeRelay", "Could not close the Rust bridge pipe", failure)
        }
    }

    fun route(request: Request): Request? {
        if (!previewEnabled || AuthPreferences.currentRemoteMode) return null
        val relay = active.get() ?: return null
        val url = request.url
        if (!relay.session.isAlive || url.scheme != relay.go.scheme ||
            url.host != relay.go.host || url.port != relay.go.port || !supportedPath(url.encodedPath, relay.openCodeEndpoint)
        ) return null
        val target = url.newBuilder().host(relay.target.host).port(relay.target.port)
        if (url.encodedPath == "/api/codex/rpc" &&
            request.tag(CodexAccountRequest::class.java) != null
        ) {
            target.encodedPath("/api/codex/account/rpc")
        }
        val rewritten = request.newBuilder().url(target.build())
        if (url.encodedPath == "/api/server/info") {
            rewritten.header("Host", "${relay.go.host}:${relay.go.port}")
        } else {
            rewritten.removeHeader("Host")
        }
        return rewritten
            .removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization")
            .removeHeader("Cookie")
            .header(relay.session.authHeaderName, "1")
            .build()
    }

    private fun supportedPath(path: String, openCodeEndpoint: File?): Boolean {
        if (path == "/api/opencode/x" || path.startsWith("/api/opencode/x/")) {
            // Choose the route before dispatch. Go handles a cold start if no endpoint is published.
            return openCodeEndpoint?.let { it.isFile && it.length() > 0 } == true
        }
        return when (path) {
            "/ws", "/api/status", "/api/server/info", "/api/agy/accounts", "/api/agy/hub/diag",
            "/api/codex/status", "/api/codex/rpc", "/api/codex/requests",
            "/api/codex/turns-meta", "/api/codex/ws",
            "/api/claude/status", "/api/claude/usage", "/api/claude/sessions",
            "/api/claude/session", "/api/claude/voice" -> true
            else -> path.startsWith("/api/agy/accounts/") ||
                path.startsWith("/api/auth/") ||
                path.startsWith("/api/codex/requests/") ||
                path.startsWith("/api/claude/auth/") ||
                path.startsWith("/api/claude/sessions/")
        }
    }
}
