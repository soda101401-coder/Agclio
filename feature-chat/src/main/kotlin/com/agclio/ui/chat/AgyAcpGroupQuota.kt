package com.agclio.ui.chat

import android.app.Application
import com.agclio.data.agent.AgentNativeQuotaBucket
import com.agclio.data.agent.AgentQuotaGroup
import com.agclio.data.agent.AgentQuotaStatus
import com.agclio.data.agent.AgentQuotaWindow
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.acp.AgyAcpAccountOwner
import com.agclio.data.agent.acp.visibleAgyAcpAccount
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgyQuotaGroups
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

/** The account quota remains a native AGY observation, not an ACP turn statistic. */
internal fun projectAgyAcpGroupQuota(
    status: ProviderAuthStatus?, profile: String, runtime: String, accountEmail: String?, generation: String?,
): AgentQuotaStatus? {
    if (accountEmail.isNullOrBlank() || status?.provider != ProviderId.AGY ||
        status.phase != AuthPhase.SIGNED_IN || status.profile != profile.removePrefix("shared:") ||
        status.runtimeId != runtime || !accountEmail.equals(status.email, ignoreCase = true)) return null
    val summary = projectScopedAgyQuotaSummary(status, generation, null, null) ?: return null
    // QuotaWindowInfo historically has a default of 100%. Only real native
    // fractions participate; an omitted window/fraction is not a full quota.
    val rawGroups = ((status.nativeExt as? JsonObject)?.get("agyQuotaSummary") as? JsonObject)
        ?.get("groups") as? JsonArray ?: return null
    val confirmed = summary.copy(groups = summary.groups.mapIndexedNotNull { index, group ->
        val raw = rawGroups.getOrNull(index) as? JsonObject ?: return@mapIndexedNotNull null
        fun observed(window: String): Boolean = (((raw[window] as? JsonObject)?.get("remainingFraction") as? JsonPrimitive)
            ?.floatOrNull)?.let { it.isFinite() && it in 0f..1f } == true
        group.copy(fiveHour = group.fiveHour.takeIf { observed("fiveHour") },
            weekly = group.weekly.takeIf { observed("weekly") })
    })
    val groups = AgyQuotaGroups.groups(confirmed).mapNotNull { group ->
        group.headerWindows.filter { it.remaining.isFinite() && it.remaining in 0f..1f }
            .map { AgentQuotaWindow(it.label, it.remaining, it.resetIso) }
            .takeIf { it.isNotEmpty() }?.let { AgentQuotaGroup(group.title, it) }
    }
    return groups.takeIf { it.isNotEmpty() }?.let {
        AgentQuotaStatus(groups = it, observedAtMs = status.updatedAtMs,
            nativeBuckets = it.flatMap { group -> group.windows.mapIndexed { index, window ->
                AgentNativeQuotaBucket(group.label, "${group.label}:$index", window.label,
                    window.remaining, null, window.resetIso, null, null)
            } })
    }
}

internal fun nativeAcpAccountEmail(receipt: JsonElement): String? {
    val obj = receipt as? JsonObject ?: return null
    if ((obj["state"] as? JsonPrimitive)?.contentOrNull != "authenticated") return null
    val accounts = (obj["accounts"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    val active = accounts.filter { (it["active"] as? JsonPrimitive)?.booleanOrNull == true }
    val account = if (active.isEmpty()) accounts.singleOrNull() else active.singleOrNull()
    return (account?.get("email") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

internal fun ChatViewModel.observeAgyAcpGroupQuota(conversationId: String?) = flow {
    val app = getApplication<Application>()
    if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) { emit(null); return@flow }
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId }
    val backend = rustAcpBackend
    val live = conversation?.takeUnless { backend.isDraft(it.id) }
    // A live ACP session must never borrow the currently selected Linux runtime.
    val runtime = if (live != null) backend.sessionRuntimeId(live.id) else RuntimeEnvironments.current(app).id
    if (runtime == null) { emit(null); return@flow }
    val profile = rustSessionHub.chatStorageProfile()
    val transport = RustBridgeControlStore.authProjectionScope()
    val accountOwner = AgyAcpAccountOwner(profile, runtime, transport)
    fun current(): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode ||
            rustSessionHub.chatStorageProfile() != profile || RustBridgeControlStore.authProjectionScope() != transport) return false
        val selected = store.currentConversation.value
        if (selected?.id != conversationId) return false
        return if (live != null) selected?.acpProvider == "agy" && backend.sessionRuntimeId(live.id) == runtime
        else (selected?.acpProvider == "agy" || AcpPreferences.get(app).selection(AgentKind.AGY) == "acp") &&
            RuntimeEnvironments.current(app).id == runtime
    }
    if (!current()) { emit(null); return@flow }
    val nativeAuth = live != null && backend.currentCapabilities(live.id)?.supportsNativeAction("auth_status") == true
    val nativeEmail = if (nativeAuth) {
        val snapshot = backend.observeFocusedSnapshot(checkNotNull(live).id).first()
        val key = snapshot?.key?.takeIf { it.provider == ProviderId.ACP && it.profile == profile.removePrefix("shared:") }
        key?.let {
            rustSessionHub.client.nativeAction(it, "auth_status", runtimeId = runtime,
                mayDispatch = ::current, prepareHostTransport = false).getOrNull()?.let(::nativeAcpAccountEmail)
        }
    } else null
    if (nativeAuth && nativeEmail == null) { emit(null); return@flow }
    var expectedEmail = nativeEmail
    fun project(catalog: com.agclio.data.session.ScopedRustAuthCatalog): AgentQuotaStatus? {
        if (!current()) return null
        val status = RustBridgeControlStore.currentAuthRow(catalog, ProviderId.AGY, profile, runtime)
        // AGY ACP and Hub use the same profile's host-managed AGY home. If ACP
        // offers native account status above, that independent identity wins.
        // Older AGY ACP versions use the already confirmed active account card.
        if (!nativeAuth && expectedEmail == null) {
            expectedEmail = visibleAgyAcpAccount(accountOwner, observedAgyAcpAccount.value, status)
                ?.takeIf { it.verifiedSession && it.state == "authenticated" }?.email
        }
        val generation = LocalServerManager.currentAgyHubRpcBinding(runtime)?.generation?.toString()
        return projectAgyAcpGroupQuota(status, profile, runtime, expectedEmail, generation)
    }
    val cached = RustBridgeControlStore.scopedAuthCatalog.value
    emit(project(cached))
    val status = RustBridgeControlStore.currentAuthRow(cached, ProviderId.AGY, profile, runtime)
    // This flow is collected only while the user actually opens the quota panel.
    // Hub is not the ACP executor; only refresh an already connected native
    // account service. Never start a Hub solely to populate this panel.
    if (current() && LocalServerManager.currentAgyHubRpcBinding(runtime) != null &&
        (status == null || System.currentTimeMillis() - status.updatedAtMs > 30_000L)) {
        RustBridgeControlStore.readScopedAuthStatus(ProviderId.AGY, runtime, profile,
            probe = true, mayPublish = ::current)
    }
    emitAll(combine(
        RustBridgeControlStore.scopedAuthCatalog, store.currentConversation, runtimeSelection,
        AgentPersistentStorage.observeActiveProfile(app), observedAgyAcpAccount,
    ) { catalog, _, _, _, _ -> project(catalog) }.distinctUntilChanged())
}.distinctUntilChanged()
