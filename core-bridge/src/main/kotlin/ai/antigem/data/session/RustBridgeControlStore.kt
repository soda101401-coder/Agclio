package ai.antigem.data.session

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.localSharedBridgeScope
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.EnumMap

/** One Rust auth-catalog observation, retained with its transport authority. */
data class ScopedRustAuthCatalog internal constructor(
    internal val sharedScope: String? = null,
    internal val connectionKey: String? = null,
    internal val rows: Map<ProviderId, ProviderAuthStatus> = emptyMap(),
    internal val runtimeRows: Map<Triple<String, ProviderId, String>, ProviderAuthStatus> = emptyMap(),
) {
    internal fun rowsFor(scope: String, connection: String): Map<ProviderId, ProviderAuthStatus> =
        rows.takeIf { sharedScope == scope && connectionKey == connection }.orEmpty()

    internal fun runtimeRowsFor(scope: String, connection: String) =
        runtimeRows.takeIf { sharedScope == scope && connectionKey == connection }.orEmpty()

    internal fun controlRow(scope: String, connection: String, profile: String, provider: ProviderId, runtime: String?) =
        if (runtime == null) rowsFor(scope, connection)[provider]?.takeIf { it.profile == profile && it.runtimeId == null }
        else runtimeRowsFor(scope, connection)[Triple(profile, provider, runtime)]
}

/**
 * Single Rust-backed control-plane state store shared across Settings and Chat.
 *
 * Exposes immutable read-only [StateFlow] snapshots and intent command methods backed by
 * Rust `local-bridge` `/api/v2/...` endpoints so Kotlin UI acts as a thin observer + command
 * sender rather than duplicating provider status polling, config caches, or lifecycle state.
 */
object RustBridgeControlStore {
    private const val MIN_REFRESH_INTERVAL_MS = 3_000L
    private const val REFOCUS_STALE_MS = 5 * 60_000L
    private const val PERIODIC_REFRESH_MS = 15 * 60_000L
    private const val TYPING_PREWARM_COOLDOWN_MS = 15_000L
    @Volatile private var startupSweptScope: String = ""
    private val pendingAuthRefresh = java.util.concurrent.atomic.AtomicBoolean(false)
    private val startupSweepMutex = Mutex()

    fun markPendingAuthRefresh() {
        pendingAuthRefresh.set(true)
    }

    fun consumePendingAuthRefresh(): Boolean = pendingAuthRefresh.getAndSet(false)
    private val lastTypingPrewarmAtMs = java.util.concurrent.ConcurrentHashMap<Triple<String, String, ProviderId>, Long>()
    private val selectedPrepareLocks = java.util.concurrent.ConcurrentHashMap<Triple<String, String, ProviderId>, Mutex>()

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

    private val _scopedAuthCatalog = MutableStateFlow(ScopedRustAuthCatalog())
    val scopedAuthCatalog: StateFlow<ScopedRustAuthCatalog> = _scopedAuthCatalog.asStateFlow()

    fun currentAuthRows(snapshot: ScopedRustAuthCatalog): Map<ProviderId, ProviderAuthStatus> =
        snapshot.rowsFor(RustPublicServices.sharedBridgeScope(), currentScopeKey())

    /** Prefers runtime-scoped observation when available, falling back to profile-level row. */
    fun currentAuthRow(
        snapshot: ScopedRustAuthCatalog,
        provider: ProviderId,
        profile: String? = null,
        runtimeId: String? = null,
    ): ProviderAuthStatus? {
        val scope = RustPublicServices.sharedBridgeScope()
        val connection = currentScopeKey()
        if (!runtimeId.isNullOrBlank() && !profile.isNullOrBlank()) {
            val normalizedProfile = profile.removePrefix("shared:")
            val runtimeRows = snapshot.runtimeRowsFor(scope, connection)
            runtimeRows[Triple(normalizedProfile, provider, runtimeId)]?.let { return it }
            runtimeRows[Triple(profile, provider, runtimeId)]?.let { return it }
        }
        return snapshot.rowsFor(scope, connection)[provider]
    }

    private fun publishAuthCatalog(snapshot: ScopedRustAuthCatalog) {
        _scopedAuthCatalog.value = snapshot
    }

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

