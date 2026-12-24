package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService.HubUpgradeRejected
import ai.antigem.data.remote.AgyBridgeService.RemoteHubBinding
import ai.antigem.data.remote.core.AgyCsrfManager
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
        try {
            val request = Request.Builder()
                .url("$httpBaseUrl/api/status")
                .get()
                .build()

            fastClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext null
                }
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)
                val hubObj = json.optJSONObject("hub")
                val st = hubObj?.optString("status", if (hubObj.optBoolean("active", false)) "online" else "stopped") ?: "stopped"
                val p = java.net.URI(AuthPreferences.currentHubUrl).port.takeIf { it > 0 }?.toString() ?: ai.antigem.data.preferences.AppBuildConfig.hubPort.toString()
                val csrf = hubObj?.optString("csrf_token")?.takeIf { it.isNotBlank() }
                val err = hubObj?.optString("error")?.takeIf { it.isNotBlank() }
                val logsArr = hubObj?.optJSONArray("logs")
                val logsList = mutableListOf<String>()
                if (logsArr != null) {
                    for (i in 0 until logsArr.length()) {
                        logsList.add(logsArr.optString(i))
                    }
                }
                val hubUrl = AuthPreferences.currentHubUrl
                // A Go status request started before handoff must not
                // publish its token after Rust became the owner.
                if (LocalServerManager.ownsAgyHub()) return@withContext rustHubStatus()
                if (!csrf.isNullOrBlank()) {
                    AgyCsrfManager.setCachedToken(csrf)
                } else if (st == "stopped" || st == "error") {
                    AgyCsrfManager.clearToken()
                }
                AgyHubStatus(status = st, port = p, csrfToken = csrf, error = err, logs = logsList)
            }
        } catch (_: Exception) {
            null
        }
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun AgyBridgeService.monitorHubStatusImpl(wsUrl: String): Flow<AgyHubStatus> =
    combine(LocalServerManager.agyHubPreviewStatus, LocalServerManager.rustHostStatus) { _, _ ->
        LocalServerManager.ownsAgyHub()
    }.distinctUntilChanged()
        .flatMapLatest { selected ->
            if (!selected) monitorLegacyHubStatus(wsUrl) else flow {
                var previousRevision: Long? = null
                var previousRuntime: String? = null
                var previousGeneration: Pair<String?, Long?>? = null
                var previousStatus: AgyHubStatus? = null
                var previousLoggedIn: Boolean? = null
                var previousBridgeOnline: Boolean? = null
                combine(LocalServerManager.agyHubPreviewStatus, LocalServerManager.rustHostStatus) { state, _ ->
                    state
                }.collect { state ->
                    if (!LocalServerManager.ownsAgyHub()) return@collect
                    val current = rustHubStatus() ?: return@collect
                    val generation = state.hostGeneration to state.generation
                    val scopeChanged = previousRuntime != state.runtimeId || previousGeneration != generation ||
                        previousRevision != state.accountRevision
                    when (val observedAuth = state.loggedIn) {
                        null -> {
                            if (scopeChanged && previousGeneration != null) {
                                currentAuthState = true
                            }
                            currentAuthChecking = (current.status == "starting" || current.status == "online") &&
                                (scopeChanged || previousLoggedIn == null)
                        }
                        else -> {
                            currentAuthState = observedAuth
                            currentAuthChecking = false
                        }
                    }
                    applyHubStatus(current)
                    val bridgeOnline = _systemConnectionState.value.isBridgeOnline
                    if (bridgeOnline && previousBridgeOnline != true) {
                        BridgeInfo.refreshVersion()
                    } else if (!bridgeOnline && previousBridgeOnline == true) {
                        BridgeInfo.reset()
                    }
                    _connectionState.value = when {
                        !bridgeOnline -> BridgeConnectionState.OFFLINE_ERROR
                        current.status == "online" -> BridgeConnectionState.CONNECTED_READY
                        else -> BridgeConnectionState.CONNECTING
                    }
                    if (previousRuntime != state.runtimeId) {
                        AgyAccounts.onNativeRuntimeChanged()
                        notifyAgyAccountChanged()
                    } else if (previousRevision != null && previousRevision != state.accountRevision) {
                        AgyAccounts.onNativeAccountChanged()
                        notifyAgyAccountChanged()
                    }
                    previousRuntime = state.runtimeId
                    previousGeneration = generation
                    previousRevision = state.accountRevision
                    val effectiveLoggedIn = state.loggedIn ?: previousLoggedIn.takeUnless { scopeChanged }
                    val authChanged = previousLoggedIn != effectiveLoggedIn
                    previousLoggedIn = effectiveLoggedIn
                    if (scopeChanged || authChanged || previousStatus != current || previousBridgeOnline != bridgeOnline) {
                        previousStatus = current
                        previousBridgeOnline = bridgeOnline
                        emit(current)
                    }
                }
            }
        }.flowOn(Dispatchers.IO)

