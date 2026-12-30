package com.agclio.ui.chat

import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.ScopedRustAuthCatalog
import com.agclio.data.session.SessionRunDirectory
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.toProviderId
import com.agclio.data.session.toAgentRunSnapshot
import com.agclio.data.session.toLinkedVoiceOperation
import com.agclio.data.agent.AgentChatBackend
import android.app.Application
import androidx.lifecycle.viewModelScope
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ModelQuota
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.QuotaWindowUi
import com.agclio.domain.model.ModelGroupPrefs
import com.agclio.domain.model.QuotaAgent
import com.agclio.data.agent.AgentChatOptionsBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import com.agclio.ui.chat.ChatViewModel.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.buildActiveRunStatesFlow(): StateFlow<SessionRunDirectory> {
    val routes = combine(
        com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
        endpointChanges,
        authPreferences.observeRemoteRequestHeaders(),
        com.agclio.data.local.LocalServerManager.rustHostStatus,
    ) { _, _, headers, hostStatus ->
        val profile = rustSessionHub.chatStorageProfile()
        val host = backendRegistry.rustBackend(ProviderId.CODEX).currentRunHost()
        Triple(profile, host, AuthPreferences.isRemoteEndpoint() ||
            hostStatus is com.agclio.data.local.LocalServerStatus.Running) to headers
    }.distinctUntilChanged()
    val background = routes.flatMapLatest { (route, _) ->
        val (profile, host, available) = route
        if (!available) flowOf(emptyList<com.agclio.data.session.ScopedSessionRun>())
        else rustSessionHub.client.observeRunDirectory(profile).map { rows ->
            rows.map { row -> com.agclio.data.session.ScopedSessionRun(
                com.agclio.data.session.SessionRunOwner(row.key, host),
                row.toAgentRunSnapshot(), row.revision, row.bridgeEpoch, row.toLinkedVoiceOperation()) }
        }.onStart { emit(emptyList()) }
    }
    val focused = combine(
        backendRegistry.nativeRunChanges(), routes, dshRemoteBaseUrl,
    ) { _, _, _ -> backendRegistry.currentRunDirectory(rustSessionHub.chatStorageProfile()) }
    return combine(focused, background) { scoped, rows ->
        scoped.withLiveObservations(rows)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, SessionRunDirectory())
}


internal fun ChatViewModel.buildCurrentModelDisplayNameFlow(): StateFlow<String> = combine(
    availableModels,
    selectedModelId,
    store.currentConversation
) { models, selectedId, conv ->
    val matched = models.firstOrNull { it.id == selectedId }
        ?: conv?.modelId?.takeIf { it.isNotBlank() }?.let { mid -> models.firstOrNull { it.id == mid } }
    val modelLabel = matched?.displayName?.takeIf { it.isNotBlank() }
        ?: selectedId.takeIf { it.isNotBlank() }?.substringAfterLast(':')
        ?: conv?.modelId?.takeIf { it.isNotBlank() }?.substringAfterLast(':')
        ?: ""
    val providerLabel = conv?.acpProviderName?.takeIf { it.isNotBlank() }
    when {
        modelLabel.isNotBlank() && providerLabel != null && !modelLabel.contains(providerLabel, ignoreCase = true) ->
            "$providerLabel · $modelLabel"
        modelLabel.isNotBlank() -> modelLabel
        providerLabel != null -> providerLabel
        else -> ""
    }
}.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

internal fun ChatViewModel.focusedAcpHistoryMessages(
    conversation: Conversation?, routedMessages: List<ChatMessage>,
): List<ChatMessage>? {
    if (conversation?.acpProvider == null) return null
    if (routedMessages.firstOrNull()?.conversationId == conversation.id) return routedMessages
    return rustAcpBackend.messages.value.takeIf { it.firstOrNull()?.conversationId == conversation.id }
}

/**
 * Claude's plan limits as the model pill's quota: the 5-hour limit, or the weekly one (the user's choice in the
 * model sheet). A model with its own weekly share (Fable) shows the tighter of its share and the all-models limit.
 */
internal fun ChatViewModel.focusedClaudeId(conversation: Conversation?): String? =
    conversation?.takeIf { backendRegistry.nativeAgentOf(it) == AgentKind.CLAUDE }?.id


