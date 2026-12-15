package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.core.AgyCsrfManager
import ai.antigem.domain.model.ChatMessage
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
    client: OkHttpClient? = null
) {
    private val overrideClient = client
    val client: OkHttpClient
        get() = overrideClient ?: BridgeHttpClient.agentClient

    companion object {
        const val TAG = "AgyBridgeService"
        val instance by lazy { AgyBridgeService() }
    }

    // Fast-failing client for health/status checks with Doze-tolerant loopback timeouts
    // and a network-grade budget for remote servers.
    private val localFastClientDelegate = lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(SharedHttpClient.loopbackConnectionPool)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val b = chain.request().newBuilder()
                    .header(AuthPreferences.currentFramedHeader, "true")
                AuthPreferences.edgeHeader()?.let { (n, v) -> b.header(n, v) }
                chain.proceed(b.build())
            }
            .build()
    }
    private val localFastClient: OkHttpClient by localFastClientDelegate

    private val remoteFastClient: OkHttpClient by lazy {
        localFastClient.newBuilder()
            .connectionPool(SharedHttpClient.root.connectionPool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    val fastClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteFastClient else localFastClient

    // Dedicated WebSocket client for live bridge monitoring with Doze-tolerant connect/write
    // budgets and a 30s heartbeat ping.
    private val localWsClientDelegate = lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(SharedHttpClient.loopbackConnectionPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val b = chain.request().newBuilder()
                    .header(AuthPreferences.currentFramedHeader, "true")
                AuthPreferences.edgeHeader()?.let { (n, v) -> b.header(n, v) }
                chain.proceed(b.build())
            }
            .build()
    }
    private val localWsClient: OkHttpClient by localWsClientDelegate

    private val remoteWsClient: OkHttpClient by lazy {
        localWsClient.newBuilder()
            .connectionPool(SharedHttpClient.root.connectionPool)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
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

    internal val boundWsClient: OkHttpClient
        get() = if (AuthPreferences.isRemoteEndpoint()) remoteBoundWsClient else localBoundWsClient

    /** Drops idle keep-alive sockets after Android backgrounding or network switches. */
    fun evictIdleConnections() {
        BridgeHttpClient.evictIdleConnections()
        SharedHttpClient.loopbackConnectionPool.evictAll()
        ai.antigem.data.remote.services.evictAllAgyHubPools()
        client.connectionPool.evictAll()
        if (localFastClientDelegate.isInitialized()) {
            localFastClientDelegate.value.connectionPool.evictAll()
        }
        if (localWsClientDelegate.isInitialized()) {
            localWsClientDelegate.value.connectionPool.evictAll()
        }
    }

    internal val _systemConnectionState = MutableStateFlow<SystemConnectionState>(SystemConnectionState.Offline)
    val systemConnectionState: StateFlow<SystemConnectionState> = _systemConnectionState.asStateFlow()

    internal val _connectionState = MutableStateFlow(BridgeConnectionState.CONNECTING)
    val connectionState: StateFlow<BridgeConnectionState> = _connectionState.asStateFlow()

    private val _hubStatus = MutableStateFlow(AgyHubStatus())
    val hubStatus: StateFlow<AgyHubStatus> = _hubStatus.asStateFlow()

    internal val _loginUrlEvents = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 5)
    val loginUrlEvents: SharedFlow<String> = _loginUrlEvents.asSharedFlow()

    private val _agyAccountEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    /** The agy account changed (the bridge's watcher saw it, or the app switched it): re-check sign-in, quotas, models. */
    val agyAccountEvents: SharedFlow<Unit> = _agyAccountEvents.asSharedFlow()

    internal val loginFeedbackScope = CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            Log.w(TAG, "Unhandled login feedback error", throwable)
        }
    )
    internal var nativeLoginFeedback: kotlinx.coroutines.Job? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun clearNativeLoginFeedback() {
        nativeLoginFeedback?.cancel()
        nativeLoginFeedback = null
        _loginUrlEvents.resetReplayCache()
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

    internal class HubUpgradeRejected(val code: Int) : java.io.IOException("Hub WebSocket upgrade rejected: HTTP $code")

    data class ExportedArchiveResult(
        val bytes: ByteArray,
        val filename: String,
        val title: String
    )

    internal val remoteBindingLock = Mutex()
    internal val remoteBindings = MutableStateFlow<RemoteHubBinding?>(null)
    internal var remoteBinding: RemoteHubBinding?
        get() = remoteBindings.value
        set(value) { remoteBindings.value = value }

    internal var isBridgeConnected: Boolean = false
    internal var currentAuthState: Boolean = true
    internal var currentAuthChecking: Boolean = false
    private var currentHubStatus: String = "idle"
    private var currentHubError: String? = null

    internal val jsonMediaType = "application/json; charset=utf-8".toMediaType()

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

    internal fun rustHubStatus(): AgyHubStatus? {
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

    internal fun applyHubStatus(newStatus: AgyHubStatus) {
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

    /** Compatibility for external bridges that do not return native login confirmation. */
    suspend fun captureManagedLoginConfirmation(): (suspend () -> Boolean)? =
        captureManagedLoginConfirmationImpl()

    internal fun isCurrentRemoteHubBinding(binding: RemoteHubBinding, strictAccount: Boolean): Boolean =
        isCurrentRemoteHubBindingImpl(binding, strictAccount)

    internal suspend fun currentRemoteHubBinding(): RemoteHubBinding? =
        currentRemoteHubBindingImpl()

    internal suspend fun remoteHubAccounts(action: String, body: JSONObject): JSONObject =
        remoteHubAccountsImpl(action, body)

    /** A null return means the selected external bridge uses the legacy Wire RPC. */
    internal suspend fun managedAuthRpc(
        expected: LocalServerManager.AgyHubRpcBinding?, login: Boolean
    ): JSONObject? = managedAuthRpcImpl(expected, login)

    /** Older Rust hosts expose only native login URL feedback. */
    internal suspend fun beginLegacyRemoteLoginFeedback() =
        beginLegacyRemoteLoginFeedbackImpl()

    suspend fun fetchServerStatus(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): AgyHubStatus? =
        fetchServerStatusImpl(httpBaseUrl)

    suspend fun checkServerHealth(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): Boolean =
        checkServerHealthImpl(httpBaseUrl)

    /** The Rust supervisor is an independent status source, not a child of
     * the Go websocket. Handoff cancels the obsolete monitor. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun monitorHubStatus(wsUrl: String = AuthPreferences.currentBridgeWsUrl): Flow<AgyHubStatus> =
        monitorHubStatusImpl(wsUrl)

    suspend fun fetchConversations(
        searchQuery: String? = null,
        page: Int = 1,
        limit: Int = 30,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<List<AgyConversationSummary>> =
        fetchConversationsImpl(searchQuery, page, limit, httpBaseUrl)

    suspend fun downloadConversationArchive(
        conversationId: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<ExportedArchiveResult> =
        downloadConversationArchiveImpl(conversationId, httpBaseUrl)

    suspend fun restoreConversationArchive(
        archiveBytes: ByteArray,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<AgyConversationSummary> =
        restoreConversationArchiveImpl(archiveBytes, httpBaseUrl)

    /**
     * Finishes the Google sign-in of a hub on a server: the browser ended on http://localhost:<port>/... (the phone, not
     * the server), the user pastes that address and the bridge replays it on the server's own loopback.
     */
    suspend fun forwardLoginCallback(
        callbackUrl: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<String> = forwardLoginCallbackImpl(callbackUrl, httpBaseUrl)

    /**
     * Clones a public https repository on the machine the bridge runs on and reports its output line by line.
     * Returns the exit code (0 = cloned). The last lines are `ANTIGEM_CLONED_PATH=<dir>` or `ANTIGEM_EXIT=<code>`.
     */
    suspend fun cloneRepository(
        repoUrl: String,
        name: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl,
        onLine: (String) -> Unit
    ): Int = cloneRepositoryImpl(repoUrl, name, httpBaseUrl, onLine)

    suspend fun uploadAttachment(
        filename: String,
        base64Data: String,
        projectPath: String? = null,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<ai.antigem.domain.model.ChatAttachment> =
        uploadAttachmentImpl(filename, base64Data, projectPath, httpBaseUrl)

    suspend fun fetchConversationMessages(
        conversationId: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Result<List<ChatMessage>> =
        fetchConversationMessagesImpl(conversationId, httpBaseUrl)

    suspend fun fetchProjects(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): Result<List<AgyProjectSummary>> =
        fetchProjectsImpl(httpBaseUrl)

    suspend fun prewarm(
        conversationId: String?,
        model: String,
        workspaceDir: String? = null,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ) = prewarmImpl(conversationId, model, workspaceDir, httpBaseUrl)

    suspend fun fetchActiveInstances(httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl): Result<List<AgyActiveInstance>> =
        fetchActiveInstancesImpl(httpBaseUrl)

    suspend fun terminateInstance(
        conversationId: String,
        httpBaseUrl: String = AuthPreferences.currentBridgeHttpUrl
    ): Boolean = terminateInstanceImpl(conversationId, httpBaseUrl)
}
