package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The App authenticates to /ws and the controller routes; model transports never receive that credential. */
val RustPublicServices.localTeamHosts get() = LocalServerManager.teamHost.asStateFlow()

private suspend fun localTeamHost(context: Context, expected: RustLocalBridge.Session?): RustLocalBridge.Session? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val host = expected ?: LocalServerManager.ensureRustHost(context.applicationContext)
    return host.takeIf { LocalServerManager.ownsRustHostProcess(it) && "mcp-team" in it.capabilities }
}

fun RustPublicServices.localTeamEvents(host: RustLocalBridge.Session) = callbackFlow {
    check(LocalServerManager.ownsRustHostProcess(host) && "mcp-team" in host.capabilities)
    val request = Request.Builder().url(host.baseUrl.trimEnd('/') + "/ws")
        .header(host.authHeaderName, "1").build()
    val activeSocket = AtomicReference<WebSocket?>(null)
    val finished = AtomicBoolean(false)
    fun isActive(ws: WebSocket): Boolean = activeSocket.compareAndSet(null, ws) || activeSocket.get() === ws
    fun finishOnce(cause: Throwable? = null) {
        if (finished.compareAndSet(false, true)) {
            if (cause != null) close(cause) else close()
        }
    }
    val socket = RustLocalBridge.localWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isActive(webSocket)) return
            val event = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (event.optString("type") in setOf("connected", "team_mcp_request") && !trySend(event).isSuccess) {
                finishOnce(IllegalStateException("Team event consumer unavailable"))
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            webSocket.close(1000, null)
            finishOnce()
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            finishOnce()
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isActive(webSocket)) return
            finishOnce(t)
        }
    })
    activeSocket.compareAndSet(null, socket)
    awaitClose {
        finished.set(true)
        if (!socket.close(1000, null)) socket.cancel()
    }
}

internal suspend fun RustPublicServices.localTeamMcpEndpointImpl(
    context: Context,
    callerSessionId: String,
    callerToken: String,
    expectedHost: RustLocalBridge.Session?,
): RustPublicServices.TeamMcpEndpoint? {
    if (AuthPreferences.isRemoteEndpoint() || callerSessionId.isBlank() || callerToken.isBlank()) {
        return null
    }
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return null
    val session = localTeamHost(appContext, expectedHost) ?: return null
    return RustPublicServices.TeamMcpEndpoint(
        url = "${session.baseUrl.trimEnd('/')}/api/mcp/team",
        headers = linkedMapOf(
            "X-Agclio-Team-Session" to callerSessionId,
            "X-Agclio-Team-Token" to callerToken,
        ),
    )
}

internal suspend fun RustPublicServices.registerTeamMcpTokenImpl(
    context: Context,
    sessionId: String,
    token: String,
    depth: Int,
    allowSpawn: Boolean,
    expectedHost: RustLocalBridge.Session?,
): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint() || sessionId.isBlank() || token.isBlank()) {
        return@withContext false
    }
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return@withContext false
    try {
        val session = localTeamHost(appContext, expectedHost) ?: return@withContext false
        val body = JSONObject()
            .put("action", "register")
            .put("session_id", sessionId)
            .put("token", token)
            .put("depth", depth)
            .put("allow_spawn", allowSpawn)
        session.call("/api/local/team/tokens", body)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

internal suspend fun RustPublicServices.revokeTeamMcpTokenImpl(
    context: Context,
    sessionId: String,
    expectedHost: RustLocalBridge.Session?,
): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint() || sessionId.isBlank()) {
        return@withContext false
    }
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return@withContext false
    try {
        val session = localTeamHost(appContext, expectedHost) ?: return@withContext false
        val body = JSONObject()
            .put("action", "revoke")
            .put("session_id", sessionId)
        session.call("/api/local/team/tokens", body)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

internal suspend fun RustPublicServices.respondTeamMcpRequestImpl(
    context: Context,
    requestId: String,
    ok: Boolean,
    text: String,
    structured: JSONObject? = null,
    expectedHost: RustLocalBridge.Session?,
): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint() || requestId.isBlank()) {
        return@withContext false
    }
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return@withContext false
    try {
        val session = localTeamHost(appContext, expectedHost) ?: return@withContext false
        val body = JSONObject()
            .put("request_id", requestId)
            .put("ok", ok)
            .put("text", text)
            .apply {
                if (structured != null) put("structured", structured)
            }
        session.call("/api/local/team/respond", body)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

internal suspend fun RustPublicServices.listPendingTeamMcpRequestsImpl(
    context: Context,
    expectedHost: RustLocalBridge.Session?,
): List<JSONObject> = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint()) {
        return@withContext emptyList()
    }
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return@withContext emptyList()
    try {
        val session = localTeamHost(appContext, expectedHost) ?: return@withContext emptyList()
        val response = session.call("/api/local/team/pending")
        val arr = response.optJSONArray("requests") ?: return@withContext emptyList()
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(::add)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyList()
    }
}