internal fun ChatViewModel.claudeAccountTarget(id: String): Triple<String, Boolean, String?> {
    val runtimeId = claudeBackend.nativeRuntimeId(id)
    return Triple(id, runtimeId != null || claudeBackend.requiresNativeAccount(id), runtimeId)
}


internal fun ChatViewModel.refreshClaudeChatAccountImpl(force: Boolean = false) {
    val id = focusedClaudeId(store.currentConversation.value) ?: return
    refreshClaudeChatAccountForTarget(claudeAccountTarget(id), force)
}


internal fun ChatViewModel.refreshClaudeChatAccountForTarget(target: Triple<String, Boolean, String?>, force: Boolean = false) {
    val (id, requiresNative, runtimeId) = target
    if (focusedClaudeId(store.currentConversation.value) != id) return
    if (requiresNative) {
        if (runtimeId == null && !AuthPreferences.isRemoteEndpoint()) claudeAccount.clearSessionAccount()
        else claudeAccount.refreshSessionAccount(id, runtimeId, force) { claudeBackend.quotaSessionOwner(id) }
    } else {
        claudeAccount.clearSessionAccount()
        if (force) claudeAccount.refreshUsage(force = true, recheckSignIn = true)
        else claudeAccount.refreshStatus()
    }
}


internal fun ChatViewModel.buildUnifiedRustQuotasFlow(
    provider: ProviderId,
    modelIdFlow: Flow<String>,
): Flow<List<ModelQuota>> = combine(
    modelIdFlow,
    RustBridgeControlStore.scopedAuthCatalog,
    com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
    runtimeSelection,
) { modelId, catalog, _, _ ->
    val statuses = RustBridgeControlStore.currentAuthRows(catalog)
    val windows = statuses[provider]?.takeIf {
        it.profile == rustSessionHub.chatStorageProfile() && it.runtimeId == null
    }?.quotas.orEmpty()
    if (windows.isEmpty()) return@combine emptyList()
    // Account windows are not interchangeable with model buckets or another execution's quotas.
    val (primary, secondary) = when (provider) {
        ProviderId.AGY, ProviderId.ACP, ProviderId.PASEO -> return@combine emptyList()
        ProviderId.CLAUDE -> return@combine emptyList()
        ProviderId.CODEX -> {
            val scopes = windows.groupBy { it.id.substringBeforeLast(':') }
            val scope = scopes["default"] ?: scopes.values.singleOrNull() ?: return@combine emptyList()
            scope.singleOrNull { it.id.endsWith(":primary") } to scope.singleOrNull { it.id.endsWith(":secondary") }
        }
        else -> windows.singleOrNull { it.windowDurationMins == 300L } to
            windows.singleOrNull { it.windowDurationMins == 10080L }
    }
    val confirmedPrimary = primary ?: return@combine emptyList()
    fun remainingFraction(remPct: Double?, usedPct: Double?): Float? = when {
        remPct != null -> (remPct / 100.0).toFloat().coerceIn(0f, 1f)
        usedPct != null -> (1.0 - usedPct / 100.0).toFloat().coerceIn(0f, 1f)
        else -> null
    }
    fun countdownMs(resetsAtMs: Long?): String? = resetsAtMs?.takeIf { it > 0L }?.let { ms ->
        val left = ms - System.currentTimeMillis()
        when {
            left <= 0L -> "now"
            left >= 48 * 3_600_000L -> "${left / 86_400_000L}d"
            left >= 3_600_000L -> "${left / 3_600_000L}h ${(left % 3_600_000L) / 60_000L}m"
            else -> "${(left / 60_000L).coerceAtLeast(1L)}m"
        }
    }
    val primaryRem = remainingFraction(confirmedPrimary.remainingPercent, confirmedPrimary.usedPercent) ?: return@combine emptyList()
    val primaryUsedPct = confirmedPrimary.usedPercent ?: ((1.0 - primaryRem) * 100.0)
    listOf(
        ModelQuota(
            modelId = modelId,
            remainingFraction = primaryRem,
            usedPercentage = "${primaryUsedPct.toInt()}%",
            resetCountdown = countdownMs(confirmedPrimary.resetsAtMs),
            weeklyRemainingFraction = secondary?.let { remainingFraction(it.remainingPercent, it.usedPercent) },
            weeklyResetCountdown = secondary?.let { countdownMs(it.resetsAtMs) },
        )
    )
}.distinctUntilChanged().flowOn(Dispatchers.Default)

