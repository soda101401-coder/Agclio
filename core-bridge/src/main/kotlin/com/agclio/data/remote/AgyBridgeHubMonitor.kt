package com.agclio.data.remote

import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerManager.AgyHubPreviewPhase
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyBridgeService.HubUpgradeRejected
import com.agclio.data.remote.AgyBridgeService.RemoteHubBinding
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

fun localAgyHubConnection(
    host: LocalServerManager.RustHostConnection,
    observedHub: LocalServerManager.AgyHubPreviewStatus?,
    binding: LocalServerManager.AgyHubRpcBinding?,
): SystemConnectionState {
    if (host.status !is LocalServerStatus.Running || host.generation == null) {
        return SystemConnectionState.Offline
    }
    val hub = observedHub?.takeIf { it.hostGeneration == null || it.hostGeneration == host.generation }
    val active = binding?.takeIf {
        hub != null && hub.phase == AgyHubPreviewPhase.READY && it.hostGeneration == host.generation &&
            it.runtimeId == hub.runtimeId && it.generation == hub.generation && it.csrf.isNotBlank()
    }
    val phase = when (hub?.phase) {
        AgyHubPreviewPhase.READY -> if (active != null) "online" else "starting"
        AgyHubPreviewPhase.STARTING -> "starting"
        AgyHubPreviewPhase.UNREACHABLE, AgyHubPreviewPhase.FAILED -> "error"
        AgyHubPreviewPhase.STOPPED, AgyHubPreviewPhase.EXITED, null -> "stopped"
    }
    return SystemConnectionState.Connected(
        hubStatus = phase,
        bridgeUrl = host.baseUrl.orEmpty(),
        error = hub?.error?.takeIf { phase == "error" },
        isAuth = active?.loggedIn == true,
        isAuthChecking = active != null && active.loggedIn == null,
        hasCsrfToken = active != null,
    )
}

internal suspend fun AgyBridgeService.fetchServerStatusImpl(httpBaseUrl: String): AgyHubStatus? =
    withContext(Dispatchers.IO) {
        if (httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) {
            rustHubStatus()?.let { return@withContext it }
            if (RemoteServerManager.usesManagedRustAgy()) {
                return@withContext try { remoteRustHubStatus() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
        }
        null
    }

internal suspend fun AgyBridgeService.checkServerHealthImpl(httpBaseUrl: String): Boolean =
    withContext(Dispatchers.IO) {
        if (!AuthPreferences.isRemoteEndpoint() &&
            httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) {
            return@withContext LocalServerManager.rustHostVersion() != null
        }
        try {
            val req = Request.Builder()
                .url("${httpBaseUrl.trimEnd('/')}/api/health")
                .get()
                .build()
            fastClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

internal fun AgyBridgeService.hubSocketMessages(request: Request, selected: () -> Boolean, includeTransportOpened: Boolean = false): Flow<JSONObject> = callbackFlow {
    val activeSocket = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    fun isActive(ws: WebSocket): Boolean = activeSocket.compareAndSet(null, ws) || activeSocket.get() === ws
    fun finishOnce(cause: Throwable? = null) {
        if (finished.compareAndSet(false, true)) {
            if (cause != null) close(cause) else close()
        }
    }
    val socket = boundWsClient.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (includeTransportOpened && isActive(webSocket)) trySend(JSONObject().put("type","transport_opened"))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isActive(webSocket)) return
            try {
                val result = trySend(JSONObject(text))
                if (result.isFailure && !isClosedForSend) {
                    Log.w(AgyBridgeService.TAG, "hubSocketMessages buffer full; snapshot dropped")
                }
            } catch (failure: org.json.JSONException) {
                finishOnce(failure)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isActive(webSocket)) return
            finishOnce(response?.let { HubUpgradeRejected(it.code) } ?: t)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            finishOnce()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            webSocket.close(1000, null)
            finishOnce()
        }
    })
    activeSocket.compareAndSet(null, socket)
    // The configured endpoint can change while a healthy socket is idle.
    // Avoid 1s timer wakes while the app is parked in the background.
    val selection = launch {
        while (selected()) {
            val intervalMs = if (com.agclio.data.local.LocalAgentLifecycleSignal.window.value.foreground) 2_000L else 15_000L
            kotlinx.coroutines.delay(intervalMs)
        }
        finishOnce()
    }
    awaitClose {
        finished.set(true)
        selection.cancel()
        if (!socket.close(1000, null)) socket.cancel()
    }
}.buffer(256, BufferOverflow.DROP_OLDEST)
