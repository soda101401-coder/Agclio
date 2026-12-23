package ai.antigem.data.session

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.EnumMap

/**
 * Single Rust-backed control-plane state store shared across Settings and Chat.
 *
 * Consumes `/api/v2/auth/status`, `/api/v2/preflight`, and `/api/v2/runtime/lifecycle`
 * directly from Rust `local-bridge` so Kotlin UI acts as a thin observer + command sender
 * rather than duplicating provider status polling or lifecycle state machines.
 */
object RustBridgeControlStore {
    private const val MIN_REFRESH_INTERVAL_MS = 3_000L

    private val client: AgclioV2ServicesClient by lazy {
        AgclioV2ServicesClient(
            baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
            requestAuthorizer = { req ->
                RustPublicServices.routeSharedBridge(
                    req,
                    RustPublicServices.sharedBridgeScope(),
                    AgclioSessionClient.CAPABILITY,
                )
            },
        )
    }

    private val refreshMutex = Mutex()
    @Volatile private var lastRefreshScope: String = ""

    private val _authStatuses = MutableStateFlow<Map<ProviderId, ProviderAuthStatus>>(emptyMap())
    val authStatuses: StateFlow<Map<ProviderId, ProviderAuthStatus>> = _authStatuses.asStateFlow()

    private val _preflight = MutableStateFlow<PreflightResponse?>(null)
    val preflight: StateFlow<PreflightResponse?> = _preflight.asStateFlow()

    private val _lifecyclePolicy = MutableStateFlow(RuntimeLifecyclePolicy())
    val lifecyclePolicy: StateFlow<RuntimeLifecyclePolicy> = _lifecyclePolicy.asStateFlow()

    private val _runtimeSlots = MutableStateFlow<Map<String, RuntimeSlotState>>(emptyMap())
    val runtimeSlots: StateFlow<Map<String, RuntimeSlotState>> = _runtimeSlots.asStateFlow()

    private val _dshPricing = MutableStateFlow<DshPricingV2Response?>(null)
    val dshPricing: StateFlow<DshPricingV2Response?> = _dshPricing.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _lastUpdatedAtMs = MutableStateFlow(0L)
    val lastUpdatedAtMs: StateFlow<Long> = _lastUpdatedAtMs.asStateFlow()

    private fun canQueryBridgeNow(): Boolean {
        if (AuthPreferences.isRemoteEndpoint()) {
            return AuthPreferences.currentBridgeHttpUrl.isNotBlank()
        }
        return LocalServerManager.rustHostStatus.value is LocalServerStatus.Running
    }

    private fun currentScopeKey(): String =
        if (AuthPreferences.isRemoteEndpoint()) "remote:${AuthPreferences.currentBridgeHttpUrl}"
        else "local:${LocalServerManager.rustHostConnection().generation}"

    fun clear() {
        lastRefreshScope = ""
        _authStatuses.value = emptyMap()
        _preflight.value = null
        _runtimeSlots.value = emptyMap()
        _dshPricing.value = null
        _lastUpdatedAtMs.value = 0L
    }