internal fun ChatViewModel.buildClaudeQuotasFlow(): Flow<List<ModelQuota>> =
    combine(
        claudeBackend.selectedModelId,
        claudeChatUsage,
        com.agclio.domain.model.ModelGroupPrefs.overrides(com.agclio.domain.model.QuotaAgent.CLAUDE),
        com.agclio.domain.model.ModelGroupPrefs.pillWindow(com.agclio.domain.model.QuotaAgent.CLAUDE)
    ) { modelId, usage, overrides, pill ->
        // Plan limits belong to Claude's own models, not a custom provider.
        if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(modelId).isNotEmpty()) return@combine emptyList()
        val groups = com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(usage)
        val group = com.agclio.data.agent.claude.ClaudeQuotaGroups.groupOf(modelId, claudeBackend.modelLabel(modelId), groups, overrides)
        listOfNotNull(group?.toModelQuota(modelId, pill))
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
/** Codex's plan limits as the model pill's quota (the account's limits apply to every model). */

internal fun ChatViewModel.buildCodexQuotasFlow(): Flow<List<ModelQuota>> = combine(codexBackend.selectedModelId, codexBackend.chatRateLimits) { modelId, limits ->
    val primary = limits?.primary ?: return@combine emptyList()
    fun countdown(resetsAt: Long?): String? = resetsAt?.let { s ->
        val left = s * 1000 - System.currentTimeMillis()
        when {
            left <= 0 -> "now"
            left >= 48 * 3_600_000L -> "${left / 86_400_000L}d"
            left >= 3_600_000L -> "${left / 3_600_000L}h ${(left % 3_600_000L) / 60_000L}m"
            else -> "${left / 60_000L}m"
        }
    }
    val secondary = limits.secondary
    listOf(
        ModelQuota(
            modelId = modelId,
            remainingFraction = (1f - (primary.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f),
            usedPercentage = "${primary.usedPercent.toInt()}%",
            resetCountdown = countdown(primary.resetsAt),
            weeklyRemainingFraction = secondary?.let { (1f - (it.usedPercent / 100.0).toFloat()).coerceIn(0f, 1f) },
            weeklyUsedPercentage = secondary?.let { "${it.usedPercent.toInt()}%" },
            weeklyResetCountdown = secondary?.let { countdown(it.resetsAt) }
        )
    )
}.distinctUntilChanged().flowOn(Dispatchers.Default)

/** Account observations, never a receipt for a message or session. */
internal fun quotaWindowsFromRustAuth(status: ProviderAuthStatus?): List<QuotaWindowUi> {
    val raw = status?.quotas.orEmpty()
    if (raw.isEmpty()) return emptyList()
    return raw.mapNotNull { w ->
        val remainingPercent = w.remainingPercent
        val usedPercent = w.usedPercent
        val remaining = when {
            remainingPercent != null -> (remainingPercent / 100.0).toFloat().coerceIn(0f, 1f)
            usedPercent != null -> (1.0 - usedPercent / 100.0).toFloat().coerceIn(0f, 1f)
            else -> return@mapNotNull null
        }
        val label = w.label?.takeIf { it.isNotBlank() } ?: when {
            w.id == "five_hour" || w.id.endsWith(":primary") || w.windowDurationMins == 300L -> "5h"
            w.id == "seven_day" || w.id.endsWith(":secondary") || w.windowDurationMins == 10080L -> "7d"
            else -> w.id
        }
        val resetIso = w.resetsAtMs?.takeIf { it > 0L }?.let { ms ->
            runCatching { java.time.Instant.ofEpochMilli(ms).toString() }.getOrNull()
        }
        QuotaWindowUi(
            label = label, remaining = remaining, resetIso = resetIso, oneDecimal = true,
            accountDeltaUsedPercent = w.deltaUsedPercent?.takeIf {
                status?.phase == AuthPhase.SIGNED_IN && it.isFinite() && kotlin.math.abs(it) in 0.01..100.0
            },
        )
    }
}

/** Runtime-specific observations must not borrow another environment's quota. */
private fun ChatViewModel.quotaAccountRow(
    catalog: ScopedRustAuthCatalog, provider: ProviderId, conversation: Conversation?,
): ProviderAuthStatus? {
    val profile = rustSessionHub.chatStorageProfile()
    val runtime = conversation?.takeIf { it.toProviderId() == provider }?.let {
        backendRegistry.rustBackend(provider)?.sessionRuntimeId(it.id)
    }
    val exact = RustBridgeControlStore.currentAuthRow(catalog, provider, profile, runtime)
    if (exact != null || runtime == null) return exact
    val defaultRuntime = if (AuthPreferences.isRemoteEndpoint()) {
        "remote:${AuthPreferences.currentBridgeHttpUrl}"
    } else {
        com.agclio.data.local.RuntimeEnvironments.current(getApplication<Application>()).id
    }
    return if (runtime == defaultRuntime) RustBridgeControlStore.currentAuthRow(catalog, provider, profile) else null
}

/** Reactive quota status for routed/ACP composer popovers, with RustBridgeControlStore pre-message fallback. */
internal fun ChatViewModel.observeChatControlQuotaImpl(
    conversationId: String?,
    primaryAgent: AgentKind?,
): Flow<com.agclio.data.agent.AgentQuotaStatus?> {
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId }
    val controlFlow = conversation?.let { backendRegistry.controlBackend(it)?.quotas(it.id) } ?: flowOf(null)
    val provider = primaryAgent?.toProviderId() ?: conversation?.toProviderId()
    if (provider == ProviderId.CLAUDE && focusedClaudeId(conversation) != null) {
        return combine(claudeChatUsage, claudeBackend.selectedModelId) { usage, modelId ->
            if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(modelId).isNotEmpty()) return@combine null
            if (focusedClaudeId(store.currentConversation.value) != conversationId) return@combine null
            val groups = com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(usage).map { group ->
                com.agclio.data.agent.AgentQuotaGroup(group.title, group.headerWindows.map { window ->
                    com.agclio.data.agent.AgentQuotaWindow(window.label, window.remaining, window.resetIso)
                })
            }
            groups.takeIf { it.isNotEmpty() }?.let { com.agclio.data.agent.AgentQuotaStatus(groups = it) }
        }.distinctUntilChanged()
    }
    val rustFallbackFlow = if (provider == null || provider == ProviderId.CLAUDE) flowOf(null) else {
        combine(
            RustBridgeControlStore.scopedAuthCatalog,
            com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
            runtimeSelection,
        ) { catalog, _, _ ->
            val auth = quotaAccountRow(catalog, provider, conversation) ?: return@combine null
            val windows = quotaWindowsFromRustAuth(auth).map { w ->
                com.agclio.data.agent.AgentQuotaWindow(w.label, w.remaining, w.resetIso, w.accountDeltaUsedPercent)
            }
            if (windows.isEmpty()) null else com.agclio.data.agent.AgentQuotaStatus(
                groups = listOf(com.agclio.data.agent.AgentQuotaGroup(auth.plan?.takeIf { it.isNotBlank() } ?: provider.wire.uppercase(), windows)),
            )
        }.distinctUntilChanged()
    }
    return combine(controlFlow, rustFallbackFlow) { live, fallback ->
        if (live != null && (live.groups.isNotEmpty() || live.nativeBuckets.isNotEmpty() || live.loading || !live.error.isNullOrBlank())) {
            live
        } else {
            fallback ?: live
        }
    }.distinctUntilChanged()
}

