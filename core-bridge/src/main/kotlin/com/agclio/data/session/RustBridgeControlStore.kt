package com.agclio.data.session

import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localSharedBridgeScope
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.catch
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalAgentLifecycleSignal
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableSharedFlow
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.DshLocalRuntime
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
    private val pendingAuthRefresh = java.util.concurrent.atomic.AtomicBoolean(false)

    fun markPendingAuthRefresh() {
        pendingAuthRefresh.set(true)
    }

    fun consumePendingAuthRefresh(): Boolean = pendingAuthRefresh.getAndSet(false)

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

    private val authObserverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var appContext: Context? = null
    @Volatile private var authObservationStarted = false
    private val _scopedAuthCatalog = MutableStateFlow(ScopedRustAuthCatalog())
    val scopedAuthCatalog: StateFlow<ScopedRustAuthCatalog> = _scopedAuthCatalog.asStateFlow()
    private val preflightRefreshSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** One application-owned observation, shared by all settings/chat surfaces.
     * It runs only while the existing host is available and the app is visible.
     * Neither joining nor reconnecting requests native auth or starts a CLI. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Synchronized
    fun initializeAuthObservation(context: Context) {
        if (authObservationStarted) return
        authObservationStarted = true
        val app = context.applicationContext
        appContext = app
        val prefs = AuthPreferences.getInstance(app)
        val runtimeIdFlow = RuntimeEnvironments.observeCurrent(app)
            .map { it.id }
            .distinctUntilChanged()
        authObserverScope.launch {
            val routeSignals = combine(
                AgentPersistentStorage.observeActiveProfile(app),
                prefs.observeBridgeEndpoints(),
                prefs.observeRemoteRequestHeaders(),
                prefs.observeRemoteMode(),
                LocalServerManager.rustHostStatus,
            ) { localProfile, _, _, _, _ ->
                val profile = if (AuthPreferences.isRemoteEndpoint()) "default" else localProfile
                AuthCatalogOwner(captureScope(), profile)
            }
            combine(routeSignals, runtimeIdFlow, LocalAgentLifecycleSignal.window) { owner, runtimeId, window ->
                val preflightRuntime = if (AuthPreferences.isRemoteEndpoint()) null else runtimeId
                Triple(owner, preflightRuntime, window.foreground && canQueryBridgeNow())
            }.distinctUntilChanged().collectLatest { (owner, preflightRuntime, available) ->
                prepareAuthObservation(owner)
                val profile = owner.profile ?: return@collectLatest
                if (!available) return@collectLatest
                var retries = 0
                val base = AuthPreferences.currentBridgeHttpUrl
                val observer = AgclioSessionClient(baseUrlProvider = { base }, requestAuthorizer = { raw ->
                    check(isCurrentAuthOwner(owner)) { "Auth scope changed" }
                    RustPublicServices.routeSharedBridge(raw, owner.scope.first, AgclioSessionClient.CAPABILITY).also {
                        check(isCurrentAuthOwner(owner)) { "Auth scope changed" }
                    }
                })
                try {
                    observer.observeAuthCatalog(
                        profile = profile,
                        preflightRuntimeId = preflightRuntime,
                        refreshPreflightTrigger = preflightRefreshSignal,
                    ).retryWhen { failure, _ ->
                        if (failure is CancellationException) throw failure
                        markAuthObservationDisconnected(owner)
                        if (!isCurrentAuthOwner(owner) || failure is AuthCatalogDisconnected && !failure.retryable) false
                        else { delay(computeFullJitterBackoffMs(retries++)); true }
                    }.catch { failure ->
                        if (failure is CancellationException) throw failure
                        markAuthObservationDisconnected(owner)
                    }.collect { frame ->
                        if (isCurrentAuthOwner(owner)) {
                            retries = 0
                            publishAuthFrame(owner, frame)
                        }
                    }
                } finally {
                    markAuthObservationDisconnected(owner)
                }
            }
        }
        // Event-driven CLI install/uninstall watcher: nudges the already-open authCatalog WS
        // to re-stat rootfs binaries in place (falling back to HTTP only if WS is not live).
        authObserverScope.launch {
            val cliInventoryFlow = LocalCliJobs.observe(app)
                .map { jobs ->
                    jobs.entries
                        .sortedBy { it.key }
                        .joinToString(",") { (agent, state) -> "$agent:${state.inventoryRevision}:${state.running}" }
                }
                .distinctUntilChanged()
            val dshInstallFlow = DshLocalRuntime.status
                .map { "${it.runtimeId}:${it.installed}:${it.missingExecutable}:${it.phase}" }
                .distinctUntilChanged()
            combine(cliInventoryFlow, dshInstallFlow) { cli, dsh -> "$cli|$dsh" }
                .distinctUntilChanged()
                .drop(1)
                .collectLatest {
                    if (!canQueryBridgeNow()) return@collectLatest
                    if (_scopedAuthCatalog.value.liveTransport) {
                        preflightRefreshSignal.tryEmit(Unit)
                    } else {
                        val profile = if (AuthPreferences.isRemoteEndpoint()) "default" else AgentPersistentStorage.activeProfile(app)
                        refreshPreflight(profile = profile, runtimeId = activeLocalRuntimeId())
                    }
                }
        }
    }

    private fun isCurrentAuthOwner(owner: AuthCatalogOwner): Boolean =
        owner.scope == captureScope() && owner.profile != null

    @Synchronized
    private fun prepareAuthObservation(owner: AuthCatalogOwner) {
        val previous = _scopedAuthCatalog.value
        if (previous.sharedScope != owner.scope.first || previous.connectionKey != owner.scope.second ||
            previous.observedProfile != null && previous.observedProfile != owner.profile) {
            publishAuthCatalog(ScopedRustAuthCatalog(owner.scope.first, owner.scope.second, observedProfile = owner.profile))
        } else if (previous.liveTransport || previous.observedProfile != owner.profile) {
            publishAuthCatalog(previous.copy(liveTransport = false, observedProfile = owner.profile))
        }
    }

    @Synchronized
    private fun publishAuthFrame(owner: AuthCatalogOwner, frame: AuthCatalogFrame) {
        if (!isCurrentAuthOwner(owner)) return
        val previous = _scopedAuthCatalog.value
        reduceAuthCatalogFrame(previous, owner, frame)?.let(::publishAuthCatalog)
        frame.preflight?.let { incoming ->
            if (incoming.profile == owner.profile && _preflight.value != incoming) {
                _preflight.value = incoming
            }
        }
    }

    @Synchronized
    private fun markAuthObservationDisconnected(owner: AuthCatalogOwner) {
        if (!isCurrentAuthOwner(owner)) return
        val previous = _scopedAuthCatalog.value
        if (previous.sharedScope == owner.scope.first && previous.connectionKey == owner.scope.second &&
            previous.observedProfile == owner.profile && previous.liveTransport) {
            publishAuthCatalog(previous.copy(liveTransport = false))
        }
    }

    private fun ownsAuthProjection(scope: String, connection: String): Boolean =
        _scopedAuthCatalog.value.let { it.sharedScope == scope && it.connectionKey == connection && it.catalogEpoch != null }

    @Synchronized
    private fun clearAuthProjectionIfUnowned() {
        if (!ownsAuthProjection(RustPublicServices.sharedBridgeScope(), currentScopeKey())) publishAuthCatalog(ScopedRustAuthCatalog())
    }

    data class AcpProviderAuthSnapshot(
        val providerId: String,
        val runtimeId: String?,
        val phase: AuthPhase,
        val state: String?,
        val accountLabel: String?,
        val email: String?,
        val error: String?,
        val needsLogin: Boolean,
        val generation: Long,
    )

    fun currentAuthRows(snapshot: ScopedRustAuthCatalog): Map<ProviderId, ProviderAuthStatus> =
        snapshot.rowsFor(RustPublicServices.sharedBridgeScope(), currentScopeKey())

    /** Live per-engine ACP auth status projected from Rust's unified AuthCatalog (`nativeExt.acpProviders`). */
    fun currentAcpProviderAuth(
        snapshot: ScopedRustAuthCatalog,
        acpProviderId: String,
    ): AcpProviderAuthSnapshot? {
        val acpRow = currentAuthRows(snapshot)[ProviderId.ACP] ?: return null
        val providers = (acpRow.nativeExt as? kotlinx.serialization.json.JsonObject)
            ?.get("acpProviders") as? kotlinx.serialization.json.JsonObject ?: return null
        val entry = providers[acpProviderId] as? kotlinx.serialization.json.JsonObject ?: return null
        fun str(key: String) = (entry[key] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
        val phase = when (str("phase")) {
            "signedIn" -> AuthPhase.SIGNED_IN
            "signedOut" -> AuthPhase.SIGNED_OUT
            "signingIn" -> AuthPhase.SIGNING_IN
            "expired" -> AuthPhase.EXPIRED
            "error" -> AuthPhase.ERROR
            else -> AuthPhase.UNKNOWN
        }
        val state = str("state") ?: when (phase) {
            AuthPhase.SIGNED_IN -> "authenticated"
            AuthPhase.SIGNED_OUT -> "unauthenticated"
            else -> null
        }
        val needsLogin = (entry["needsLogin"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.content?.toBooleanStrictOrNull() ?: (phase == AuthPhase.SIGNED_OUT)
        val generation = (entry["generation"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.content?.toLongOrNull() ?: 0L
        return AcpProviderAuthSnapshot(
            providerId = acpProviderId,
            runtimeId = str("runtimeId"),
            phase = phase,
            state = state,
            accountLabel = str("accountLabel"),
            email = str("email"),
            error = str("error"),
            needsLogin = needsLogin,
            generation = generation,
        )
    }

    /** The transport scope (including host generation) owns this projection. */
    fun authProjectionScope(): Pair<String, String> = captureScope()

    /** An explicit runtime never borrows a profile-wide or other runtime's account. */
    fun currentAuthRow(
        snapshot: ScopedRustAuthCatalog,
        provider: ProviderId,
        profile: String? = null,
        runtimeId: String? = null,
    ): ProviderAuthStatus? {
        val (scope, connection) = captureScope()
        return snapshot.visibleRow(scope, connection, provider, profile, runtimeId)
    }

    private fun publishAuthCatalog(snapshot: ScopedRustAuthCatalog) {
        _scopedAuthCatalog.value = snapshot
    }

    private val _preflight = MutableStateFlow<PreflightResponse?>(null)
    val preflight: StateFlow<PreflightResponse?> = _preflight.asStateFlow()

    private val _runtimeSlots = MutableStateFlow<Map<String, RuntimeSlotState>>(emptyMap())
    val runtimeSlots: StateFlow<Map<String, RuntimeSlotState>> = _runtimeSlots.asStateFlow()

    private val _dshPricing = MutableStateFlow<DshPricingV2Response?>(null)
    val dshPricing: StateFlow<DshPricingV2Response?> = _dshPricing.asStateFlow()

    private val _agyConfig = MutableStateFlow<AgyGlobalConfigV2?>(null)
    val agyConfig: StateFlow<AgyGlobalConfigV2?> = _agyConfig.asStateFlow()

    @Volatile private var cloudContext: Context? = null
    private val cloudRefreshMutex = Mutex()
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

    private fun activeLocalRuntimeId(): String? =
        if (AuthPreferences.isRemoteEndpoint()) null
        else appContext?.let { RuntimeEnvironments.current(it).id }

    private fun currentScopeKey(profile: String? = null): String {
        val base = if (AuthPreferences.isRemoteEndpoint()) "remote:${AuthPreferences.currentBridgeHttpUrl}"
        else "local:${LocalServerManager.rustHostConnection().generation}"
        val scopedProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
            ?: RustPublicServices.sharedBridgeScope().trim().takeIf { it.isNotEmpty() }
        return if (scopedProfile != null) "$base|profile:$scopedProfile" else base
    }

    /** Fast, zero-subprocess preflight refresh scoped to the active profile and local runtime. */
    suspend fun refreshPreflight(
        profile: String? = null,
        runtimeId: String? = activeLocalRuntimeId(),
    ): Result<PreflightResponse> {
        if (!canQueryBridgeNow()) return Result.failure(IllegalStateException("Rust bridge offline"))
        val captured = captureScope()
        return client.getPreflight(profile = profile, runtimeId = runtimeId).onSuccess { resp ->
            if (isSameScope(captured) && _preflight.value != resp) {
                _preflight.value = resp
            }
        }
    }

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
        if (force || staleForRefocus || ageMs >= PERIODIC_REFRESH_MS || currentScopeKey(profile) != lastRefreshScope) {
            refreshAll(force = force || staleForRefocus, profile = profile)
        }
    }

    fun clear() {
        lastRefreshScope = ""
        clearAuthProjectionIfUnowned()
        _preflight.value = null
        _runtimeSlots.value = emptyMap()
        _dshPricing.value = null
        _agyConfig.value = null
        clearAgyCloudState()
        _lastUpdatedAtMs.value = 0L
        _lastControlError.value = null
    }

    /**
     * Pulls the unified Rust V2 control snapshot (preflight + auth catalog + runtime lifecycle slots).
     * Never forces a cold Rust host boot on its own; skips cleanly when the host is stopped.
     */
    suspend fun refreshAll(force: Boolean = false, profile: String? = null) {
        if (!canQueryBridgeNow()) return
        val scopeKey = currentScopeKey(profile)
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
                clearAuthProjectionIfUnowned()
                _dshPricing.value = null
                _agyConfig.value = null
                clearAgyCloudState()
                _lastControlError.value = null
            }
            val captured = captureScope()
            _refreshing.value = true
            try {
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        val preflightDef = async { client.getPreflight(profile = profile, runtimeId = activeLocalRuntimeId()) }
                        val authDef = async { refreshAuthStatuses(profile) }
                        val lifecycleDef = async { client.getRuntimeLifecycleWithStatus() }
                        val dshPricingDef = async { client.dshPricing() }
                        val syncProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
                            ?: RustPublicServices.sharedBridgeScope().trim().takeIf { it.isNotEmpty() }
                        val slashSyncDef = async { syncProfile?.let { p -> runCatching { com.agclio.data.remote.CustomSlashCommands.syncFromRust(p) } } }
                        val contextSyncDef = async { syncProfile?.let { p -> runCatching { com.agclio.data.context.GlobalContext.syncFromRust(p) } } }

                        var anySuccess = false
                        var firstError: String? = null
                        preflightDef.await().onSuccess { resp ->
                            if (isSameScope(captured)) {
                                if (_preflight.value != resp) _preflight.value = resp
                                anySuccess = true
                            }
                        }.onFailure { err -> if (firstError == null) firstError = err.message }
                        authDef.await()
                            .onSuccess { if (isSameScope(captured)) anySuccess = true }
                            .onFailure { err -> if (firstError == null) firstError = err.message }
                        lifecycleDef.await().onSuccess { resp ->
                            if (isSameScope(captured)) {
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

    @Synchronized
    fun initializeAgyCloud(context: Context) {
        if (cloudContext != null) return
        cloudContext = context.applicationContext
        // Adopt the existing saved preference; only this store owns it now.
        _agyCloudEnabled.value = context.getSharedPreferences("agy_cloud", Context.MODE_PRIVATE)
            .getBoolean("enabled", false)
    }

    fun setAgyCloudEnabled(enabled: Boolean) {
        if (_agyCloudEnabled.value == enabled) return
        cloudContext?.getSharedPreferences("agy_cloud", Context.MODE_PRIVATE)?.edit()?.putBoolean("enabled", enabled)?.apply()
        _agyCloudEnabled.value = enabled
        if (!enabled) clearAgyCloudState()
    }

    private data class CloudScope(val bridge: Pair<String, String>, val hub: String, val profile: String,
        val selectedRuntime: String?, val runtime: String?, val generation: Long?, val accountRevision: Long,
        val execution: Long)
    private data class ReviewedCloudOwner(val scope: CloudScope, val owner: AgyCloudOwnerV2)
    @Volatile private var reviewedCloudOwner: ReviewedCloudOwner? = null

    private fun cloudProfile(): String = if (AuthPreferences.isRemoteEndpoint()) "default" else
        cloudContext?.let { com.agclio.data.local.AgentPersistentStorage.activeProfile(it) } ?: "default"

    private fun cloudRuntime(): String? = if (AuthPreferences.isRemoteEndpoint()) null else
        cloudContext?.let { com.agclio.data.local.RuntimeEnvironments.current(it).id }

    private fun cloudScope(runtime: String? = cloudRuntime()): CloudScope = CloudScope(
        captureScope(), AuthPreferences.currentHubUrl, cloudProfile(), cloudRuntime(), runtime,
        runtime?.let { LocalServerManager.currentAgyHubRpcBinding(it)?.generation },
        runtime?.let(LocalServerManager::agyHubAccountRevision) ?: 0L,
        com.agclio.data.remote.AgyAccounts.executionGeneration,
    )

    /** A cloud VM operation is pinned to its conversation and storage/Bridge scope,
     * not the Hub corresponding to the currently focused model or workspace. */
    data class AgySessionScope internal constructor(val profile: String, val bridge: String, val connection: String)

    fun captureAgySessionScope(): AgySessionScope = AgySessionScope(
        cloudProfile(), RustPublicServices.sharedBridgeScope(), AuthPreferences.currentBridgeHttpUrl,
    )

    suspend fun agySessionAction(scope: AgySessionScope, conversationId: String, action: String,
        params: JsonObject, runtimeId: String? = null): Result<kotlinx.serialization.json.JsonElement> {
        fun current() = captureAgySessionScope() == scope
        if (!current()) return Result.failure(IllegalStateException("AGY 会话来源已变化"))
        return sessionClient.nativeAction(SessionKey(scope.profile, ProviderId.AGY, conversationId),
            action, params, runtimeId = runtimeId, mayDispatch = ::current, prepareHostTransport = false
        ).mapCatching { check(current()) { "AGY 会话来源已变化" }; it }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    fun currentAgyCloudOwner(): AgyCloudOwnerV2? =
        reviewedCloudOwner?.takeIf { it.scope == cloudScope(it.scope.runtime) && _agyCloudEnabled.value }?.owner

    fun agyCloudProjectName(projectId: String?): String? = currentAgyCloudOwner()?.let {
        projectId?.let { id -> _agyCloudProjects.value.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } }
    }

    suspend fun refreshAgyCloudProjects(runtimeId: String? = null, generation: Long? = null,
        prepare: Boolean = false): Result<List<AgyCloudProjectV2>> = cloudRefreshMutex.withLock {
        if (!_agyCloudEnabled.value) return@withLock Result.success(emptyList())
        val local = !AuthPreferences.isRemoteEndpoint()
        val requestedProfile = cloudProfile()
        val requestedRuntime = cloudRuntime()
        val requestedEndpoint = AuthPreferences.currentHubUrl
        val requestedExecution = com.agclio.data.remote.AgyAccounts.executionGeneration
        fun sameSelection() = _agyCloudEnabled.value && local == !AuthPreferences.isRemoteEndpoint() &&
            requestedProfile == cloudProfile() && requestedRuntime == cloudRuntime() &&
            (local || requestedEndpoint == AuthPreferences.currentHubUrl) && requestedExecution == com.agclio.data.remote.AgyAccounts.executionGeneration
        val target = runtimeId ?: requestedRuntime
        var captured: CloudScope? = null
        _agyCloudLoading.value = true
        try {
            if (local && prepare) {
                val app = checkNotNull(cloudContext) { "云端项目入口未初始化。" }
                LocalServerManager.prepareLocalChatHost(app)
                check(sameSelection()) { "云端项目来源已变化，请刷新。" }
                LocalServerManager.prepareAgyChat(app, checkNotNull(target))
            }
            check(sameSelection()) { "云端项目来源已变化，请刷新。" }
            check(canQueryBridgeNow()) { "Rust host is not running" }
            val binding = if (local) LocalServerManager.currentAgyHubRpcBinding(target) else null
            check(!local || binding != null) { "AGY Hub is not ready" }
            check(generation == null || binding == null || generation == binding.generation) { "AGY Hub 已变化，请刷新。" }
            val nativeGeneration = generation ?: binding?.generation
            val scope = cloudScope(target)
            captured = scope
            if (currentAgyCloudOwner() == null) {
                reviewedCloudOwner = null
                _agyCloudProjects.value = emptyList()
            }
            val receipt = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 180)
                .agyCloudProjects(runtimeId = target, generation = nativeGeneration, profile = requestedProfile).getOrThrow()
            check(sameSelection() && scope == cloudScope(target)) { "云端账户或 Hub 已变化，请刷新。" }
            val owner = checkNotNull(receipt.owner)
            reviewedCloudOwner = ReviewedCloudOwner(scope, owner)
            _agyCloudProjects.value = receipt.projects
            _agyCloudError.value = null
            val selected = _selectedAgyCloudProjectId.value
            if (selected != null && receipt.projects.none { it.id == selected }) _selectedAgyCloudProjectId.value = null
            Result.success(receipt.projects)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (sameSelection() && (captured == null || captured == cloudScope(target))) {
                // No native receipt means no reviewed mutation target. A cloud failure
                // is never converted into a local workspace or another account's list.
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
        ).onSuccess {
            if (isSameScope(captured)) _lastUpdatedAtMs.value = System.currentTimeMillis()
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
    fun controlAccountBinding(profile: String, provider: ProviderId, runtime: String?): String? {
        val row = _scopedAuthCatalog.value.controlRow(RustPublicServices.sharedBridgeScope(), currentScopeKey(),
            profile.removePrefix("shared:"), provider, runtime) ?: return null
        val nativeAccountId = row.resolvedAccountOrServerId
        return listOf(row.phase.name, nativeAccountId, row.email, row.accountLabel, row.authMode).joinToString("\u0000") { it.orEmpty() }
    }

    fun authStatusFor(kind: AgentKind): ProviderAuthStatus? = currentAuthRows(_scopedAuthCatalog.value)[kind.toProviderId()]

    fun avatarUrlFor(kind: AgentKind): String? =
        authStatusFor(kind)?.canonicalMeta?.avatarUrl?.takeIf { it.isNotBlank() }


    @Synchronized
    private fun applyAuthList(resp: AuthStatusListResponse, scope: String, connection: String) {
        if (!isSameScope(scope to connection) || ownsAuthProjection(scope, connection)) return
        val projection = _scopedAuthCatalog.value
        if (projection.observedProfile != null && projection.observedProfile != resp.profile) return
        val previous = projection.rowsFor(scope, connection)
        val map = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        resp.statuses.forEach { map[it.provider] = selectNewerAuthStatus(previous[it.provider], it) }
        resp.status?.let { map[it.provider] = selectNewerAuthStatus(previous[it.provider], it) }
        publishAuthCatalog(ScopedRustAuthCatalog(scope, connection, map,
            projection.runtimeRowsFor(scope, connection), observedProfile = projection.observedProfile))
    }

    @Synchronized
    private fun forgetRuntimeAuth(profile: String, provider: ProviderId, runtime: String, scope: Pair<String, String>) {
        if (!isSameScope(scope)) return
        val previous = _scopedAuthCatalog.value
        val rows = previous.runtimeRowsFor(scope.first, scope.second)
        val key = Triple(profile, provider, runtime)
        val old = rows[key] ?: return
        publishAuthCatalog(previous.copy(runtimeRows = rows - key,
            failedNativeRows = if (previous.catalogEpoch != null) previous.failedNativeRows + (key to old) else emptyMap()))
    }

    @Synchronized
    private fun updateSingleAuth(status: ProviderAuthStatus, scope: String, connection: String) {
        if (!isSameScope(scope to connection) || ownsAuthProjection(scope, connection)) return
        val projection = _scopedAuthCatalog.value
        if (projection.observedProfile != null && projection.observedProfile != status.profile) return
        val previous = projection.rowsFor(scope, connection)
        val scopedRows = projection.runtimeRowsFor(scope, connection)
        val runtime = status.runtimeId
        if (runtime != null) {
            val key = Triple(status.profile, status.provider, runtime)
            publishAuthCatalog(ScopedRustAuthCatalog(scope, connection, previous,
                scopedRows + (key to selectNewerAuthStatus(scopedRows[key], status)), observedProfile = projection.observedProfile))
            return
        }
        val next = EnumMap<ProviderId, ProviderAuthStatus>(ProviderId::class.java)
        next.putAll(previous)
        next[status.provider] = selectNewerAuthStatus(previous[status.provider], status)
        publishAuthCatalog(ScopedRustAuthCatalog(scope, connection, next, scopedRows, observedProfile = projection.observedProfile))
    }
}

/** Rejects out-of-order stale HTTP replies; quota retention is owned by Rust `auth_catalog`. */
internal fun selectNewerAuthStatus(
    previous: ProviderAuthStatus?,
    incoming: ProviderAuthStatus,
): ProviderAuthStatus {
    if (previous != null && previous.profile == incoming.profile &&
        previous.provider == incoming.provider && previous.runtimeId == incoming.runtimeId &&
        previous.updatedAtMs > 0 && incoming.updatedAtMs > 0 &&
        incoming.updatedAtMs < previous.updatedAtMs) return previous
    return incoming
}


fun AgentKind.toProviderId(): ProviderId = when (this) {
    AgentKind.AGY -> ProviderId.AGY
    AgentKind.CLAUDE -> ProviderId.CLAUDE
    AgentKind.CODEX -> ProviderId.CODEX
    AgentKind.OPENCODE -> ProviderId.OPENCODE
    AgentKind.DSH -> ProviderId.DSH
}