private fun AgyBridgeService.monitorLegacyHubStatus(wsUrl: String): Flow<AgyHubStatus> =
    if (RemoteServerManager.usesManagedRustAgy()) monitorManagedRemoteHub() else legacyHubSocket(wsUrl)

private fun AgyBridgeService.monitorManagedRemoteHub(): Flow<AgyHubStatus> = flow {
    val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val endpoint = AuthPreferences.currentHubUrl
    val header = AuthPreferences.currentFramedHeader
    val edge = AuthPreferences.edgeHeader()
    fun selected() = RemoteServerManager.usesManagedRustAgy() &&
        base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
        endpoint == AuthPreferences.currentHubUrl && header == AuthPreferences.currentFramedHeader &&
        edge == AuthPreferences.edgeHeader()

    suspend fun publish(status: AgyHubStatus, connected: Boolean) {
        isBridgeConnected = connected
        _connectionState.value = when {
            !connected -> BridgeConnectionState.OFFLINE_ERROR
            status.status == "online" -> BridgeConnectionState.CONNECTED_READY
            else -> BridgeConnectionState.CONNECTING
        }
        updateHubStatus(status)
        emit(status)
    }

    var watchSupported: Boolean? = null
    var failureAttempt = 0
    try {
        while (selected()) {
            var iterationHealthy = false
            val state = if (watchSupported != false) {
                try { remoteHubCall("status") }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            } else null
            if (!selected()) break
            if (state != null) watchSupported = state.optBoolean("watchSupported")

            val generation = state?.optLong("generation", -1) ?: -1
            if (watchSupported == true && generation > 0 && state?.optString("phase") == "starting") {
                val request = Request.Builder().url("$base/api/agy/hub/watch?generation=$generation")
                    .header(header, "true").apply { edge?.let { (name, value) -> this.header(name, value) } }
                    .build()
                var upgradeFailed = false
                hubSocketMessages(request, ::selected).conflate().catch { failure ->
                    if (failure !is java.io.IOException) throw failure
                    upgradeFailed = true
                }.collect { snapshot ->
                    if (!selected()) return@collect
                    check(snapshot.getLong("generation") == generation) {
                        "远程 Hub 连接已变化"
                    }
                    iterationHealthy = true
                    failureAttempt = 0
                    val port = snapshot.getInt("port").toString()
                    val csrf = snapshot.optString("csrfCandidate").takeIf {
                        snapshot.optBoolean("rpcReady") && !snapshot.isNull("csrfCandidate") && it.isNotBlank()
                    }
                    val auth = ai.antigem.data.local.RuntimeBridgeHooks.AgyAuthObservation(
                        snapshot.opt("loggedIn") as? Boolean, snapshot.opt("accountIdentity") as? String
                    )
                    val binding = csrf?.let { RemoteHubBinding(base, header, endpoint, edge, generation, port, it, auth) }
                    remoteBindingLock.withLock {
                        if (selected()) publishRemoteBinding(binding)
                    }
                    if (!selected()) return@collect
                    if (binding != null) auth.loggedIn?.let {
                        currentAuthState = it
                        currentAuthChecking = false
                    }
                    val status = when (snapshot.optString("phase")) {
                        "failed", "exited" -> "error"
                        "starting" -> if (binding != null) "online" else "starting"
                        else -> "stopped"
                    }
                    publish(AgyHubStatus(status = status, port = port, csrfToken = csrf,
                        error = snapshot.opt("probeError") as? String), connected = true)
                }
                if (upgradeFailed && selected()) {
                    // A proxy may allow HTTP management without a WebSocket upgrade.
                    val status = fetchServerStatus()
                    if (!selected()) break
                    if (status != null) {
                        iterationHealthy = true
                        failureAttempt = 0
                    }
                    publish(status ?: AgyHubStatus(status = "stopped"), connected = status != null)
                }
            } else {
                val status = fetchServerStatus()
                val connected = status != null || checkServerHealth()
                if (!selected()) break
                if (connected) {
                    iterationHealthy = true
                    failureAttempt = 0
                }
                publish(status ?: AgyHubStatus(status = if (connected) "starting" else "stopped"), connected)
            }
            val delayMs = if (iterationHealthy) {
                2_000L
            } else {
                val ceilingMs = (2_000L shl failureAttempt.coerceAtMost(4)).coerceAtMost(20_000L)
                failureAttempt = (failureAttempt + 1).coerceAtMost(8)
                kotlin.random.Random.nextLong(500L, ceilingMs + 1L)
            }
            kotlinx.coroutines.delay(delayMs)
        }
    } finally {
        val observed = remoteBinding
        if (observed?.base == base && observed.header == header && observed.endpoint == endpoint && observed.edge == edge) {
            remoteBinding = null
        }
        isBridgeConnected = false
        AgyCsrfManager.clearToken()
        recomputeSystemConnectionState()
    }
}.distinctUntilChanged().flowOn(Dispatchers.IO)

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