    private val _lastControlError = MutableStateFlow<String?>(null)
    val lastControlError: StateFlow<String?> = _lastControlError.asStateFlow()

    private fun captureScope(): Pair<String, String> =
        RustPublicServices.sharedBridgeScope() to currentScopeKey()

    private fun isSameScope(captured: Pair<String, String>): Boolean =
        captured.first == RustPublicServices.sharedBridgeScope() && captured.second == currentScopeKey()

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
     * Refresh Rust-owned passive state without starting a CLI. The provider
     * control catalog stays in Rust and is projected only for the focused panel.
     */
    suspend fun warmControlSnapshots(
        @Suppress("UNUSED_PARAMETER") context: Context,
        profile: String? = null,
        @Suppress("UNUSED_PARAMETER") providers: Set<AgentKind> = emptySet(),
        force: Boolean = false,
        refocusAwayMs: Long = 0L,
    ) {
        if (!canQueryBridgeNow()) return
        val ageMs = System.currentTimeMillis() - _lastUpdatedAtMs.value
        val staleForRefocus = refocusAwayMs >= REFOCUS_STALE_MS && ageMs >= REFOCUS_STALE_MS
        if (force || staleForRefocus || ageMs >= PERIODIC_REFRESH_MS || currentScopeKey() != lastRefreshScope) {
            refreshAll(force = force || staleForRefocus, profile = profile)
        }
    }

    /**
     * Startup sequential warm-and-park sweep for enabled providers that lack a fresh Rust
     * At-Rest control/auth snapshot. Runs at most once per bridge scope (concurrency = 1
     * inside Rust) and parks each non-focused CLI immediately after capturing its snapshot.
     */
    suspend fun sweepStartupAtRestCatalogs(
        profile: String? = null,
        providers: Set<AgentKind> = emptySet(),
        activeProvider: AgentKind? = null,
        force: Boolean = false,
    ) {
        if (!canQueryBridgeNow()) return
        val scopeKey = currentScopeKey()
        if (!force && startupSweptScope == scopeKey) return
        startupSweepMutex.withLock {
            if (!canQueryBridgeNow()) return
            val lockedScope = currentScopeKey()
            if (!force && startupSweptScope == lockedScope) return
            val ordered = buildList {
                activeProvider?.toProviderId()?.let(::add)
                val pool = if (providers.isNotEmpty()) providers.map { it.toProviderId() } else listOf(
                    ProviderId.AGY, ProviderId.CLAUDE, ProviderId.CODEX, ProviderId.OPENCODE, ProviderId.DSH
                )
                pool.forEach { if (it !in this) add(it) }
            }
            if (ordered.isEmpty()) return
            val resp = client.prewarmProviders(
                providers = ordered,
                mode = "sweep",
                profile = profile,
                force = force,
            ).getOrNull() ?: return
            val failedDetails = resp.results.mapNotNull { item ->
                when {
                    item.status.equals("failed", ignoreCase = true) || !item.error.isNullOrBlank() ->
                        "${item.provider.wire}: ${item.error?.takeIf { it.isNotBlank() } ?: item.status}"
                    item.status.equals("skippedPressure", ignoreCase = true) ->
                        "${item.provider.wire}: skippedPressure"
                    else -> null
                }
            }
            if (failedDetails.isNotEmpty()) {
                _lastControlError.value = failedDetails.joinToString("; ")
            }
            if (resp.stoppedReason == null && resp.results.none { it.status.equals("failed", ignoreCase = true) }) {
                startupSweptScope = lockedScope
            }
            if (resp.warmedCount > 0) {
                refreshAll(force = true, profile = profile)
            }
        }
    }

