package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager

import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.core.AgyCsrfManager
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AgyConversationSummary(
    val id: String,
    val title: String,
    val createdAt: String,
    val stepsCount: Int = 0,
    val isRunning: Boolean = false,
    val lastActivity: String? = null
)

data class AgyProjectSummary(
    val name: String,
    val path: String
)

data class AgyActiveInstance(
    val conversationId: String,
    val model: String,
    val workspaceDir: String,
    val pid: Long = 0,
    val uptimeSeconds: Long = 0,
    val isBusy: Boolean = false
)

enum class BridgeConnectionState {
    CONNECTED_READY,
    STREAMING,
    SPAWNING_INSTANCE,
    CONNECTING,
    RECONNECTING,
    OFFLINE_ERROR
}

data class AgyHubStatus(
    val status: String = "idle", // "idle", "starting", "online", "error", "stopped"
    val port: String = ai.antigem.data.preferences.AppBuildConfig.hubPort.toString(),
    val csrfToken: String? = null,
    val error: String? = null,
    val logs: List<String> = emptyList()
)

class AgyBridgeService(
    val client: OkHttpClient = BridgeHttpClient.agentClient
) {
    companion object {
        const val TAG = "AgyBridgeService"
        val instance by lazy { AgyBridgeService() }
    }

    // Fast-failing client for health/status checks: 500ms on this phone, a network-grade budget for a remote server
    // (a TLS handshake over mobile data cannot finish in 500ms and would make a healthy server look offline).
    // Local and remote variants share one connection pool and switch dynamically with the active endpoint.
    private val localFastClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(1000, TimeUnit.MILLISECONDS)
        .writeTimeout(1000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val b = chain.request().newBuilder()
                .header(AuthPreferences.currentFramedHeader, "true")
            AuthPreferences.edgeHeader()?.let { (n, v) -> b.header(n, v) }
            chain.proceed(b.build())
        }
        .build()

    private val remoteFastClient: OkHttpClient by lazy {
        localFastClient.newBuilder()
            .connectTimeout(8000, TimeUnit.MILLISECONDS)
            .readTimeout(10000, TimeUnit.MILLISECONDS)
            .writeTimeout(10000, TimeUnit.MILLISECONDS)
            .build()
    }

    val fastClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteFastClient else localFastClient

    // Dedicated WebSocket client for live bridge monitoring with 1s local / 10s remote connect timeout
    // and a 15s heartbeat ping (loopback process exits deliver immediate TCP FIN/RST without 1s wakeups).
    private val localWsClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(1000, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val b = chain.request().newBuilder()
                .header(AuthPreferences.currentFramedHeader, "true")
            AuthPreferences.edgeHeader()?.let { (n, v) -> b.header(n, v) }
            chain.proceed(b.build())
        }
        .build()

    private val remoteWsClient: OkHttpClient by lazy {
        localWsClient.newBuilder()
            .connectTimeout(10000, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    val wsClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteWsClient else localWsClient

    private val localBoundWsClient by lazy {
        localWsClient.newBuilder().apply { interceptors().clear() }.build()
    }

    private val remoteBoundWsClient by lazy {
        remoteWsClient.newBuilder().apply { interceptors().clear() }.build()
    }

    private val boundWsClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteBoundWsClient else localBoundWsClient

    private val _systemConnectionState = MutableStateFlow<SystemConnectionState>(SystemConnectionState.Offline)
    val systemConnectionState: StateFlow<SystemConnectionState> = _systemConnectionState.asStateFlow()

    private val _connectionState = MutableStateFlow(BridgeConnectionState.CONNECTING)
    val connectionState: StateFlow<BridgeConnectionState> = _connectionState.asStateFlow()

    private val _hubStatus = MutableStateFlow(AgyHubStatus())
    val hubStatus: StateFlow<AgyHubStatus> = _hubStatus.asStateFlow()

    private val _loginUrlEvents = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 5)
    val loginUrlEvents: SharedFlow<String> = _loginUrlEvents.asSharedFlow()

    private val _agyAccountEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    /** The agy account changed (the bridge's watcher saw it, or the app switched it): re-check sign-in, quotas, models. */
    val agyAccountEvents: SharedFlow<Unit> = _agyAccountEvents.asSharedFlow()

    private val loginFeedbackScope = CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            Log.w(TAG, "Unhandled login feedback error", throwable)
        }
    )
    private var nativeLoginFeedback: kotlinx.coroutines.Job? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun clearNativeLoginFeedback() {
        nativeLoginFeedback?.cancel()
        nativeLoginFeedback = null
        _loginUrlEvents.resetReplayCache()
    }

    private suspend fun remoteHubCall(
        path: String, body: JSONObject? = null, accountOperation: Boolean = false
    ): JSONObject =
        withContext(Dispatchers.IO) {
            check(RemoteServerManager.usesManagedRustAgy())
            val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
            val header = AuthPreferences.currentFramedHeader
            val request = Request.Builder().url("$base/api/agy/hub/$path").apply {
                if (body == null) get() else post(body.toString().toRequestBody("application/json".toMediaType()))
            }.build()
            val http = when {
                accountOperation -> client.newBuilder().retryOnConnectionFailure(false)
                    .readTimeout(60, TimeUnit.SECONDS).build()
                path == "login-url" -> fastClient.newBuilder().readTimeout(12, TimeUnit.SECONDS).build()
                else -> fastClient
            }
            http.newCall(request).execute().use { response ->
                val value = JSONObject(response.body?.string().orEmpty())
                check(response.isSuccessful && value.optBoolean("success")) { value.optString("error", "远程 Hub 请求未确认") }
                check(RemoteServerManager.usesManagedRustAgy() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                    header == AuthPreferences.currentFramedHeader) { "远程 Hub 连接已变化" }
                value
            }
        }

    internal data class RemoteHubBinding(
        val base: String, val header: String, val endpoint: String,
        val edge: Pair<String, String>?,
        val generation: Long, val port: String, val csrf: String,
        val auth: ai.antigem.data.local.RuntimeBridgeHooks.AgyAuthObservation
    ) {
        fun selected() = RemoteServerManager.usesManagedRustAgy() &&
            base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
            header == AuthPreferences.currentFramedHeader &&
            endpoint == AuthPreferences.currentHubUrl && edge == AuthPreferences.edgeHeader()
    }
    private val remoteBindingLock = Mutex()
    private val remoteBindings = MutableStateFlow<RemoteHubBinding?>(null)
    private var remoteBinding: RemoteHubBinding?
        get() = remoteBindings.value
        set(value) { remoteBindings.value = value }

    /** Compatibility for external bridges that do not return native login confirmation. */
    suspend fun captureManagedLoginConfirmation(): (suspend () -> Boolean)? {
        if (LocalServerManager.ownsAgyHub() || !RemoteServerManager.usesManagedRustAgy()) return null
        val binding = checkNotNull(remoteBinding?.takeIf { it.selected() } ?: currentRemoteHubBinding()) {
            "Remote Hub login binding unavailable"
        }
        return {
            fun sameHub(observed: RemoteHubBinding) = observed.selected() &&
                observed.generation == binding.generation && observed.csrf == binding.csrf &&
                observed.base == binding.base && observed.header == binding.header &&
                observed.endpoint == binding.endpoint && observed.edge == binding.edge
            fun confirmed(observed: RemoteHubBinding) = observed.auth.loggedIn == true &&
                (binding.auth.loggedIn != true || (observed.auth.accountIdentity != null &&
                    observed.auth.accountIdentity != binding.auth.accountIdentity))
            val observed = remoteBindings.first { it != null && (!sameHub(it) || confirmed(it)) }
            observed != null && sameHub(observed) && confirmed(observed)
        }
    }

    internal fun isCurrentRemoteHubBinding(binding: RemoteHubBinding, strictAccount: Boolean): Boolean {
        val current = remoteBinding ?: return false
        return binding.selected() && current.selected() &&
            current.generation == binding.generation && current.csrf == binding.csrf &&
            (!strictAccount || current.auth == binding.auth)
    }

    internal suspend fun currentRemoteHubBinding(): RemoteHubBinding? = remoteBindingLock.withLock {
        val observed = try { observeRemoteHub(remoteHubCall("status")) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        publishRemoteBinding(observed)
        remoteBinding
    }

    private fun publishRemoteBinding(observed: RemoteHubBinding?) {
        val previous = remoteBinding
        remoteBinding = observed?.takeIf { it.selected() }
        if (previous != null && previous.selected() && remoteBinding != previous) {
            AgyAccounts.onNativeAccountChanged()
            notifyAgyAccountChanged()
        }
    }

    private suspend fun observeRemoteHub(state: JSONObject): RemoteHubBinding? {
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val endpoint = AuthPreferences.currentHubUrl
        val framed = AuthPreferences.currentFramedHeader
        val edge = AuthPreferences.edgeHeader()
        if (state.optString("phase") != "starting") return null
        val generation = state.getLong("generation")
        val query = JSONObject().put("generation", generation)
        val probe = remoteHubCall("probe", query)
        val candidate = probe.optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
        val observation = if (probe.has("rpcReady")) {
            if (!probe.optBoolean("rpcReady")) return null
            ai.antigem.data.local.RuntimeBridgeHooks.AgyAuthObservation(
                probe.opt("loggedIn") as? Boolean, probe.opt("accountIdentity") as? String)
        } else {
            ai.antigem.data.remote.services.AgyHubPreviewVerification.verify(endpoint, framed, candidate).also {
                check(remoteHubCall("probe", query).optString("csrfCandidate") == candidate) { "远程 Hub 代际已变化" }
            }
        }
        return RemoteHubBinding(base, framed, endpoint, edge, generation, state.optInt("port").toString(),
            candidate, observation).also { check(it.selected()) { "远程 Hub 代际已变化" } }
    }

    private suspend fun remoteRustHubStatus(): AgyHubStatus {
        val observed = currentRemoteHubBinding() ?: run {
            val state = remoteHubCall("status")
            val phase = state.optString("phase")
            return AgyHubStatus(status = when (phase) {
                "failed" -> "error"
                "starting" -> "starting"
                else -> "stopped"
            }, port = state.optInt("port").toString())
        }
        val port = observed.port
        observed.auth.loggedIn?.let {
            currentAuthState = it
            currentAuthChecking = false
        }
        return AgyHubStatus(status = "online", port = port, csrfToken = observed.csrf)
    }

    internal suspend fun remoteHubAccounts(action: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        require(action in setOf("state", "save", "delete", "switch", "clear"))
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val header = AuthPreferences.currentFramedHeader
        fun verifySelection() {
            check(RemoteServerManager.usesManagedRustAgy() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                header == AuthPreferences.currentFramedHeader) { "远程 Hub 连接已变化" }
        }
        fun digest(email: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(email.trim().lowercase(java.util.Locale.ROOT).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        suspend fun request(observed: RemoteHubBinding, kind: String, args: JSONObject): JSONObject {
            verifySelection()
            val payload = JSONObject(args.toString()).put("generation", observed.generation).put("action", kind)
                .put("nativeSignedIn", observed.auth.loggedIn == true)
            observed.auth.accountIdentity?.let { payload.put("expectedAccount", it) }
            return remoteHubCall("accounts", JSONObject().put("csrf", observed.csrf).put("request", payload), accountOperation = true)
        }
        fun checkedState(value: JSONObject, observed: RemoteHubBinding): JSONObject {
            val current = value.optJSONObject("current")
            val nativeLoggedIn = observed.auth.loggedIn
            if (value.optBoolean("success") && current != null && nativeLoggedIn != null &&
                (current.optBoolean("signedIn") != nativeLoggedIn ||
                    (nativeLoggedIn && (current.optString("email").isBlank() ||
                        digest(current.optString("email")) != observed.auth.accountIdentity)))) {
                value.put("supported", false)
                current.put("signedIn", nativeLoggedIn).put("saved", false)
                current.remove("email")
                current.put("error", "原生认证与远程账户文件不一致")
            }
            return value
        }
        val before = checkNotNull(observeRemoteHub(remoteHubCall("status"))) { "远程 Hub 原生账户尚未确认" }
        if (action in setOf("switch", "clear")) remoteBindingLock.withLock { remoteBinding = null }
        val response = request(before, action, body)
        val value = response.getJSONObject("result")
        if (!value.optBoolean("success")) return@withContext value
        if (action !in setOf("switch", "clear")) return@withContext checkedState(value, before)
        AgyCsrfManager.clearToken()
        val generation = response.getLong("generation")
        val expected = if (action == "switch") digest(body.optString("email")) else null
        if (generation == before.generation) {
            val unchanged = checkNotNull(observeRemoteHub(remoteHubCall("status"))) { "远程 Hub 账户状态未确认" }
            check(unchanged.generation == generation && (if (expected == null) unchanged.auth.loggedIn == false
                else unchanged.auth.loggedIn == true && unchanged.auth.accountIdentity == expected)) { "远程 Hub 账户切换未确认" }
            return@withContext checkedState(value, unchanged)
        }
        val verified = withTimeoutOrNull(30_000L) {
            while (true) {
                verifySelection()
                val observed = try { observeRemoteHub(remoteHubCall("status")) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                if (observed != null && observed.generation == generation &&
                    (if (expected == null) observed.auth.loggedIn == false
                     else observed.auth.loggedIn == true && observed.auth.accountIdentity == expected)) return@withTimeoutOrNull observed
                kotlinx.coroutines.delay(500)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        if (verified == null) return@withContext JSONObject().put("success", false)
            .put("error", "账户文件已更新，但远程原生登录尚未确认；请检查登录状态")
        checkedState(request(verified, "state", JSONObject()).getJSONObject("result"), verified)
    }

    /** A null return means the selected external bridge uses the legacy Wire RPC. */
    internal suspend fun managedAuthRpc(
        expected: LocalServerManager.AgyHubRpcBinding?, login: Boolean
    ): JSONObject? {
        val request: Request
        val local = LocalServerManager.ownsAgyHub()
        val generation: Long
        val current: () -> Boolean
        if (local) {
            val binding = expected ?: checkNotNull(LocalServerManager.currentAgyHubRpcBinding())
            generation = binding.generation
            current = { LocalServerManager.isCurrentAgyHubRpcBinding(binding) }
            request = LocalServerManager.agyHubAuthRequest(binding, login)
        } else {
            if (!RemoteServerManager.usesManagedRustAgy()) return null
            val binding = checkNotNull(remoteBinding?.takeIf { it.selected() } ?: currentRemoteHubBinding()) {
                "Remote Hub authentication binding unavailable"
            }
            generation = binding.generation
            current = { isCurrentRemoteHubBinding(binding, strictAccount = false) }
            val status = remoteHubCall("status")
            check(current() && status.getLong("generation") == generation) { "Remote Hub binding changed" }
            if (!status.optBoolean("authRpcSupported")) return null
            val action = if (login) "login" else "logout"
            request = Request.Builder().url("${binding.base}/api/agy/hub/auth?generation=$generation&action=$action")
                .header(binding.header, "true").apply {
                    binding.edge?.let { (name, value) -> header(name, value) }
                }.build()
        }
        val result = try {
            // Current local hosts return the native RPC result directly. Older remote
            // hosts may still wait for a second confirmation.
            withTimeoutOrNull(if (!login) 35_000L else if (local) 125_000L else 260_000L) {
                hubSocketMessages(request, current).first { message ->
                    check(current() && message.getLong("generation") == generation) { "Hub authentication binding changed" }
                    if (login && message.optString("type") == "url") {
                        message.getString("url").takeIf { it.isNotBlank() }?.let { _loginUrlEvents.emit(it) }
                    }
                    message.optString("type") == "result"
                }
            } ?: error("Hub authentication timed out")
        } catch (rejected: HubUpgradeRejected) {
            // An HTTP response before upgrade proves the native auth socket never ran.
            if (!local && current() && rejected.code in setOf(400, 404, 405, 426)) return null
            throw rejected
        }
        check(result.optBoolean("success")) { result.optString("error", "Hub authentication not confirmed") }
        return result
    }

    /** Older Rust hosts expose only native login URL feedback. */
    internal suspend fun beginLegacyRemoteLoginFeedback() {
        clearNativeLoginFeedback()
        val binding = checkNotNull(remoteBinding?.takeIf { it.selected() })
        val query = JSONObject().put("generation", binding.generation)
        val attempt = remoteHubCall("begin-login", query).getLong("attempt")
        query.put("attempt", attempt).put("wait", true)
        observeLoginUrl({ isCurrentRemoteHubBinding(binding, strictAccount = false) }) {
            val result = remoteHubCall("login-url", query)
            check(result.getLong("generation") == binding.generation && result.getLong("attempt") == attempt)
            result.optString("url").takeIf { !result.isNull("url") && it.isNotBlank() }
        }
    }

    private fun observeLoginUrl(current: () -> Boolean, read: suspend () -> String?) {
        nativeLoginFeedback = loginFeedbackScope.launch {
            withTimeoutOrNull(120_000L) {
                while (current()) {
                    val url = try { read() }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: java.io.IOException) { null }
                    catch (_: Exception) { return@withTimeoutOrNull }
                    if (url != null) {
                        if (current()) _loginUrlEvents.emit(url)
                        return@withTimeoutOrNull
                    }
                    kotlinx.coroutines.delay(250)
                }
            }
        }
    }

    fun notifyAgyAccountChanged() {
        _agyAccountEvents.tryEmit(Unit)
    }

    /**
     * Suspends until the IDE Bridge (:1234) is connected and online, or returns false on timeout.
     */
    suspend fun awaitBridgeReady(timeoutMs: Long = 8000L): Boolean {
        if (_systemConnectionState.value.isBridgeOnline) return true
        return withTimeoutOrNull(timeoutMs) {
            _systemConnectionState.first { it.isBridgeOnline }
            true
        } ?: false
    }

    /**
     * Suspends until the Antigravity Hub (:1235) is fully ready and online, or returns false on timeout.
     */
    suspend fun awaitHubReady(timeoutMs: Long = 8000L): Boolean {
        if (_systemConnectionState.value.isHubOnline) return true
        return withTimeoutOrNull(timeoutMs) {
            _systemConnectionState.first { it.isHubOnline }
            true
        } ?: false
    }

    private var isBridgeConnected: Boolean = false
    private var currentAuthState: Boolean = true
    private var currentAuthChecking: Boolean = false
    private var currentHubStatus: String = "idle"
    private var currentHubError: String? = null

    fun recomputeSystemConnectionState() {
        val localOwned = LocalServerManager.ownsAgyHub()
        val host = if (localOwned) LocalServerManager.rustHostConnection() else null
        val bridgeOnline = if (localOwned) {
            host != null && host.generation != null && host.status is ai.antigem.data.local.LocalServerStatus.Running
        } else isBridgeConnected
        if (!bridgeOnline) {
            _systemConnectionState.value = SystemConnectionState.Offline
            return
        }
        val hasCsrf = if (localOwned) LocalServerManager.currentAgyHubRpcBinding() != null
            else AgyCsrfManager.token.isNotBlank()
        _systemConnectionState.value = SystemConnectionState.Connected(
            hubStatus = currentHubStatus,
            error = currentHubError,
            isAuth = currentAuthState || currentAuthChecking,
            isAuthChecking = currentAuthChecking,
            hasCsrfToken = hasCsrf,
            bridgeUrl = if (localOwned) host?.baseUrl.orEmpty() else AuthPreferences.currentBridgeHttpUrl
        )
    }

    fun updateAuthState(isAuth: Boolean, isChecking: Boolean = false) {
        currentAuthState = isAuth
        currentAuthChecking = isChecking
        recomputeSystemConnectionState()
    }

    fun updateAuthChecking(isChecking: Boolean) {
        currentAuthChecking = isChecking
        recomputeSystemConnectionState()
    }

    private fun rustHubStatus(): AgyHubStatus? {
        if (!LocalServerManager.ownsAgyHub()) return null
        val state = LocalServerManager.agyHubPreviewStatus.value
        val rpc = LocalServerManager.currentAgyHubRpcBinding()
        val phase = when (state.phase) {
            LocalServerManager.AgyHubPreviewPhase.READY -> if (rpc != null) "online" else "starting"
            LocalServerManager.AgyHubPreviewPhase.STARTING -> "starting"
            LocalServerManager.AgyHubPreviewPhase.UNREACHABLE, LocalServerManager.AgyHubPreviewPhase.FAILED -> "error"
            else -> "stopped"
        }
        return AgyHubStatus(phase, state.port?.toString() ?: ai.antigem.data.preferences.AppBuildConfig.hubPort.toString(),
            rpc?.csrf, if (phase == "error") state.error ?: "Rust Hub unavailable" else null)
    }

    fun updateHubStatus(newStatus: AgyHubStatus) {
        applyHubStatus(rustHubStatus() ?: newStatus)
    }

    private fun applyHubStatus(newStatus: AgyHubStatus) {
        _hubStatus.value = newStatus
        currentHubStatus = newStatus.status
        currentHubError = newStatus.error
        if (LocalServerManager.ownsAgyHub()) {
            // Rust credentials are scoped to a live host and generation, never
            // stored in the legacy global credential cache.
            AgyCsrfManager.clearToken()
        } else if (!newStatus.csrfToken.isNullOrBlank()) {
            AgyCsrfManager.setCachedToken(newStatus.csrfToken)
        } else if (RemoteServerManager.usesManagedRustAgy() || newStatus.status == "stopped" || newStatus.status == "error") {
            AgyCsrfManager.clearToken()
        }
        recomputeSystemConnectionState()
    }

    fun resetState() {
        remoteBinding = null
        isBridgeConnected = false
        _connectionState.value = BridgeConnectionState.OFFLINE_ERROR
        _hubStatus.value = AgyHubStatus(status = "stopped")
        currentHubStatus = "stopped"
        currentHubError = null
        currentAuthState = true
        currentAuthChecking = false
        _systemConnectionState.value = SystemConnectionState.Offline
        AgyCsrfManager.clearToken()
    }

    fun notifyLocalStopped() {
        resetState()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun fetchServerStatus(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): AgyHubStatus? =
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

    suspend fun checkServerHealth(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): Boolean =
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

    /** The Rust supervisor is an independent status source, not a child of
     * the Go websocket. Handoff cancels the obsolete monitor. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun monitorHubStatus(wsUrl: String = AuthPreferences.currentBridgeWsUrl): Flow<AgyHubStatus> =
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

    private fun monitorLegacyHubStatus(wsUrl: String): Flow<AgyHubStatus> =
        if (RemoteServerManager.usesManagedRustAgy()) monitorManagedRemoteHub() else legacyHubSocket(wsUrl)

    private fun monitorManagedRemoteHub(): Flow<AgyHubStatus> = flow {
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
        try {
            while (selected()) {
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
                        publish(status ?: AgyHubStatus(status = "stopped"), connected = status != null)
                    }
                } else {
                    val status = fetchServerStatus()
                    val connected = status != null || checkServerHealth()
                    if (!selected()) break
                    publish(status ?: AgyHubStatus(status = if (connected) "starting" else "stopped"), connected)
                }
                kotlinx.coroutines.delay(2_000)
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

    private class HubUpgradeRejected(val code: Int) : java.io.IOException("Hub WebSocket upgrade rejected: HTTP $code")

    private fun hubSocketMessages(request: Request, selected: () -> Boolean): Flow<JSONObject> = callbackFlow {
        val socket = boundWsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    trySend(JSONObject(text))
                } catch (failure: org.json.JSONException) {
                    close(failure)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(response?.let { HubUpgradeRejected(it.code) } ?: t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                close()
            }
        })
        // The configured endpoint can change while a healthy socket is idle.
        val selection = launch {
            while (selected()) kotlinx.coroutines.delay(1_000)
            close()
        }
        awaitClose {
            selection.cancel()
            socket.cancel()
        }
    }

    private fun legacyHubSocket(wsUrl: String): Flow<AgyHubStatus> = callbackFlow {
        val request = Request.Builder().url(wsUrl).build()
        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isBridgeConnected = true
                _connectionState.value = BridgeConnectionState.CONNECTED_READY
                recomputeSystemConnectionState()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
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
                                trySend(statusObj)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isBridgeConnected = false
                _connectionState.value = BridgeConnectionState.OFFLINE_ERROR
                if (!LocalServerManager.ownsAgyHub()) {
                    val stopped = AgyHubStatus(status = "stopped")
                    updateHubStatus(stopped)
                    trySend(stopped)
                }
                close(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isBridgeConnected = false
                _connectionState.value = BridgeConnectionState.OFFLINE_ERROR
                if (!LocalServerManager.ownsAgyHub()) {
                    val stopped = AgyHubStatus(status = "stopped")
                    updateHubStatus(stopped)
                    trySend(stopped)
                }
                close()
            }
        }

        val ws = wsClient.newWebSocket(request, wsListener)
        awaitClose {
            ws.cancel()
            isBridgeConnected = false
            _connectionState.value = BridgeConnectionState.OFFLINE_ERROR
            if (!LocalServerManager.ownsAgyHub()) updateHubStatus(AgyHubStatus(status = "stopped"))
        }
    }.flowOn(Dispatchers.IO)

    suspend fun fetchConversations(
        searchQuery: String? = null,
        page: Int = 1,
        limit: Int = 30,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<List<AgyConversationSummary>> = withContext(Dispatchers.IO) {
        try {
            val qParam =
                if (!searchQuery.isNullOrBlank()) "&q=${java.net.URLEncoder.encode(searchQuery, "UTF-8")}" else ""
            val request = Request.Builder()
                .url("$httpBaseUrl/api/conversations?page=$page&limit=$limit$qParam")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}"))
                }
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)
                val arr = json.optJSONArray("conversations") ?: JSONArray()
                val list = mutableListOf<AgyConversationSummary>()

                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        AgyConversationSummary(
                            id = obj.getString("id"),
                            title = obj.optString("title", "Conversation"),
                            createdAt = obj.optString("created_at", ""),
                            stepsCount = obj.optInt("steps_count", 0),
                            isRunning = obj.optBoolean("isRunning", false),
                            lastActivity = obj.optString("lastActivity").takeIf { it.isNotBlank() }
                        )
                    )
                }
                Result.success(list)
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchConversations failed: ${e.message}")
            Result.failure(e)
        }
    }

    data class ExportedArchiveResult(
        val bytes: ByteArray,
        val filename: String,
        val title: String
    )

    suspend fun downloadConversationArchive(
        conversationId: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<ExportedArchiveResult> = withContext(Dispatchers.IO) {
        try {
            if (LocalServerManager.ownsAgyHub()) {
                check(httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
                val owner = LocalServerManager.agyHubRpcBindingForCascade(conversationId)
                    ?: error("会话所属 AGY 环境未连接")
                val archive = LocalServerManager.withStoppedAgyHubStore(
                    { AgyAccounts.replyRunningForRuntime(owner.runtimeId) || AgyAccounts.busyForRuntime(owner.runtimeId) },
                    runtimeId = owner.runtimeId) { home ->
                    ai.antigem.data.local.AgyNativeConversationArchive.export(home, conversationId)
                }
                val name = archive.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                return@withContext Result.success(ExportedArchiveResult(archive.bytes, "${name}_${stamp}.antigem", archive.title))
            }
            if (RemoteServerManager.usesManagedRustAgy()) {
                val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                val framed = AuthPreferences.currentFramedHeader
                check(httpBaseUrl.trimEnd('/') == base)
                check(!AgyAccounts.replyRunning() && !AgyAccounts.busy.value) { "请先结束 AGY 运行任务及账户操作。" }
                val observed = checkNotNull(observeRemoteHub(remoteHubCall("status"))) { "Rust Hub is not ready" }
                fun verify() = check(RemoteServerManager.usesManagedRustAgy() &&
                    base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                    framed == AuthPreferences.currentFramedHeader) { "远程 Hub 连接已变化" }
                verify()
                check(!AgyAccounts.replyRunning() && !AgyAccounts.busy.value) { "请先结束 AGY 运行任务及账户操作。" }
                val payload = JSONObject().put("generation", observed.generation)
                    .put("csrf", observed.csrf).put("id", conversationId)
                val request = Request.Builder().url("$base/api/agy/hub/archive/export")
                    .post(payload.toString().toRequestBody(jsonMediaType)).build()
                val bytes = try {
                    client.newBuilder().retryOnConnectionFailure(false).readTimeout(180, TimeUnit.SECONDS)
                        .build().newCall(request).execute().use { response ->
                            check(response.isSuccessful) { "HTTP ${response.code}: 远程会话导出未确认" }
                            val body = checkNotNull(response.body)
                            check(body.contentLength() in 1L..(128L * 1024 * 1024)) { "无效或过大的远程归档" }
                            body.bytes()
                        }
                } finally {
                    if (RemoteServerManager.usesManagedRustAgy() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                        framed == AuthPreferences.currentFramedHeader)
                        AgyCsrfManager.clearIfCurrent(observed.csrf)
                }
                verify()
                val title = java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
                    check(zip.nextEntry?.name == "manifest.json") { "无效的远程归档清单" }
                    val buffer = ByteArray(65537)
                    var n = 0
                    while (n < buffer.size) {
                        val read = zip.read(buffer, n, buffer.size - n)
                        if (read < 0) break
                        n += read
                    }
                    check(n in 1..65536)
                    val manifest = JSONObject(String(buffer, 0, n, Charsets.UTF_8))
                    check(manifest.optString("format") == "antigem_chat_archive" &&
                        manifest.optInt("version") == 1 && manifest.optString("conversation_id") == conversationId)
                    manifest.optString("title").ifBlank { conversationId }
                }
                val name = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                return@withContext Result.success(ExportedArchiveResult(bytes, "${name}_${stamp}.antigem", title))
            }
            val request = Request.Builder()
                .url("$httpBaseUrl/api/conversations/$conversationId/export")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}"))
                }
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val title = response.header("X-Conversation-Title") ?: conversationId
                val contentDisposition = response.header("Content-Disposition") ?: ""
                var filename = ""
                val fnMatch = Regex("filename=\"?([^\";]+)\"?").find(contentDisposition)
                if (fnMatch != null) {
                    filename = fnMatch.groupValues[1]
                }
                if (filename.isBlank()) {
                    val sanitized = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
                    val timeStamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                    filename = "${sanitized}_${timeStamp}.antigem"
                }

                Result.success(ExportedArchiveResult(bytes, filename, title))
            }
        } catch (e: Exception) {
            Log.e(TAG, "downloadConversationArchive failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun restoreConversationArchive(
        archiveBytes: ByteArray,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<AgyConversationSummary> = withContext(Dispatchers.IO) {
        try {
            if (LocalServerManager.ownsAgyHub()) {
                check(httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
                if (!ai.antigem.data.local.AgyNativeConversationArchive.isZip(archiveBytes)) {
                    return@withContext Result.failure(IllegalArgumentException("HTTP 400: not a native archive"))
                }
                // Only lack of a ready owner is retryable by the launch import UI.
                if (LocalServerManager.currentAgyHubRpcBinding() == null) {
                    return@withContext Result.failure(IllegalStateException("Rust Hub is not ready"))
                }
                val restored = try {
                    LocalServerManager.withStoppedAgyHubStore(
                        { AgyAccounts.replyRunning() || AgyAccounts.busy.value }) { home ->
                        ai.antigem.data.local.AgyNativeConversationArchive.restore(home, archiveBytes)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    return@withContext Result.failure(IllegalStateException("HTTP 409: " +
                        (failure.message ?: "Native archive operation failed"), failure))
                }
                return@withContext Result.success(AgyConversationSummary(
                    id = restored.id, title = restored.title, createdAt = restored.timestamp,
                    stepsCount = restored.steps, isRunning = false, lastActivity = restored.timestamp))
            }
            val body = archiveBytes.toRequestBody("application/octet-stream".toMediaType())
            val request = Request.Builder()
                .url("$httpBaseUrl/api/conversations/restore")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}: ${response.body?.string()}"))
                }
                val responseStr = response.body?.string() ?: "{}"
                val json = JSONObject(responseStr)
                val convObj = json.optJSONObject("conversation") ?: json
                val summary = AgyConversationSummary(
                    id = convObj.optString("id", convObj.optString("conversation_id", "")),
                    title = convObj.optString("title", "Restored Chat"),
                    createdAt = convObj.optString("created_at", ""),
                    stepsCount = convObj.optInt("steps_count", 1),
                    isRunning = false,
                    lastActivity = convObj.optString("lastActivity").takeIf { it.isNotBlank() }
                )
                Result.success(summary)
            }
        } catch (e: Exception) {
            Log.e(TAG, "restoreConversationArchive failed: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Finishes the Google sign-in of a hub on a server: the browser ended on http://localhost:<port>/... (the phone, not
     * the server), the user pastes that address and the bridge replays it on the server's own loopback.
     */
    suspend fun forwardLoginCallback(
        callbackUrl: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().put("url", callbackUrl.trim()).toString()
            val request = Request.Builder()
                .url("${httpBaseUrl.trimEnd('/')}/api/auth/forward-callback")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute().use { response ->
                val obj = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                if (obj?.optBoolean("success", false) == true) {
                    Result.success(obj.optString("message", "Sign-in forwarded"))
                } else {
                    Result.failure(Exception(obj?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Clones a public https repository on the machine the bridge runs on and reports its output line by line.
     * Returns the exit code (0 = cloned). The last lines are `ANTIGEM_CLONED_PATH=<dir>` or `ANTIGEM_EXIT=<code>`.
     */
    suspend fun cloneRepository(
        repoUrl: String,
        name: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl,
        onLine: (String) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().put("url", repoUrl).put("name", name).toString()
            val request = Request.Builder()
                .url("${httpBaseUrl.trimEnd('/')}/api/git/clone")
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            // a clone can take minutes: no read timeout, the server ends the stream
            client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build().newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val err = runCatching { JSONObject(response.body?.string().orEmpty()).optString("error") }.getOrNull()
                    onLine("❌ Error: ${err?.takeIf { it.isNotBlank() } ?: "the server answered HTTP ${response.code} (is the bridge up to date?)"}")
                    return@withContext 1
                }
                var exit = -1
                response.body?.source()?.let { source ->
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (line.startsWith("ANTIGEM_EXIT=")) exit = line.removePrefix("ANTIGEM_EXIT=").trim().toIntOrNull() ?: 1
                        if (line.startsWith("ANTIGEM_CLONED_PATH=")) exit = 0
                        onLine(line)
                    }
                }
                if (exit < 0) 1 else exit
            }
        } catch (e: Exception) {
            onLine("❌ Error: ${e.message}")
            1
        }
    }

    suspend fun uploadAttachment(
        filename: String,
        base64Data: String,
        projectPath: String? = null,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<ai.antigem.domain.model.ChatAttachment> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("filename", filename)
                put("base64Data", base64Data)
                if (!projectPath.isNullOrBlank()) {
                    put("projectPath", projectPath)
                }
            }.toString()

            val request = Request.Builder()
                .url("$httpBaseUrl/api/upload")
                .tag(ai.antigem.data.local.RustPublicServices.AttachmentRequest::class.java,
                    ai.antigem.data.local.RustPublicServices.AttachmentRequest)
                .post(payload.toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("Upload HTTP ${response.code}"))
                }
                val body = response.body?.string() ?: "{}"
                val obj = JSONObject(body)
                val att = ai.antigem.domain.model.ChatAttachment(
                    id = obj.optString("id", "att_${System.currentTimeMillis()}"),
                    name = obj.optString("name", filename),
                    path = obj.optString("path", ""),
                    isImage = obj.optBoolean("isImage", false),
                    size = obj.optLong("size", 0L),
                    url = obj.optString("url", "").let { value ->
                        if (value.startsWith("/attachments/project/")) httpBaseUrl.trimEnd('/') + value else value
                    }
                )
                Result.success(att)
            }
        } catch (e: Exception) {
            Log.e(TAG, "uploadAttachment failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun fetchConversationMessages(
        conversationId: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<List<ChatMessage>> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$httpBaseUrl/api/conversations/$conversationId")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}"))
                }
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)
                val arr = json.optJSONArray("messages") ?: JSONArray()
                val chatMessages = mutableListOf<ChatMessage>()

                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val roleStr = obj.optString("role", "user")
                    val role =
                        if (roleStr == "agent" || roleStr == "assistant") ai.antigem.domain.model.MessageRole.ASSISTANT
                        else ai.antigem.domain.model.MessageRole.USER
                    val content = obj.optString("content", "")
                    val thinking = obj.optString("thinking").takeIf { it.isNotBlank() }

                    val toolCallsList = mutableListOf<ToolCall>()
                    val toolsArr = obj.optJSONArray("tool_calls")
                    if (toolsArr != null) {
                        for (t in 0 until toolsArr.length()) {
                            val toolObj = toolsArr.optJSONObject(t) ?: continue
                            val toolId = toolObj.optString("id").ifBlank { "tool_${conversationId}_$t" }
                            val toolName = toolObj.optString("name").ifBlank { toolObj.optString("tool_name", "tool") }
                            val toolCmd = toolObj.optString("command").ifBlank {
                                toolObj.optJSONObject("args")?.toString() ?: toolObj.optJSONObject("parameters")
                                    ?.toString() ?: ""
                            }
                            val toolOut = toolObj.optString("output", "")
                            val toolStatus = toolObj.optString("status", "SUCCESS")
                            toolCallsList.add(
                                ToolCall(
                                    id = toolId,
                                    name = toolName,
                                    command = toolCmd,
                                    status = toolStatus,
                                    output = toolOut
                                )
                            )
                        }
                    }

                    val rawContent = obj.optString("rawContent").takeIf { it.isNotBlank() && it != "null" }
                    val contextSummary = obj.optString("contextSummary").takeIf { it.isNotBlank() && it != "null" }
                    val stepIndex = if (obj.has("stepIndex")) obj.optInt("stepIndex") else null

                    var tokenUsage: ai.antigem.domain.model.TokenUsage? = null
                    val usageObj = obj.optJSONObject("tokenUsage")
                    if (usageObj != null) {
                        val inTok = usageObj.optInt("inputTokens", 0)
                        val outTok = usageObj.optInt("outputTokens", 0)
                        val cacheTok = usageObj.optInt("cacheReadTokens", 0)
                        val totalTok = usageObj.optInt("totalTokens", inTok + outTok)
                        val dur = (obj.optDouble("durationSeconds", 0.0) * 1000).toLong()
                        tokenUsage = ai.antigem.domain.model.TokenUsage(
                            promptTokens = inTok,
                            outputTokens = outTok,
                            cachedTokens = cacheTok,
                            totalTokens = totalTok,
                            durationMs = dur
                        )
                    }

                    chatMessages.add(
                        ChatMessage(
                            id = "msg_${conversationId}_$i",
                            conversationId = conversationId,
                            role = role,
                            content = content,
                            thoughtText = thinking,
                            toolCalls = toolCallsList,
                            isStreaming = false,
                            rawContent = rawContent,
                            contextSummary = contextSummary,
                            stepIndex = stepIndex,
                            tokenUsage = tokenUsage
                        )
                    )
                }

                Result.success(chatMessages)
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchConversationMessages failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun fetchProjects(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): Result<List<AgyProjectSummary>> =
        withContext(Dispatchers.IO) {
            try {
                if (!awaitBridgeReady()) {
                    return@withContext Result.failure(Exception("IDE 桥接离线"))
                }
                val request = Request.Builder()
                    .url("$httpBaseUrl/api/projects")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}"))
                    }
                    val body = response.body?.string() ?: "{}"
                    val json = JSONObject(body)
                    val arr = json.optJSONArray("projects") ?: JSONArray()
                    val list = mutableListOf<AgyProjectSummary>()

                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        list.add(
                            AgyProjectSummary(
                                name = obj.getString("name"),
                                path = obj.getString("path")
                            )
                        )
                    }
                    Result.success(list)
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchProjects failed: ${e.message}")
                Result.failure(e)
            }
        }

    suspend fun prewarm(
        conversationId: String?,
        model: String,
        workspaceDir: String? = null,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ) = withContext(Dispatchers.IO) {
        try {
            val targetId = conversationId ?: "new"
            val payload = JSONObject().apply {
                put("model", model)
                if (!workspaceDir.isNullOrBlank()) {
                    put("workspaceDir", workspaceDir)
                }
            }.toString()

            val request = Request.Builder()
                .url("$httpBaseUrl/api/conversations/$targetId/warm")
                .post(payload.toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { }
        } catch (e: Exception) {
            Log.w(TAG, "prewarm failed (non-fatal): ${e.message}")
        }
    }

    suspend fun fetchActiveInstances(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): Result<List<AgyActiveInstance>> =
        withContext(Dispatchers.IO) {
            // Native Hub has one supervised process, not the removed Go
            // per-conversation process pool. Native terminals are listed separately.
            if (LocalServerManager.ownsAgyHub() &&
                httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) {
                return@withContext if (LocalServerManager.currentAgyHubRpcBinding() != null)
                    Result.success(emptyList())
                else Result.failure(IllegalStateException("Rust Hub RPC is not ready"))
            }
            if (RemoteServerManager.usesManagedRustAgy() &&
                httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) {
                // The remote fixed Hub also has no per-conversation Go process pool.
                // Actual running conversations are projected by the native summaries stream.
                return@withContext if (awaitHubReady() && RemoteServerManager.usesManagedRustAgy() &&
                    httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
                    Result.success(emptyList())
                else Result.failure(IllegalStateException("Rust Hub RPC is not ready"))
            }
            try {
                if (!awaitBridgeReady()) {
                    return@withContext Result.failure(Exception("IDE 桥接离线"))
                }
                val request = Request.Builder()
                    .url("$httpBaseUrl/api/instances")
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(Exception("HTTP ${response.code}"))
                    }
                    val body = response.body?.string() ?: "{}"
                    val json = JSONObject(body)
                    val arr = json.optJSONArray("instances") ?: JSONArray()
                    val list = mutableListOf<AgyActiveInstance>()

                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        list.add(
                            AgyActiveInstance(
                                conversationId = obj.getString("conversationId"),
                                model = obj.optString("model", ""),
                                workspaceDir = obj.optString("workspaceDir", ""),
                                pid = obj.optLong("pid", 0),
                                uptimeSeconds = obj.optLong("uptimeSeconds", 0),
                                isBusy = obj.optBoolean("isBusy", false)
                            )
                        )
                    }
                    Result.success(list)
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchActiveInstances failed: ${e.message}")
                Result.failure(e)
            }
        }

    suspend fun terminateInstance(
        conversationId: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$httpBaseUrl/api/instances/$conversationId/terminate")
                .post("{}".toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        } catch (e: Exception) {
            Log.w(TAG, "terminateInstance failed: ${e.message}")
            false
        }
    }

}
