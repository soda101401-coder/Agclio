package ai.antigem.data.session

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.ModelCatalogBridgeClient
import ai.antigem.data.remote.ModelCatalogSnapshotDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single Rust-backed control-plane state store shared across Settings and Chat.
 *
 * Exposes immutable read-only [StateFlow] snapshots and intent command methods backed by
 * Rust `local-bridge` `/api/v2/...` endpoints so Kotlin UI acts as a thin observer + command
 * sender rather than duplicating provider status polling, config caches, or lifecycle state.
 */
@Serializable
private data class PersistedControlSnapshots(
    val scopeKey: String = "",
    val savedAtMs: Long = 0L,
    val authStatuses: List<ProviderAuthStatus> = emptyList(),
    val modelCatalogs: List<ModelCatalogSnapshotDto> = emptyList(),
)

object RustBridgeControlStore {
    private const val MIN_REFRESH_INTERVAL_MS = 3_000L
    private const val REFOCUS_STALE_MS = 5 * 60_000L
    private const val PERIODIC_REFRESH_MS = 15 * 60_000L
    private const val SNAPSHOT_CACHE_FILE = "agclio_control_snapshots_v1.json"

    private val snapshotJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = false
    }
    private val diskHydrated = AtomicBoolean(false)
    @Volatile private var cacheDir: File? = null
    @Volatile private var lastCatalogRefreshAtMs: Long = 0L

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

    private val sessionClient: AgclioSessionClient by lazy {
        AgclioSessionClient(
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
    private val authRefreshMutex = Mutex()
    @Volatile private var lastRefreshScope: String = ""

    private val _authStatuses = MutableStateFlow<Map<ProviderId, ProviderAuthStatus>>(emptyMap())
    val authStatuses: StateFlow<Map<ProviderId, ProviderAuthStatus>> = _authStatuses.asStateFlow()

    private val _modelCatalogs = MutableStateFlow<Map<ProviderId, ModelCatalogSnapshotDto>>(emptyMap())
    val modelCatalogs: StateFlow<Map<ProviderId, ModelCatalogSnapshotDto>> = _modelCatalogs.asStateFlow()

    private val _preflight = MutableStateFlow<PreflightResponse?>(null)
    val preflight: StateFlow<PreflightResponse?> = _preflight.asStateFlow()

    private val _lifecyclePolicy = MutableStateFlow(RuntimeLifecyclePolicy())
    val lifecyclePolicy: StateFlow<RuntimeLifecyclePolicy> = _lifecyclePolicy.asStateFlow()

    private val _runtimeSlots = MutableStateFlow<Map<String, RuntimeSlotState>>(emptyMap())
    val runtimeSlots: StateFlow<Map<String, RuntimeSlotState>> = _runtimeSlots.asStateFlow()

    private val _dshPricing = MutableStateFlow<DshPricingV2Response?>(null)
    val dshPricing: StateFlow<DshPricingV2Response?> = _dshPricing.asStateFlow()

    private val _agyConfig = MutableStateFlow<AgyGlobalConfigV2?>(null)
    val agyConfig: StateFlow<AgyGlobalConfigV2?> = _agyConfig.asStateFlow()

    private val _agyCloudEnabled = MutableStateFlow(false)
    val agyCloudEnabled: StateFlow<Boolean> = _agyCloudEnabled.asStateFlow()

    private val _agyCloudProjects = MutableStateFlow<List<AgyCloudProjectV2>>(emptyList())
    val agyCloudProjects: StateFlow<List<AgyCloudProjectV2>> = _agyCloudProjects.asStateFlow()

    private val _selectedAgyCloudProjectId = MutableStateFlow<String?>(null)
    val selectedAgyCloudProjectId: StateFlow<String?> = _selectedAgyCloudProjectId.asStateFlow()

    private val _agyCloudLoading = MutableStateFlow(false)
    val agyCloudLoading: StateFlow<Boolean> = _agyCloudLoading.asStateFlow()

    private val _agyCloudError = MutableStateFlow<String?>(null)
    val agyCloudError: StateFlow<String?> = _agyCloudError.asStateFlow()

    private val _marketplace = MutableStateFlow<MarketplaceV2Response?>(null)
    val marketplace: StateFlow<MarketplaceV2Response?> = _marketplace.asStateFlow()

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

    /**
     * Loads lightweight JSON snapshots (auth + quota + model catalogs) from cacheDir so model
     * and quota panels open with real data before the first chat message is sent. Zero SQLite.
     */
    fun hydrateFromDiskIfNeeded(context: Context) {
        val dir = context.applicationContext.cacheDir
        cacheDir = dir
        if (!diskHydrated.compareAndSet(false, true)) return
        val file = File(dir, SNAPSHOT_CACHE_FILE)
        if (!file.isFile) return
        runCatching {
            val raw = file.readText()
            if (raw.isBlank()) return
            val persisted = snapshotJson.decodeFromString<PersistedControlSnapshots>(raw)
            if (_authStatuses.value.isEmpty() && persisted.authStatuses.isNotEmpty()) {
                val map = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
                persisted.authStatuses.forEach { map[it.provider] = it }
                _authStatuses.value = map
            }
            if (_modelCatalogs.value.isEmpty() && persisted.modelCatalogs.isNotEmpty()) {
                val catalogs = EnumMap<ProviderId, ModelCatalogSnapshotDto>(ProviderId::class.java)
                persisted.modelCatalogs.forEach { snap ->
                    ProviderId.entries.firstOrNull { it.wire.equals(snap.provider, ignoreCase = true) }?.let { pid ->
                        if (snap.models.isNotEmpty()) catalogs[pid] = snap
                    }
                }
                if (catalogs.isNotEmpty()) _modelCatalogs.value = catalogs
            }
        }
    }

    private fun persistSnapshotsBestEffort() {
        val dir = cacheDir ?: return
        runCatching {
            val payload = PersistedControlSnapshots(
                scopeKey = lastRefreshScope,
                savedAtMs = System.currentTimeMillis(),
                authStatuses = _authStatuses.value.values.toList(),
                modelCatalogs = _modelCatalogs.value.values.toList(),
            )
            val target = File(dir, SNAPSHOT_CACHE_FILE)
            val tmp = File(dir, "$SNAPSHOT_CACHE_FILE.tmp")
            tmp.writeText(snapshotJson.encodeToString(payload))
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    /**
     * Passive pre-message control-plane warmup (T3 Code + Orca cadence):
     * hydrates disk snapshots immediately, then refreshes auth/quota + model catalogs in the
     * background on startup, refocus after >5 min, or 15 min staleness without booting heavy chats.
     */
    suspend fun warmControlSnapshots(
        context: Context,
        profile: String? = null,
        providers: Set<AgentKind> = emptySet(),
        force: Boolean = false,
        refocusAwayMs: Long = 0L,
    ) {
        hydrateFromDiskIfNeeded(context)
        if (!canQueryBridgeNow()) return
        val now = System.currentTimeMillis()
        val missingCatalog = providers.any { kind ->
            _modelCatalogs.value[kind.toProviderId()]?.models.isNullOrEmpty()
        }
        val staleForRefocus = refocusAwayMs >= REFOCUS_STALE_MS && (now - _lastUpdatedAtMs.value) >= REFOCUS_STALE_MS
        val stalePeriodic = (now - lastCatalogRefreshAtMs) >= PERIODIC_REFRESH_MS
        if (!force && !missingCatalog && !staleForRefocus && !stalePeriodic) return

        refreshAll(force = force || staleForRefocus, profile = profile)
        val targets = if (providers.isNotEmpty()) providers.map { it.toProviderId() } else listOf(
            ProviderId.AGY, ProviderId.CLAUDE, ProviderId.CODEX, ProviderId.OPENCODE, ProviderId.DSH
        )
        val scope = ModelCatalogBridgeClient.storageScope()
        if (!ModelCatalogBridgeClient.canAttempt(scope)) return
        withContext(Dispatchers.IO) {
            coroutineScope {
                val jobs = targets.map { pid ->
                    pid to async {
                        ModelCatalogBridgeClient.getCatalog(
                            provider = pid.wire,
                            scope = scope,
                            allowColdStart = false,
                        )
                    }
                }
                val merged = EnumMap<ProviderId, ModelCatalogSnapshotDto>(ProviderId::class.java)
                merged.putAll(_modelCatalogs.value)
                var changed = false
                for ((pid, deferred) in jobs) {
                    val snap = deferred.await().getOrNull() ?: continue
                    if (snap.models.isNotEmpty() && merged[pid] != snap) {
                        merged[pid] = snap
                        changed = true
                    }
                }
                if (changed) {
                    _modelCatalogs.value = merged
                    persistSnapshotsBestEffort()
                }
                lastCatalogRefreshAtMs = System.currentTimeMillis()
            }
        }
    }

    fun cachedModelsFor(kind: AgentKind): List<AiModel> {
        val snap = _modelCatalogs.value[kind.toProviderId()] ?: return emptyList()
        return snap.models.map { it.toAiModel(defaultModelId = snap.defaultModelId) }
    }

    fun clear() {
        lastRefreshScope = ""
        _authStatuses.value = emptyMap()
        _modelCatalogs.value = emptyMap()
        _preflight.value = null
        lastCatalogRefreshAtMs = 0L
        _runtimeSlots.value = emptyMap()
        _dshPricing.value = null
        _agyConfig.value = null
        _agyCloudProjects.value = emptyList()
        _selectedAgyCloudProjectId.value = null
        _agyCloudError.value = null
        _marketplace.value = null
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
            val scopeChanged = lastRefreshScope.isNotEmpty() && scopeKey != lastRefreshScope
            if (!force && !scopeChanged && scopeKey == lastRefreshScope && lockedNow - _lastUpdatedAtMs.value < MIN_REFRESH_INTERVAL_MS) {
                return
            }
            if (scopeChanged) {
                _preflight.value = null
                _runtimeSlots.value = emptyMap()
                _authStatuses.value = emptyMap()
                _dshPricing.value = null
            }
            _refreshing.value = true
            try {
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        val preflightDef = async { client.getPreflight(profile = profile) }
                        val authDef = async { refreshAuthStatuses(profile) }
                        val lifecycleDef = async { client.getRuntimeLifecycleWithStatus() }
                        val dshPricingDef = async { client.dshPricing() }
                        val slashSyncDef = async { runCatching { ai.antigem.data.remote.CustomSlashCommands.syncFromRust(profile ?: "default") } }
                        val contextSyncDef = async { runCatching { ai.antigem.data.context.GlobalContext.syncFromRust(profile ?: "default") } }

                        var anySuccess = false
                        preflightDef.await().onSuccess { resp ->
                            if (_preflight.value != resp) _preflight.value = resp
                            if (_lifecyclePolicy.value != resp.lifecycle) _lifecyclePolicy.value = resp.lifecycle
                            anySuccess = true
                        }
                        authDef.await().onSuccess { anySuccess = true }
                        lifecycleDef.await().onSuccess { resp ->
                            if (_lifecyclePolicy.value != resp.lifecycle) _lifecyclePolicy.value = resp.lifecycle
                            if (_runtimeSlots.value != resp.runtimes) _runtimeSlots.value = resp.runtimes
                            anySuccess = true
                        }
                        dshPricingDef.await().onSuccess { resp ->
                            if (_dshPricing.value != resp) _dshPricing.value = resp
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
        val scope = RustPublicServices.sharedBridgeScope()
        val connection = currentScopeKey()
        fun sameScope() = scope == RustPublicServices.sharedBridgeScope() && connection == currentScopeKey()
        return authRefreshMutex.withLock {
            if (!sameScope()) return@withLock Result.failure(IllegalStateException("Auth scope changed"))
            client.getAuthStatuses(profile = profile).mapCatching { resp ->
                currentCoroutineContext().ensureActive()
                check(sameScope() && (profile == null || resp.profile == profile)) { "Auth scope changed" }
                applyAuthList(resp)
                _lastUpdatedAtMs.value = System.currentTimeMillis()
                resp
            }.also { currentCoroutineContext().ensureActive() }
        }
    }

    suspend fun readScopedAuthStatus(provider: ProviderId, runtimeId: String): Result<ProviderAuthStatus> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val scope = RustPublicServices.sharedBridgeScope()
        return client.getAuthStatus(provider, runtimeId = runtimeId).mapCatching { status ->
            check(scope == RustPublicServices.sharedBridgeScope() && status.runtimeId == runtimeId && status.provider == provider) { "Auth scope changed" }
            status
        }
    }
    suspend fun updateAuthStatus(request: AuthStatusUpdateRequest, runtimeId: String? = null): Result<ProviderAuthStatus> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val scope = RustPublicServices.sharedBridgeScope()
        return client.updateAuthStatus(request, runtimeId = runtimeId).mapCatching { status ->
            check(scope == RustPublicServices.sharedBridgeScope() && status.provider == request.provider && (runtimeId == null || status.runtimeId == runtimeId)) { "Auth scope changed" }
            if (status.runtimeId == null) updateSingleAuth(status)
            _lastUpdatedAtMs.value = System.currentTimeMillis()
            status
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
        strategy:String?=null,
    ): Result<RuntimeLifecyclePolicy> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val result = client.setRuntimeLifecycle(RuntimeLifecycleUpdateRequest(mode = mode, idleReapSecs = idleReapSecs,strategy=strategy))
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

    // Native login/logout remain provider-specific. The catalog-only V2 API is
    // not an executable account operation and must not be exposed as one here.

    // ---- AGY Global Config (/api/v2/agy/config) ----

    suspend fun refreshAgyConfig(
        runtimeId: String? = null,
        generation: Long? = null,
    ): Result<AgyConfigV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.agyConfig(runtimeId = runtimeId, generation = generation).onSuccess { resp ->
            _agyConfig.value = resp.config
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun updateAgyConfig(request: AgyConfigUpdateV2Request): Result<AgyConfigV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.updateAgyConfig(request).onSuccess { resp ->
            _agyConfig.value = resp.config
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun updatePaseoConfig(request: PaseoV2ConfigUpdateRequest): Result<PaseoV2Config> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.paseoUpdateConfig(request).onSuccess {
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    // ---- AGY Cloud Projects (/api/v2/agy/cloud/projects) ----

    fun setAgyCloudEnabled(enabled: Boolean) {
        if (_agyCloudEnabled.value == enabled) return
        _agyCloudEnabled.value = enabled
        if (!enabled) clearAgyCloudState()
    }

    fun agyCloudProjectName(projectId: String?): String? =
        projectId?.let { id -> _agyCloudProjects.value.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } }

    suspend fun refreshAgyCloudProjects(
        runtimeId: String? = null,
        generation: Long? = null,
    ): Result<List<AgyCloudProjectV2>> {
        if (!_agyCloudEnabled.value) return Result.success(emptyList())
        if (!canQueryBridgeNow()) {
            val err = IllegalStateException("Rust host is not running")
            _agyCloudError.value = err.message
            return Result.failure(err)
        }
        _agyCloudLoading.value = true
        return try {
            client.agyCloudProjects(runtimeId = runtimeId, generation = generation)
                .onSuccess { list ->
                    _agyCloudProjects.value = list
                    _agyCloudError.value = null
                    val selected = _selectedAgyCloudProjectId.value
                    if (selected != null && list.none { it.id == selected }) {
                        _selectedAgyCloudProjectId.value = null
                    }
                    _lastUpdatedAtMs.value = System.currentTimeMillis()
                }
                .onFailure { err ->
                    _agyCloudError.value = err.message
                }
        } finally {
            _agyCloudLoading.value = false
        }
    }

    fun selectAgyCloudProject(projectId: String?) {
        _selectedAgyCloudProjectId.value = projectId
    }

    fun clearAgyCloudState() {
        _agyCloudProjects.value = emptyList()
        _selectedAgyCloudProjectId.value = null
        _agyCloudError.value = null
    }

    // ---- Extensions Marketplace (/api/v2/extensions/marketplace) ----

    suspend fun refreshExtensionsMarketplace(
        source: String? = null,
        query: String? = null,
        refresh: Boolean = false,
        cacheOnly: Boolean = false,
    ): Result<MarketplaceV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.extensionsMarketplace(
            source = source,
            query = query,
            refresh = refresh,
            cacheOnly = cacheOnly,
        ).onSuccess { resp ->
            _marketplace.value = resp
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun mutateExtensionsMarketplace(
        request: MarketplaceMutationV2Request,
    ): Result<MarketplaceV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return client.mutateExtensionsMarketplace(request).onSuccess { resp ->
            _marketplace.value = resp
            _lastUpdatedAtMs.value = System.currentTimeMillis()
        }
    }

    suspend fun readProviderCapabilities(
        provider: ProviderId? = null,
        profile: String = "default",
    ): Result<List<ProviderCapabilities>> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return sessionClient.providerCapabilities(profile = profile, provider = provider)
    }

    suspend fun readProviderControls(
        provider: ProviderId,
        profile: String = "default",
        runtimeId: String? = null,
        cwd: String? = null,
    ): Result<ProviderControlCatalogResponse> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        return sessionClient.providerControls(
            profile = profile,
            provider = provider,
            runtimeId = runtimeId,
            cwd = cwd,
        )
    }

    fun providerIdFor(kind: AgentKind): ProviderId = kind.toProviderId()

    fun authStatusFor(kind: AgentKind): ProviderAuthStatus? = _authStatuses.value[kind.toProviderId()]

    fun avatarUrlFor(kind: AgentKind): String? {
        val ext = authStatusFor(kind)?.nativeExt as? JsonObject ?: return null
        val keys = listOf("avatarUrl", "avatar_url", "picture", "avatar", "photoUrl")
        for (key in keys) {
            val value = (ext[key] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    fun preflightFor(kind: AgentKind): PreflightProviderStatus? {
        val wire = kind.toProviderId().wire
        return _preflight.value?.providers?.firstOrNull { it.provider.equals(wire, ignoreCase = true) }
    }

    fun slotFor(kind: AgentKind): RuntimeSlotState? {
        val wire = kind.toProviderId().wire
        return _runtimeSlots.value[wire]
    }

    private fun mergeAuthPreservingQuotas(
        previous: ProviderAuthStatus?,
        incoming: ProviderAuthStatus,
    ): ProviderAuthStatus {
        if (incoming.quotas.isNotEmpty() || previous == null || previous.quotas.isEmpty()) return incoming
        // Orca rule: keep last-known quotas when a signed-in refresh omits/fails quota probe;
        // never wipe valid quota data unless the account actually signed out or changed profile.
        val keepQuotas = incoming.phase == AuthPhase.SIGNED_IN &&
            incoming.profile == previous.profile &&
            incoming.runtimeId == previous.runtimeId
        return if (keepQuotas) incoming.copy(quotas = previous.quotas) else incoming
    }

    private fun applyAuthList(resp: AuthStatusListResponse) {
        val prev = _authStatuses.value
        val map = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        resp.statuses.forEach { map[it.provider] = mergeAuthPreservingQuotas(prev[it.provider], it) }
        resp.status?.let { map[it.provider] = mergeAuthPreservingQuotas(prev[it.provider], it) }
        if (map.isNotEmpty()) {
            _authStatuses.value = map
            persistSnapshotsBestEffort()
        }
    }

    private fun updateSingleAuth(status: ProviderAuthStatus) {
        if (status.runtimeId != null) return
        val prev = _authStatuses.value
        val next = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        next.putAll(prev)
        next[status.provider] = mergeAuthPreservingQuotas(prev[status.provider], status)
        _authStatuses.value = next
        persistSnapshotsBestEffort()
    }
}

fun AgentKind.toProviderId(): ProviderId = when (this) {
    AgentKind.AGY -> ProviderId.AGY
    AgentKind.CLAUDE -> ProviderId.CLAUDE
    AgentKind.CODEX -> ProviderId.CODEX
    AgentKind.OPENCODE -> ProviderId.OPENCODE
    AgentKind.DSH -> ProviderId.DSH
}
