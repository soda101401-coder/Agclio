package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** Routes the supported Agent paths in isolated previews. The Go process remains the upstream. */
object RustBridgeRelay {
    private class Relay(val go: HttpUrl, val session: RustLocalBridge.Session) {
        val target = session.baseUrl.toHttpUrl()
    }

    @Volatile private var previewEnabled = false
    private val active = AtomicReference<Relay?>()

    fun configurePreview(enabled: Boolean) {
        previewEnabled = enabled
    }

    /** Called by the Go bridge observer on its worker thread after Go has passed health checks. */
    internal fun openPreview(context: Context, goUrl: String): AutoCloseable? {
        if (!previewEnabled || AuthPreferences.currentRemoteMode || !RustLocalBridge.packaged(context)) return null
        val go = goUrl.toHttpUrlOrNull()?.takeIf {
            it.scheme == "http" && it.host in setOf("localhost", "127.0.0.1") && it.encodedPath == "/"
        } ?: return null
        val token = File.createTempFile("go-relay-", ".token", context.cacheDir)
        val session = try {
            token.writeText(AuthPreferences.getInstance(context).getSecurityTokenSync())
            RustLocalBridge.start(context, legacyGo = RustLocalBridge.LegacyGoUpstream(go.port, token))
        } finally {
            token.delete()
        }
        val relay = Relay(go, session)
        active.getAndSet(relay)?.session?.close()
        return AutoCloseable {
            active.compareAndSet(relay, null)
            session.close()
        }
    }

    fun route(request: Request): Request? {
        if (!previewEnabled || AuthPreferences.currentRemoteMode) return null
        val relay = active.get() ?: return null
        val url = request.url
        if (!relay.session.isAlive || url.scheme != relay.go.scheme ||
            url.host != relay.go.host || url.port != relay.go.port || !supportedPath(url.encodedPath)
        ) return null
        val target = url.newBuilder().host(relay.target.host).port(relay.target.port).build()
        return request.newBuilder()
            .url(target)
            .removeHeader(AuthPreferences.currentFramedHeader)
            .removeHeader("Authorization")
            .removeHeader("Cookie")
            .removeHeader("Host")
            .header(relay.session.authHeaderName, "1")
            .build()
    }

    private fun supportedPath(path: String): Boolean = when (path) {
        "/ws", "/api/agy/accounts", "/api/agy/hub/diag",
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