private suspend fun localTeamControlHost(context: Context, expected: RustLocalBridge.Session?): RustLocalBridge.Session? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val host = expected ?: LocalServerManager.ensureRustHost(context.applicationContext)
    return host.takeIf { LocalServerManager.ownsRustHostProcess(it) && "team-control-v1" in it.capabilities }
}

/** Streams durable control-plane events (`team_control_event`) with `{epoch, seq}` cursors. */
fun RustPublicServices.localTeamControlEvents(host: RustLocalBridge.Session) = callbackFlow {
    check(LocalServerManager.ownsRustHostProcess(host) && "team-control-v1" in host.capabilities)
    val request = Request.Builder().url(host.baseUrl.trimEnd('/') + "/ws")
        .header(host.authHeaderName, "1").build()
    val activeSocket = AtomicReference<WebSocket?>(null)
    val finished = AtomicBoolean(false)
    fun isActive(ws: WebSocket): Boolean = activeSocket.compareAndSet(null, ws) || activeSocket.get() === ws
    fun finishOnce(cause: Throwable? = null) {
        if (finished.compareAndSet(false, true)) {
            if (cause != null) close(cause) else close()
        }
    }
    val socket = RustLocalBridge.localWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isActive(webSocket)) return
            val event = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (event.optString("type") in setOf("connected", "team_control_event") && !trySend(event).isSuccess) {
                finishOnce(IllegalStateException("Team control event consumer unavailable"))
            }
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            webSocket.close(1000, null)
            finishOnce()
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            finishOnce()
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isActive(webSocket)) return
            finishOnce(t)
        }
    })
    activeSocket.compareAndSet(null, socket)
    awaitClose {
        finished.set(true)
        if (!socket.close(1000, null)) socket.cancel()
    }
}

private fun encodeQueryParam(value: String): String =
    java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

suspend fun RustPublicServices.teamRoles(
    context: Context, body: JSONObject, expectedHost: RustLocalBridge.Session?,
): JSONObject? = teamDataRequest(
    context, body, "/api/local/team/control/roles", "team-roles-tool", expectedHost,
)

private suspend fun RustPublicServices.teamDataRequest(
    context: Context, body: JSONObject, path: String, localCommand: String,
    expectedHost: RustLocalBridge.Session? = null,
): JSONObject? {
    val host = expectedHost ?: LocalServerManager.activeRustHost()?.takeIf { "team-control-v1" in it.capabilities }
    // Never retry a dispatched edit over a second transport if its receipt is lost.
    if (host != null) return teamControlPostImpl(context, path, body, host)
    return kotlinx.coroutines.withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            val request = RuntimeLaunchRequest(
                listOf(RustLocalBridge.componentExecutable(app).absolutePath, localCommand),
                redirectErrorStream = true,
            )
            val runtime = RuntimeEnvironments.native(app)
            val execution = runtime.startOwned(app, request, launchPlan = AndroidHostRuntime.plan(app, request),
                executor = "android", executionId = null)
            val result = collectRuntimeCommand(
                execution, System.nanoTime(), timeoutSeconds = 15, trimOutput = false,
                stdin = body.toString().toByteArray(Charsets.UTF_8), maxOutputBytes = 32 * 1024 * 1024,
                onLine = {},
            )
            if (result.exitCode != 0) null else JSONObject(result.output)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

internal suspend fun RustPublicServices.teamControlGetImpl(
    context: Context,
    path: String,
    query: Map<String, String> = emptyMap(),
    expectedHost: RustLocalBridge.Session? = null,
): JSONObject? = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint()) return@withContext null
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return@withContext null
    try {
        val session = localTeamControlHost(appContext, expectedHost) ?: return@withContext null
        val fullPath = if (query.isEmpty()) {
            path
        } else {
            val qs = query.entries.joinToString("&") { (k, v) ->
                "${encodeQueryParam(k)}=${encodeQueryParam(v)}"
            }
            "$path?$qs"
        }
        session.call(fullPath)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}

suspend fun RustPublicServices.teamGroupFiles(context: Context, body: JSONObject): JSONObject? =
    teamDataRequest(context, body, "/api/local/team/control/group-files", "team-group-files-tool")

internal suspend fun RustPublicServices.teamControlPostImpl(
    context: Context,
    path: String,
    body: JSONObject,
    expectedHost: RustLocalBridge.Session? = null,
    propagateFailure: Boolean = false,
): JSONObject? = kotlinx.coroutines.withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint()) return@withContext null
    val appContext = context.applicationContext
    if (!LocalServerManager.rustHostAvailable(appContext)) return@withContext null
    try {
        val session = localTeamControlHost(appContext, expectedHost) ?: return@withContext null
        session.call(path, body)
    } catch (e: CancellationException) {
        throw e
    } catch (failure: Throwable) {
        if (propagateFailure) throw failure
        null
    }
}