    /**
     * Pulls the unified Rust V2 control snapshot (preflight + auth catalog + runtime lifecycle slots).
     * Never forces a cold Rust host boot on its own; skips cleanly when the host is stopped.
     */
    suspend fun refreshAll(force: Boolean = false, profile: String? = null) {
        if (!canQueryBridgeNow()) return
        val scopeKey = currentScopeKey()
        val now = System.currentTimeMillis()
        if (!force && scopeKey == lastRefreshScope && now - _lastUpdatedAtMs.value < MIN_REFRESH_INTERVAL_MS) {
            return
        }
        refreshMutex.withLock {
            if (!canQueryBridgeNow()) return
            val lockedNow = System.currentTimeMillis()
            if (!force && scopeKey == lastRefreshScope && lockedNow - _lastUpdatedAtMs.value < MIN_REFRESH_INTERVAL_MS) {
                return
            }
            _refreshing.value = true
            try {
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        val preflightDef = async { client.getPreflight(profile = profile) }
                        val authDef = async { client.getAuthStatuses(profile = profile) }
                        val lifecycleDef = async { client.getRuntimeLifecycleWithStatus() }
                        val dshPricingDef = async { client.dshPricing() }
                        val slashSyncDef = async { runCatching { ai.antigem.data.remote.CustomSlashCommands.syncFromRust(profile ?: "default") } }
                        val contextSyncDef = async { runCatching { ai.antigem.data.context.GlobalContext.syncFromRust(profile ?: "default") } }

                        var anySuccess = false
                        preflightDef.await().onSuccess { resp ->
                            _preflight.value = resp
                            _lifecyclePolicy.value = resp.lifecycle
                            anySuccess = true
                        }
                        authDef.await().onSuccess { resp ->
                            applyAuthList(resp)
                            anySuccess = true
                        }
                        lifecycleDef.await().onSuccess { resp ->
                            _lifecyclePolicy.value = resp.lifecycle
                            _runtimeSlots.value = resp.runtimes
                            anySuccess = true
                        }
                        dshPricingDef.await().onSuccess { resp ->
                            _dshPricing.value = resp
                            anySuccess = true
                        }
                        slashSyncDef.await()
                        contextSyncDef.await()
                        if (anySuccess) {
                            lastRefreshScope = scopeKey
                            _lastUpdatedAtMs.value = System.currentTimeMillis()
                        }
                    }
                }
            } finally {
                _refreshing.value = false
            }
        }
    }

    suspend fun refreshAuthStatuses(profile: String? = null): Result<AuthStatusListResponse> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.getAuthStatuses(profile = profile).onSuccess { resp ->
            applyAuthList(resp)
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun refreshDshPricing(currency: String = "CNY"): Result<DshPricingV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.dshPricing(currency = currency).onSuccess { resp ->
            _dshPricing.value = resp
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun refreshLifecycle(): Result<RuntimeLifecycleResponse> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.getRuntimeLifecycleWithStatus().onSuccess { resp ->
            _lifecyclePolicy.value = resp.lifecycle
            _runtimeSlots.value = resp.runtimes
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun updateLifecyclePolicy(
        mode: RuntimeLifecycleMode? = null,
        idleReapSecs: Long? = null,
    ): Result<RuntimeLifecyclePolicy> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val result = client.setRuntimeLifecycle(RuntimeLifecycleUpdateRequest(mode = mode, idleReapSecs = idleReapSecs))
        result.onSuccess { updated ->
            _lifecyclePolicy.value = updated
            client.getRuntimeLifecycleWithStatus().onSuccess { resp ->
                _lifecyclePolicy.value = resp.lifecycle
                _runtimeSlots.value = resp.runtimes
            }
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
        return result
    }

    suspend fun startAuthLogin(request: AuthLoginRequest): Result<ProviderAuthStatus> {
        return client.startAuthLogin(request).onSuccess { status ->
            updateSingleAuth(status)
        }
    }

    suspend fun logoutAuth(request: AuthLogoutRequest): Result<ProviderAuthStatus> {
        return client.logoutAuth(request).onSuccess { status ->
            updateSingleAuth(status)
        }
    }

    fun providerIdFor(kind: AgentKind): ProviderId = kind.toProviderId()

    fun authStatusFor(kind: AgentKind): ProviderAuthStatus? = _authStatuses.value[kind.toProviderId()]

    fun preflightFor(kind: AgentKind): PreflightProviderStatus? {
        val wire = kind.toProviderId().wire
        return _preflight.value?.providers?.firstOrNull { it.provider.equals(wire, ignoreCase = true) }
    }

    fun slotFor(kind: AgentKind): RuntimeSlotState? {
        val wire = kind.toProviderId().wire
        return _runtimeSlots.value[wire]
    }

    private fun applyAuthList(resp: AuthStatusListResponse) {
        val map = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        resp.statuses.forEach { map[it.provider] = it }
        resp.status?.let { map[it.provider] = it }
        if (map.isNotEmpty()) {
            _authStatuses.value = map
        }
    }

    private fun updateSingleAuth(status: ProviderAuthStatus) {
        val next = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        next.putAll(_authStatuses.value)
        next[status.provider] = status
        _authStatuses.value = next
    }
}

fun AgentKind.toProviderId(): ProviderId = when (this) {
    AgentKind.AGY -> ProviderId.AGY
    AgentKind.CLAUDE -> ProviderId.CLAUDE
    AgentKind.CODEX -> ProviderId.CODEX
    AgentKind.OPENCODE -> ProviderId.OPENCODE
    AgentKind.DSH -> ProviderId.DSH
}