/** On-demand presentation of existing quota state; opening a panel does not create a persistent subscription. */
internal fun ChatViewModel.observeNativeComposerQuotaImpl(backend: AgentChatOptionsBackend, model: AiModel): Flow<List<QuotaWindowUi>> {
    val application = getApplication<Application>()
    ModelGroupPrefs.init(application)
    fun scopedAuthFor(catalog: ScopedRustAuthCatalog, provider: ProviderId) =
        quotaAccountRow(catalog, provider, store.currentConversation.value)
    return when (backend) {
        claudeBackend -> if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(model.id).isNotEmpty()) {
            flowOf(emptyList())
        } else combine(
            claudeChatUsage,
            ModelGroupPrefs.overrides(QuotaAgent.CLAUDE),
        ) { usage, overrides ->
            val groups = com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(usage)
            com.agclio.data.agent.claude.ClaudeQuotaGroups.groupOf(model.id, model.displayName, groups, overrides)
                ?.headerWindows.orEmpty()
        }
        codexBackend -> combine(codexBackend.chatRateLimits, RustBridgeControlStore.scopedAuthCatalog) { limits, rustCatalog ->
            com.agclio.ui.codex.codexQuotaWindows(limits, application.resources)
                .ifEmpty { quotaWindowsFromRustAuth(scopedAuthFor(rustCatalog, ProviderId.CODEX)) }
        }
        agyBackend -> combine(
            agyBackend.quotaSummary,
            ModelGroupPrefs.overrides(QuotaAgent.AGY),
            RustBridgeControlStore.scopedAuthCatalog,
        ) { summary, overrides, rustCatalog ->
            val groups = com.agclio.domain.model.AgyQuotaGroups.groups(summary)
            val grouped = com.agclio.domain.model.AgyQuotaGroups.groupOf(model, groups, overrides)
                ?.headerWindows.orEmpty()
            grouped.ifEmpty { quotaWindowsFromRustAuth(scopedAuthFor(rustCatalog, ProviderId.AGY)) }
        }.distinctUntilChanged()
        openCodeBackend -> RustBridgeControlStore.scopedAuthCatalog.map { rustCatalog ->
            quotaWindowsFromRustAuth(scopedAuthFor(rustCatalog, ProviderId.OPENCODE))
        }.distinctUntilChanged()
        else -> flowOf(emptyList())
    }
}


