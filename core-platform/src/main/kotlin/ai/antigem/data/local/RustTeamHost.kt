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
    val socket = RustLocalBridge.localWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (event.optString("type") in setOf("connected", "team_mcp_request") && !trySend(event).isSuccess) {
                close(IllegalStateException("Team event consumer unavailable"))
            }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { close() }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { close(t) }
    })
    awaitClose { socket.cancel() }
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
