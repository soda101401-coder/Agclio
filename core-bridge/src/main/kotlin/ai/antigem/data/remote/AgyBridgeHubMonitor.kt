package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService.HubUpgradeRejected
import ai.antigem.data.remote.AgyBridgeService.RemoteHubBinding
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

internal fun AgyBridgeService.hubSocketMessages(request: Request, selected: () -> Boolean): Flow<JSONObject> = callbackFlow {
    val activeSocket = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    fun isActive(ws: WebSocket): Boolean = activeSocket.compareAndSet(null, ws) || activeSocket.get() === ws
    fun finishOnce(cause: Throwable? = null) {
        if (finished.compareAndSet(false, true)) {
            if (cause != null) close(cause) else close()
        }
    }
    val socket = boundWsClient.newWebSocket(request, object : WebSocketListener() {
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
    val selection = launch {
        while (selected()) kotlinx.coroutines.delay(1_000)
        finishOnce()
    }
    awaitClose {
        finished.set(true)
        selection.cancel()
        if (!socket.close(1000, null)) socket.cancel()
    }
}.buffer(256, BufferOverflow.DROP_OLDEST)