    /**
     * Speculatively wakes only the currently selected CLI when the user starts typing a
     * non-trivial message, hiding cold-start latency inside typing time without waking peers.
     */
    suspend fun prewarmForTyping(kind: AgentKind, profile: String, runtimeId: String, cwd: String? = null) {
        if (!canQueryBridgeNow() || AuthPreferences.isRemoteEndpoint()) return
        val scope = RustPublicServices.localSharedBridgeScope(AgclioSessionClient.CAPABILITY) ?: return
        val connection = currentScopeKey()
        val pid = kind.toProviderId()
        val key = Triple(scope, "$connection\u0000$profile\u0000$runtimeId\u0000${cwd.orEmpty()}", pid)
        // The visible-chat request and explicit panel request await the same scoped
        // native prepare. A cache-only GET never enters this method.
        selectedPrepareLocks.computeIfAbsent(key) { Mutex() }.withLock {
            val now = System.currentTimeMillis()
            val prev = lastTypingPrewarmAtMs[key] ?: 0L
            if (now - prev < TYPING_PREWARM_COOLDOWN_MS) return@withLock
            val localUrl = AuthPreferences.currentBridgeHttpUrl
            val routeBound = AgclioV2ServicesClient(baseUrlProvider = { localUrl }, requestAuthorizer = { request ->
                check(!AuthPreferences.isRemoteEndpoint() && currentScopeKey() == connection &&
                    RustPublicServices.localSharedBridgeScope(AgclioSessionClient.CAPABILITY) == scope) {
                    "Typing prewarm route changed"
                }
                RustPublicServices.routeSharedBridge(request, scope, AgclioSessionClient.CAPABILITY)
            })
            val resp = routeBound.prewarmProviders(
                providers = listOf(pid),
                mode = "typing",
                profile = profile,
                runtimeId = runtimeId,
                cwd = cwd,
            ).getOrNull() ?: return@withLock
            currentCoroutineContext().ensureActive()
            if (resp.warmedCount > 0 && currentScopeKey() == connection &&
                RustPublicServices.localSharedBridgeScope(AgclioSessionClient.CAPABILITY) == scope) {
                lastTypingPrewarmAtMs[key] = System.currentTimeMillis()
                refreshLifecycle()
            }
        }
    }

