package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class RemoteRustCapabilities(
    private val worker: CoroutineScope,
    private val readIdentity: () -> Identity?,
    private val probe: suspend (Identity) -> Set<String>?,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    internal data class Identity(
        val url: HttpUrl,
        val framedHeader: String,
        val edgeHeader: Pair<String, String>?,
        val hubUrl: String = "",
        val tunnel: Tunnel? = null,
    ) {
        fun authenticate(request: Request): Request = request.newBuilder()
            .apply { edgeHeader?.let { (name, value) -> header(name, value) } }
            .header(framedHeader, "1")
            .build()
    }

    internal class Tunnel(val owner: Any, val port: Int, val isCurrent: () -> Boolean)

    private class Connection(val identity: Identity, val scope: String) {
        var snapshot: Snapshot? = null
        var pending: Deferred<Set<String>?>? = null
    }

    private data class Snapshot(val capabilities: Set<String>?, val expiresAtMs: Long)

    private val lock = Any()
    private var active: Connection? = null
    private var generation = 0L

    // Called with lock held. Returning to a previous endpoint creates a fresh scope.
    private fun current(): Connection? {
        val identity = readIdentity()
        if (identity != active?.identity) {
            active = identity?.let { Connection(it, "$SCOPE_PREFIX${++generation}") }
        }
        return active
    }

    fun scope(): String? = synchronized(lock) { current()?.scope }

    fun prewarm() {
        synchronized(lock) { current()?.let(::probeIfNeeded) }
    }

    fun hasCapability(capability: String): Boolean = synchronized(lock) {
        val connection = current() ?: return@synchronized false
        probeIfNeeded(connection)
        val snapshot = connection.snapshot?.takeIf { nowMs() < it.expiresAtMs }
        capability in snapshot?.capabilities.orEmpty()
    }

    fun canAttempt(scope: String, capability: String): Boolean = synchronized(lock) {
        val connection = current()?.takeIf { it.scope == scope } ?: return@synchronized false
        val snapshot = connection.snapshot?.takeIf { nowMs() < it.expiresAtMs }
        if (snapshot != null && snapshot.capabilities != null) return@synchronized capability in snapshot.capabilities
        probeIfNeeded(connection)
        snapshot == null
    }

    private fun probeIfNeeded(connection: Connection): Deferred<Set<String>?>? {
        if (connection.snapshot?.let { nowMs() < it.expiresAtMs } == true) return null
        return connection.pending ?: worker.async {
            val capabilities = runCatching { probe(connection.identity) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            synchronized(lock) {
                connection.pending = null
                if (current() === connection) {
                    val ttl = if (capabilities != null) SUCCESS_TTL_MS else FAILURE_BACKOFF_MS
                    connection.snapshot = Snapshot(capabilities, nowMs() + ttl)
                }
            }
            capabilities
        }.also { connection.pending = it }
    }

    suspend fun authorize(request: Request, scope: String, capability: String): Request {
        val pending = synchronized(lock) { probeIfNeeded(requireConnection(scope, request.url)) }
        pending?.await()
        return synchronized(lock) {
            val selected = requireConnection(scope, request.url)
            if (capability !in selected.snapshot?.capabilities.orEmpty()) {
                throw IOException("远端 Rust Bridge 未声明所需服务能力。")
            }
            selected.identity.authenticate(request)
        }
    }

    private fun requireConnection(scope: String, url: HttpUrl): Connection {
        val connection = current()?.takeIf { it.scope == scope }
            ?: throw IOException("远端 Rust Bridge 配置已切换，请重试。")
        val endpoint = connection.identity.url
        if (url.scheme != endpoint.scheme || url.host != endpoint.host || url.port != endpoint.port) {
            throw IOException("远端 Rust Bridge 请求地址已切换，请重试。")
        }
        return connection
    }

    companion object {
        const val SCOPE_PREFIX = "remote-rust:"
        private const val SUCCESS_TTL_MS = 30_000L
        private const val FAILURE_BACKOFF_MS = 10_000L

        @Volatile
        var tunnel: Tunnel? = null

        private val client by lazy {
            SharedHttpClient.root.newBuilder()
                .callTimeout(3, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
        }

        val instance = RemoteRustCapabilities(
            worker = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            readIdentity = {
                val url = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                if (!AuthPreferences.isRemoteEndpoint() || url == null ||
                    url.username.isNotEmpty() || url.password.isNotEmpty() ||
                    url.query != null || url.fragment != null
                ) {
                    null
                } else {
                    val needsTunnel = AuthPreferences.currentRemoteTunnel && AuthPreferences.isLoopbackHost(url.host)
                    val binding = tunnel?.takeIf { needsTunnel && it.port == url.port && it.isCurrent() }
                    if (needsTunnel && binding == null) null else Identity(
                        url,
                        AuthPreferences.currentFramedHeader,
                        AuthPreferences.edgeHeader(),
                        AuthPreferences.currentHubUrl,
                        binding,
                    )
                }
            },
            probe = { identity ->
                val url = identity.url.newBuilder().encodedPath("/api/status").build()
                val request = identity.authenticate(Request.Builder().url(url).get().build())
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) null
                    else parseCapabilities(response.peekBody(64L * 1024).string())
                }
            },
        )

        internal fun parseCapabilities(body: String): Set<String>? {
            val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            if (root["status"] != JsonPrimitive("ok") || root["backend"] != JsonPrimitive("rust")) return null
            val capabilities = root["capabilities"] as? JsonArray ?: return emptySet()
            return capabilities.mapNotNullTo(mutableSetOf()) {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }
                    ?.content?.trim()?.takeIf(String::isNotEmpty)
            }
        }
    }
}