internal fun ChatViewModel.observeNativeComposerBalanceImpl(backend: AgentChatOptionsBackend): Flow<ComposerBalanceUi?> {
    if (backend !== dshBackend) return flowOf(null)
    return combine(dshBackend.accountState, RustBridgeControlStore.scopedAuthCatalog) { state, rustCatalog ->
        if (!state.signedIn) return@combine null
        val actions = ComposerBalanceUi(
            totalText = null,
            topUpUrl = state.links?.topUpUrl?.takeIf { it.isNotBlank() },
            usageUrl = state.links?.usageUrl?.takeIf { it.isNotBlank() }
        )
        val bal = RustBridgeControlStore.currentAuthRows(rustCatalog)[ProviderId.DSH]
            ?.takeIf { it.profile == rustSessionHub.chatStorageProfile() && it.runtimeId == null }
            ?.normalizedBalance ?: return@combine actions
        val formatted = when (bal.currency.uppercase(java.util.Locale.US)) {
            "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.2f", bal.totalBalance)
            "USD" -> String.format(java.util.Locale.US, "$%.2f", bal.totalBalance)
            else -> String.format(java.util.Locale.US, "%.2f %s", bal.totalBalance, bal.currency)
        }
        actions.copy(totalText = formatted, isLow = bal.isLow)
    }
}


internal fun ChatViewModel.isFocusedNativeOptionsBackendImpl(backend: AgentChatOptionsBackend, conversationId: String?): Boolean {
    val conversation = store.currentConversation.value
    return conversation?.id == conversationId &&
        nativeChatOptionsBackend(conversation, newChatAgent.value) === backend
}


/** Read the existing scoped Rust account projection. A passive quota display
 * neither wakes a CLI nor makes a second profile-wide authentication query. */
private suspend fun ChatViewModel.refreshSelectedQuotaCatalog(
    provider: ProviderId,
    conversation: Conversation?,
    force: Boolean = false,
) {
    val profile = rustSessionHub.chatStorageProfile()
    val backend = backendRegistry.rustBackend(provider)
    val boundRuntime = conversation?.takeIf { it.toProviderId() == provider }?.let { backend.sessionRuntimeId(it.id) }
    val remote = AuthPreferences.isRemoteEndpoint()
    if (!force && nativeQuotaReceiptFresh(quotaAccountRow(
            RustBridgeControlStore.scopedAuthCatalog.value, provider, conversation), System.currentTimeMillis())) return
    if (remote && boundRuntime == null) {
        // The remote profile is the existing authenticated bridge route.
        RustBridgeControlStore.refreshAuthStatuses(profile)
        return
    }
    val runtime = boundRuntime ?: if (conversation == null || backend.isDraft(conversation.id)) {
        if (remote) return else RuntimeEnvironments.current(getApplication<Application>()).id
    } else return
    RustBridgeControlStore.readScopedAuthStatus(provider, runtime, profile, probe = false) {
        val focused = store.currentConversation.value
        val currentProvider = focused?.toProviderId() ?: newChatAgent.value.toProviderId()
        focused?.id == conversation?.id && currentProvider == provider &&
            rustSessionHub.chatStorageProfile() == profile &&
            (boundRuntime?.let { focused?.id?.let(backend::sessionRuntimeId) == it }
                ?: (RuntimeEnvironments.current(getApplication<Application>()).id == runtime))
    }
}