    fun clear() {
        lastRefreshScope = ""
        startupSweptScope = ""
        lastTypingPrewarmAtMs.clear()
        selectedPrepareLocks.clear()
        publishAuthCatalog(ScopedRustAuthCatalog())
        _preflight.value = null
        _runtimeSlots.value = emptyMap()
        _dshPricing.value = null
        _agyConfig.value = null
        _agyCloudProjects.value = emptyList()
        _selectedAgyCloudProjectId.value = null
        _agyCloudError.value = null
        _marketplace.value = null
        _lastUpdatedAtMs.value = 0L
        _lastControlError.value = null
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
                publishAuthCatalog(ScopedRustAuthCatalog())
                _dshPricing.value = null
            }
            val captured = captureScope()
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
                        var firstError: String? = null
                        preflightDef.await().onSuccess { resp ->
                            if (isSameScope(captured)) {
                                if (_preflight.value != resp) _preflight.value = resp
                                if (_lifecyclePolicy.value != resp.lifecycle) _lifecyclePolicy.value = resp.lifecycle
                                anySuccess = true
                            }
                        }.onFailure { err -> if (firstError == null) firstError = err.message }
                        authDef.await()
                            .onSuccess { if (isSameScope(captured)) anySuccess = true }
                            .onFailure { err -> if (firstError == null) firstError = err.message }
                        lifecycleDef.await().onSuccess { resp ->
                            if (isSameScope(captured)) {
                                if (_lifecyclePolicy.value != resp.lifecycle) _lifecyclePolicy.value = resp.lifecycle
                                if (_runtimeSlots.value != resp.runtimes) _runtimeSlots.value = resp.runtimes
                                anySuccess = true
                            }
                        }.onFailure { err -> if (firstError == null) firstError = err.message }
                        dshPricingDef.await().onSuccess { resp ->
                            if (isSameScope(captured)) {
                                if (_dshPricing.value != resp) _dshPricing.value = resp
                                anySuccess = true
                            }
                        }.onFailure { err -> if (firstError == null) firstError = err.message }
                        slashSyncDef.await()
                        contextSyncDef.await()
                        if (isSameScope(captured)) {
                            if (anySuccess) {
                                lastRefreshScope = scopeKey
                                _lastUpdatedAtMs.value = System.currentTimeMillis()
                                _lastControlError.value = firstError
                            } else if (firstError != null) {
                                _lastControlError.value = firstError
                            }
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
                applyAuthList(resp, scope, connection)
                _lastUpdatedAtMs.value = System.currentTimeMillis()
                resp
            }.also { currentCoroutineContext().ensureActive() }
        }
    }

    suspend fun readScopedAuthStatus(
        provider: ProviderId, runtimeId: String, profile: String? = null,
        probe: Boolean = false, mayPublish: () -> Boolean = { true },
    ): Result<ProviderAuthStatus> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = captureScope()
        fun current() = isSameScope(captured) && mayPublish()
        if (!current()) return Result.failure(IllegalStateException("Auth scope changed"))
        val localUrl = AuthPreferences.currentBridgeHttpUrl
        val pinned = AgclioV2ServicesClient(baseUrlProvider = { localUrl }, requestAuthorizer = { request ->
            check(current()) { "Auth scope changed" }
            RustPublicServices.routeSharedBridge(request, captured.first, AgclioSessionClient.CAPABILITY).also {
                check(current()) { "Auth scope changed" }
            }
        })
        val result = if (probe) pinned.updateAuthStatus(AuthStatusUpdateRequest(provider, profile, probeOnly = true),
            runtimeId = runtimeId, requireNative = true)
            else pinned.getAuthStatus(provider, profile = profile, runtimeId = runtimeId)
        currentCoroutineContext().ensureActive()
        if (probe && result.isFailure && profile != null && current()) {
            // Unknown is not the previous account. Retire only the exact observation;
            // a failed probe must not authorize old staged choices under a changed login.
            forgetRuntimeAuth(profile.removePrefix("shared:"), provider, runtimeId, captured)
        }
        return result.mapCatching { status ->
            currentCoroutineContext().ensureActive()
            check(current() && status.runtimeId == runtimeId && status.provider == provider &&
                (profile == null || status.profile == profile.removePrefix("shared:"))) { "Auth scope changed" }
            updateSingleAuth(status, captured.first, captured.second)
            status
        }
    }
    suspend fun updateAuthStatus(request: AuthStatusUpdateRequest, runtimeId: String? = null): Result<ProviderAuthStatus> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val scope = RustPublicServices.sharedBridgeScope()
        val connection = currentScopeKey()
        return client.updateAuthStatus(request, runtimeId = runtimeId).mapCatching { status ->
            currentCoroutineContext().ensureActive()
            check(scope == RustPublicServices.sharedBridgeScope() && connection == currentScopeKey() &&
                status.provider == request.provider && (request.profile == null || request.profile == status.profile) &&
                (runtimeId == null || status.runtimeId == runtimeId)) { "Auth scope changed" }
            updateSingleAuth(status, scope, connection)
            _lastUpdatedAtMs.value = System.currentTimeMillis()
            status
        }
    }

    suspend fun refreshDshPricing(currency: String = "CNY"): Result<DshPricingV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = captureScope()
        return client.dshPricing(currency = currency).onSuccess { resp ->
            if (isSameScope(captured)) {
                _dshPricing.value = resp
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
        }
    }

    suspend fun refreshLifecycle(): Result<RuntimeLifecycleResponse> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = captureScope()
        return client.getRuntimeLifecycleWithStatus().onSuccess { resp ->
            if (isSameScope(captured)) {
                _lifecyclePolicy.value = resp.lifecycle
                _runtimeSlots.value = resp.runtimes
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
        }
    }

    suspend fun updateLifecyclePolicy(
        mode: RuntimeLifecycleMode? = null,
        idleReapSecs: Long? = null,
        strategy:String?=null,
    ): Result<RuntimeLifecyclePolicy> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = captureScope()
        val result = client.setRuntimeLifecycle(RuntimeLifecycleUpdateRequest(mode = mode, idleReapSecs = idleReapSecs,strategy=strategy))
        result.onSuccess { updated ->
            if (isSameScope(captured)) {
                _lifecyclePolicy.value = updated
                client.getRuntimeLifecycleWithStatus().onSuccess { resp ->
                    if (isSameScope(captured)) {
                        _lifecyclePolicy.value = resp.lifecycle
                        _runtimeSlots.value = resp.runtimes
                    }
                }
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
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
        val captured = captureScope()
        return client.agyConfig(runtimeId = runtimeId, generation = generation).onSuccess { resp ->
            if (isSameScope(captured)) {
                _agyConfig.value = resp.config
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
        }
    }

    suspend fun updateAgyConfig(request: AgyConfigUpdateV2Request): Result<AgyConfigV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = captureScope()
        return client.updateAgyConfig(request).onSuccess { resp ->
            if (isSameScope(captured)) {
                _agyConfig.value = resp.config
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
        }
    }

    // ---- AGY Cloud Projects (/api/v2/agy/cloud/projects) ----

    fun setAgyCloudEnabled(enabled: Boolean) {
        if (_agyCloudEnabled.value == enabled) return
        _agyCloudEnabled.value = enabled
        if (!enabled) clearAgyCloudState()
    }

    private data class CloudScope(val bridge: Pair<String, String>, val hub: String, val accountRevision: Long,
        val execution: Long)
    private data class ReviewedCloudOwner(val scope: CloudScope, val owner: AgyCloudOwnerV2)
    @Volatile private var reviewedCloudOwner: ReviewedCloudOwner? = null

    private fun cloudScope(): CloudScope = CloudScope(captureScope(), AuthPreferences.currentHubUrl,
        LocalServerManager.agyHubPreviewStatus.value.accountRevision, ai.antigem.data.remote.AgyAccounts.executionGeneration)

    fun currentAgyCloudOwner(): AgyCloudOwnerV2? =
        reviewedCloudOwner?.takeIf { it.scope == cloudScope() && _agyCloudEnabled.value }?.owner

    fun agyCloudProjectName(projectId: String?): String? = currentAgyCloudOwner()?.let {
        projectId?.let { id -> _agyCloudProjects.value.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } }
    }

    suspend fun refreshAgyCloudProjects(runtimeId: String? = null, generation: Long? = null): Result<List<AgyCloudProjectV2>> {
        if (!_agyCloudEnabled.value) return Result.success(emptyList())
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = cloudScope()
        val local = !AuthPreferences.isRemoteEndpoint()
        val binding = if (local) LocalServerManager.currentAgyHubRpcBinding() else null
        if (local && binding == null) return Result.failure(IllegalStateException("AGY Hub is not ready"))
        val target = runtimeId ?: binding?.runtimeId
        val nativeGeneration = generation ?: binding?.generation
        _agyCloudLoading.value = true
        return try {
            val receipt = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 180)
                .agyCloudProjects(runtimeId = target, generation = nativeGeneration).getOrThrow()
            check(captured == cloudScope() && _agyCloudEnabled.value) { "云端账户或 Hub 已变化，请刷新。" }
            val owner = checkNotNull(receipt.owner)
            reviewedCloudOwner = ReviewedCloudOwner(captured, owner)
            _agyCloudProjects.value = receipt.projects
            _agyCloudError.value = null
            val selected = _selectedAgyCloudProjectId.value
            if (selected != null && receipt.projects.none { it.id == selected }) _selectedAgyCloudProjectId.value = null
            _lastUpdatedAtMs.value = System.currentTimeMillis()
            Result.success(receipt.projects)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (captured == cloudScope()) {
                reviewedCloudOwner = null
                _agyCloudProjects.value = emptyList()
                _agyCloudError.value = failure.message
            }
            Result.failure(failure)
        } finally {
            _agyCloudLoading.value = false
        }
    }

    suspend fun mutateAgyCloudProject(command: AgyCloudMutationV2, current: () -> Boolean): Result<String> {
        fun verified() = current() && currentAgyCloudOwner() == command.owner && canQueryBridgeNow()
        if (!verified()) return Result.failure(IllegalStateException("云端项目来源已变化，请刷新。"))
        val result = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 120)
            .mutateAgyCloudProject(command, ::verified)
        if (result.isFailure && currentAgyCloudOwner() == command.owner) {
            // An ambiguous write needs an explicit fresh inventory before more mutations.
            reviewedCloudOwner = null
        }
        return result
    }

    fun selectAgyCloudProject(projectId: String?) {
        _selectedAgyCloudProjectId.value = projectId
    }

    fun clearAgyCloudState() {
        reviewedCloudOwner = null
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
        val captured = captureScope()
        return client.extensionsMarketplace(
            source = source,
            query = query,
            refresh = refresh,
            cacheOnly = cacheOnly,
        ).onSuccess { resp ->
            if (isSameScope(captured)) {
                _marketplace.value = resp
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
        }
    }

    suspend fun mutateExtensionsMarketplace(
        request: MarketplaceMutationV2Request,
    ): Result<MarketplaceV2Response> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust host is not running"))
        val captured = captureScope()
        return client.mutateExtensionsMarketplace(request).onSuccess { resp ->
            if (isSameScope(captured)) {
                _marketplace.value = resp
                _lastUpdatedAtMs.value = System.currentTimeMillis()
            }
        }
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

    /** Account identity for response fences only; never use this to infer live session readiness. */
    internal fun controlAccountBinding(profile: String, provider: ProviderId, runtime: String?): String? {
        val row = _scopedAuthCatalog.value.controlRow(RustPublicServices.sharedBridgeScope(), currentScopeKey(),
            profile.removePrefix("shared:"), provider, runtime) ?: return null
        val ext = row.nativeExt as? JsonObject
        val nativeAccountId = ((ext?.get("accountId") ?: ext?.get("serverId")) as? JsonPrimitive)?.contentOrNull
        return listOf(row.phase.name, nativeAccountId, row.email, row.accountLabel, row.authMode).joinToString("\u0000") { it.orEmpty() }
    }

    fun authStatusFor(kind: AgentKind): ProviderAuthStatus? = currentAuthRows(_scopedAuthCatalog.value)[kind.toProviderId()]

    fun avatarUrlFor(kind: AgentKind): String? {
        val ext = authStatusFor(kind)?.nativeExt as? JsonObject ?: return null
        val keys = listOf("avatarUrl", "avatar_url", "picture", "avatar", "photoUrl")
        for (key in keys) {
            val value = (ext[key] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!value.isNullOrBlank()) return value
        }
        return null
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

    @Synchronized
    private fun applyAuthList(resp: AuthStatusListResponse, scope: String, connection: String) {
        val previous = _scopedAuthCatalog.value.rowsFor(scope, connection)
        val map = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        resp.statuses.forEach { map[it.provider] = mergeAuthPreservingQuotas(previous[it.provider], it) }
        resp.status?.let { map[it.provider] = mergeAuthPreservingQuotas(previous[it.provider], it) }
        publishAuthCatalog(ScopedRustAuthCatalog(scope, connection, map,
            _scopedAuthCatalog.value.runtimeRowsFor(scope, connection)))
    }

    @Synchronized
    private fun forgetRuntimeAuth(profile: String, provider: ProviderId, runtime: String, scope: Pair<String, String>) {
        if (!isSameScope(scope)) return
        val previous = _scopedAuthCatalog.value
        val rows = previous.runtimeRowsFor(scope.first, scope.second)
        val key = Triple(profile, provider, runtime)
        if (key in rows) publishAuthCatalog(ScopedRustAuthCatalog(scope.first, scope.second,
            previous.rowsFor(scope.first, scope.second), rows - key))
    }

    @Synchronized
    private fun updateSingleAuth(status: ProviderAuthStatus, scope: String, connection: String) {
        if (!isSameScope(scope to connection)) return
        val previous = _scopedAuthCatalog.value.rowsFor(scope, connection)
        val scopedRows = _scopedAuthCatalog.value.runtimeRowsFor(scope, connection)
        val runtime = status.runtimeId
        if (runtime != null) {
            val key = Triple(status.profile, status.provider, runtime)
            publishAuthCatalog(ScopedRustAuthCatalog(scope, connection, previous,
                scopedRows + (key to mergeAuthPreservingQuotas(scopedRows[key], status))))
            return
        }
        val next = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        next.putAll(previous)
        next[status.provider] = mergeAuthPreservingQuotas(previous[status.provider], status)
        publishAuthCatalog(ScopedRustAuthCatalog(scope, connection, next, scopedRows))
    }
}

fun AgentKind.toProviderId(): ProviderId = when (this) {
    AgentKind.AGY -> ProviderId.AGY
    AgentKind.CLAUDE -> ProviderId.CLAUDE
    AgentKind.CODEX -> ProviderId.CODEX
    AgentKind.OPENCODE -> ProviderId.OPENCODE
    AgentKind.DSH -> ProviderId.DSH
}