private fun AgyBridgeService.legacyHubSocket(wsUrl: String): Flow<AgyHubStatus> = callbackFlow {
    val request = Request.Builder().url(wsUrl).build()
    val activeSocket = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    fun isActive(ws: WebSocket): Boolean = activeSocket.compareAndSet(null, ws) || activeSocket.get() === ws
    fun finishOffline(cause: Throwable? = null, logLabel: String) {
        if (!finished.compareAndSet(false, true)) return
        isBridgeConnected = false
        _connectionState.value = BridgeConnectionState.OFFLINE_ERROR
        if (!LocalServerManager.ownsAgyHub()) {
            val stopped = AgyHubStatus(status = "stopped")
            updateHubStatus(stopped)
            if (trySend(stopped).isFailure && !isClosedForSend) {
                Log.w(AgyBridgeService.TAG, "legacyHubSocket buffer full; $logLabel stop event dropped")
            }
        }
        if (cause != null) close(cause) else close()
    }
    val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isActive(webSocket)) return
            isBridgeConnected = true
            _connectionState.value = BridgeConnectionState.CONNECTED_READY
            recomputeSystemConnectionState()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isActive(webSocket)) return
            isBridgeConnected = true
            try {
                val root = JSONObject(text)
                when (root.optString("type")) {
                    "auth_login_url" -> {
                        val url = root.optString("url")
                        if (url.isNotBlank() && !LocalServerManager.ownsAgyHub()) {
                            _loginUrlEvents.tryEmit(url)
                        }
                    }
                    "agy_account_changed" -> notifyAgyAccountChanged()
                    "hub_status" -> {
                        val st = root.optString("status", "idle")
                        val p = root.optString("port").takeIf { it.isNotBlank() }
                            ?: java.net.URI(AuthPreferences.currentHubUrl).port.takeIf { it > 0 }?.toString() ?: ai.antigem.data.preferences.AppBuildConfig.hubPort.toString()
                        val csrf = root.optString("csrf_token").takeIf { it.isNotBlank() }
                            ?: root.optString("csrfToken").takeIf { it.isNotBlank() }
                        val err = root.optString("error").takeIf { it.isNotBlank() }
                        val logsArr = root.optJSONArray("logs")
                        val logsList = mutableListOf<String>()
                        if (logsArr != null) {
                            for (i in 0 until logsArr.length()) {
                                logsList.add(logsArr.optString(i))
                            }
                        }

                        val statusObj = AgyHubStatus(status = st, port = p, csrfToken = csrf, error = err, logs = logsList)
                        if (!LocalServerManager.ownsAgyHub()) {
                            updateHubStatus(statusObj)
                            if (trySend(statusObj).isFailure && !isClosedForSend) {
                                Log.w(AgyBridgeService.TAG, "legacyHubSocket buffer full; status event dropped")
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            webSocket.close(1000, null)
            finishOffline(cause = null, logLabel = "closing")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!isActive(webSocket)) return
            finishOffline(cause = t, logLabel = "failure")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!isActive(webSocket)) return
            finishOffline(cause = null, logLabel = "close")
        }
    }

    val ws = wsClient.newWebSocket(request, wsListener)
    activeSocket.compareAndSet(null, ws)
    awaitClose {
        finished.set(true)
        if (!ws.close(1000, null)) ws.cancel()
        isBridgeConnected = false
        _connectionState.value = BridgeConnectionState.OFFLINE_ERROR
        if (!LocalServerManager.ownsAgyHub()) updateHubStatus(AgyHubStatus(status = "stopped"))
    }
}.buffer(256, BufferOverflow.DROP_OLDEST).flowOn(Dispatchers.IO)