internal fun nativeQuotaReceiptFresh(status: ProviderAuthStatus?, now: Long): Boolean {
    if (status == null || status.phase != AuthPhase.SIGNED_IN || status.quotas.isEmpty() ||
        status.updatedAtMs <= 0L || now < status.updatedAtMs ||
        now - status.updatedAtMs >= com.agclio.data.agent.AgentQuotaStatus.NATIVE_FRESHNESS_MS) return false
    return status.quotas.none { it.resetsAtMs?.let { reset -> reset > 0L && reset <= now } == true }
}

internal suspend fun ChatViewModel.refreshNativeComposerQuotaImpl(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String) {
    if (!isFocusedNativeOptionsBackend(backend, conversationId)) return
    when (backend) {
        claudeBackend -> if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(modelId).isEmpty()) refreshClaudeChatAccount()
        codexBackend -> {
            if (codexBackend.availableModels.value.isEmpty()) codexBackend.refreshModels()
            if (conversationId != null && codexBackend.nativeRuntimeId(conversationId) != null)
                codexBackend.refreshFocusedNativeAccount(conversationId)
            else codexBackend.refreshRateLimits()
        }
        agyBackend -> {
            val conv = store.currentConversation.value
            refreshSelectedQuotaCatalog(ProviderId.AGY, conv)
            val boundRuntime = conv?.takeIf { it.toProviderId() == ProviderId.AGY }?.id?.let(agyBackend::nativeRuntimeId)
            val runtime = boundRuntime ?: if (conv == null || agyBackend.rustBackend.isDraft(conv.id)) {
                if (AuthPreferences.isRemoteEndpoint()) null else RuntimeEnvironments.current(getApplication<Application>()).id
            } else null
            val liveHub = AuthPreferences.isRemoteEndpoint() ||
                (runtime != null && com.agclio.data.local.LocalServerManager.currentAgyHubRpcBinding(runtime) != null)
            val freshReceipt = nativeQuotaReceiptFresh(
                quotaAccountRow(RustBridgeControlStore.scopedAuthCatalog.value, ProviderId.AGY, conv),
                System.currentTimeMillis(),
            )
            if (liveHub && (!freshReceipt || agyBackend.quotaSummary.value == null || agyBackend.availableModels.value.isEmpty())) {
                agyBackend.checkAgyAuthStatus(userInitiated = false)
            }
        }
        openCodeBackend -> refreshSelectedQuotaCatalog(ProviderId.OPENCODE, store.currentConversation.value)
        dshBackend -> dshBackend.refreshBalance()
    }
}

internal fun ChatViewModel.refreshQuotasImpl(force: Boolean = true, showToastFeedback: Boolean = false) {
    val conversation = store.currentConversation.value
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> refreshChatControlQuota()
        AgentBackendRegistry.Owner.NATIVE -> when (conversation?.agent ?: newChatAgent.value) {
            AgentKind.CODEX -> {
                val id = conversation?.id
                codexBackend.refreshModels()
                viewModelScope.launch {
                    val focused = store.currentConversation.value
                    if (focused?.id != id || (focused?.agent ?: newChatAgent.value) != AgentKind.CODEX) return@launch
                    if (id != null && codexBackend.nativeRuntimeId(id) != null) codexBackend.refreshFocusedNativeAccount(id)
                    else codexBackend.refreshRateLimits()
                }
            }
            AgentKind.OPENCODE -> {
                openCodeBackend.refreshChatModels()
                viewModelScope.launch { refreshSelectedQuotaCatalog(ProviderId.OPENCODE, conversation, force) }
            }
            AgentKind.CLAUDE -> {
                claudeBackend.refreshInfo(force)
                refreshClaudeChatAccount(force)
            }
            AgentKind.DSH -> viewModelScope.launch { dshBackend.refreshBalance() }
            else -> agyBackend.refreshQuotas(force, showToastFeedback)
        }
    }
}
