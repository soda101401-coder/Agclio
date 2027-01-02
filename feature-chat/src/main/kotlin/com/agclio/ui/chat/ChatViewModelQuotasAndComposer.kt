package com.agclio.ui.chat

import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.agent.projectScopedRunRows
import com.agclio.data.agent.mergeProjectedRunRows
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.ScopedRustAuthCatalog
import com.agclio.data.session.SessionRunDirectory
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.toProviderId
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
    return routes.flatMapLatest { (route, _) ->
        val (profile, host, available) = route
        val background = if (!available) flowOf(emptyList<com.agclio.data.session.ScopedSessionRun>())
        else rustSessionHub.client.observeRunDirectory(profile).map { observation ->
            observation.projectScopedRunRows(host)
        }.onStart { emit(emptyList()) }
        val focused = combine(backendRegistry.nativeRunChanges(), dshRemoteBaseUrl) { _, _ ->
            backendRegistry.currentRunDirectory(profile)
        }
        // One route subscription owns both projections. A route change cancels any
        // outstanding worker mapping, so its old profile/host cannot be published later.
        combine(focused, background) { scoped, rows ->
            scoped.mergeProjectedRunRows(rows)
        }
    }.buffer(0).distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, SessionRunDirectory())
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
): Flow<List<ModelQuota>> {
    // These providers expose model/session-specific quota surfaces, not account
    // windows. Avoid subscribing to an account directory we will always discard.
    if (provider in setOf(ProviderId.AGY, ProviderId.ACP, ProviderId.CLAUDE, ProviderId.PASEO)) return flowOf(emptyList())
    val focusedOwner = combine(
        com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
        runtimeSelection, store.currentConversation, com.agclio.data.local.LocalServerManager.rustHostStatus,
    ) { profile, runtime, conversation, host ->
        listOf(profile, runtime, conversation?.id, conversation?.toProviderId(), host) to conversation
    }.distinctUntilChangedBy { it.first }.transform { (_, conversation) ->
        emit(conversation)
        // Hydrate the existing at-rest account row once for this owner's actual route.
        // A cold ring never requires opening the model panel or waking the CLI.
        if (provider == ProviderId.CODEX && (conversation == null || conversation.toProviderId() == provider)) {
            refreshSelectedQuotaCatalog(provider, conversation)
        }
    }
    return combine(modelIdFlow, RustBridgeControlStore.scopedAuthCatalog, focusedOwner) { modelId, catalog, conversation ->
    if (conversation != null && conversation.toProviderId() != provider) return@combine emptyList()
    val auth = quotaAccountRow(catalog, provider, conversation) ?: return@combine emptyList()
    if (auth.phase != AuthPhase.SIGNED_IN || modelId.isBlank()) return@combine emptyList()
    fun countdownMs(resetsAtMs: Long?): String? = resetsAtMs?.takeIf { it > 0L }?.let { ms ->
        val left = ms - System.currentTimeMillis()
        when {
            left <= 0L -> "now"
            left >= 48 * 3_600_000L -> "${left / 86_400_000L}d"
            left >= 3_600_000L -> "${left / 3_600_000L}h ${(left % 3_600_000L) / 60_000L}m"
            else -> "${(left / 60_000L).coerceAtLeast(1L)}m"
        }
    }
    val canonicalWindows = auth.canonicalMeta?.displayQuotaWindows ?: return@combine emptyList()
    val primary = canonicalWindows.singleOrNull { it.slot == "primary" }
    val secondary = canonicalWindows.singleOrNull { it.slot == "secondary" }
    val primaryRem = primary?.remainingFraction?.toFloat()
    val weeklyRem = secondary?.remainingFraction?.toFloat()
    val primaryResetsAtMs = primary?.resetsAtMs
    val secondaryResetsAtMs = secondary?.resetsAtMs
    if (primaryRem == null && (provider != ProviderId.CODEX || weeklyRem == null)) return@combine emptyList()
    val primaryUsedPct = primaryRem?.let { (1.0 - it) * 100.0 }
    listOf(
        ModelQuota(
            modelId = modelId,
            remainingFraction = primaryRem,
            usedPercentage = primaryUsedPct?.let { "${kotlin.math.round(it).toInt()}%" },
            resetCountdown = countdownMs(primaryResetsAtMs),
            weeklyRemainingFraction = weeklyRem,
            weeklyResetCountdown = countdownMs(secondaryResetsAtMs),
            pillFraction = primaryRem ?: weeklyRem,
            pillIsWeekly = primaryRem == null && weeklyRem != null,
        )
    )
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
}

internal fun claudeQuotaGroupsFromRustAuth(status: ProviderAuthStatus?): List<com.agclio.domain.model.QuotaGroup> {
    if (status?.phase != AuthPhase.SIGNED_IN) return emptyList()
    val nativeGroups = status.canonicalMeta?.claudeQuotaGroups.orEmpty()
    if (nativeGroups.isEmpty()) return emptyList()
    val observedAt = status.quotaObservedAtMs ?: 0L
    return com.agclio.data.agent.claude.ClaudeQuotaGroups.fromNative(nativeGroups).map { group ->
        group.copy(
            fiveHour = group.fiveHour?.copy(observedAtMs = observedAt),
            weekly = group.weekly.map { it.copy(observedAtMs = observedAt) },
        )
    }
}

internal fun ChatViewModel.buildClaudeQuotasFlow(): Flow<List<ModelQuota>> {
    val rustClaudeGroups = combine(
        RustBridgeControlStore.scopedAuthCatalog,
        store.currentConversation,
        com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
        runtimeSelection,
    ) { catalog, conversation, _, _ ->
        if (conversation != null && conversation.toProviderId() != ProviderId.CLAUDE) return@combine emptyList()
        claudeQuotaGroupsFromRustAuth(quotaAccountRow(catalog, ProviderId.CLAUDE, conversation))
    }.distinctUntilChanged()
    return combine(
        claudeBackend.selectedModelId,
        rustClaudeGroups,
        claudeChatUsage,
        com.agclio.domain.model.ModelGroupPrefs.overrides(com.agclio.domain.model.QuotaAgent.CLAUDE),
        com.agclio.domain.model.ModelGroupPrefs.pillWindow(com.agclio.domain.model.QuotaAgent.CLAUDE)
    ) { modelId, rustGroups, usage, overrides, pill ->
        // Plan limits belong to Claude's own models, not a custom provider.
        if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(modelId).isNotEmpty()) return@combine emptyList()
        val groups = rustGroups.ifEmpty { com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(usage) }
        val group = com.agclio.data.agent.claude.ClaudeQuotaGroups.groupOf(modelId, claudeBackend.modelLabel(modelId), groups, overrides)
        listOfNotNull(group?.toModelQuota(modelId, pill))
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
}
/** Codex's plan limits as the model pill's quota (the account's limits apply to every model). */

/** Account observations, never a receipt for a message or session. Projected exclusively from Rust canonicalMeta. */
internal fun quotaWindowsFromRustAuth(status: ProviderAuthStatus?): List<QuotaWindowUi> {
    if (status?.phase != AuthPhase.SIGNED_IN) return emptyList()
    return status.canonicalMeta?.displayQuotaWindows.orEmpty().map { w ->
        val resetIso = w.resetsAtMs?.takeIf { it > 0L }?.let { ms ->
            runCatching { java.time.Instant.ofEpochMilli(ms).toString() }.getOrNull()
        }
        QuotaWindowUi(
            label = w.label,
            remaining = w.remainingFraction.toFloat(),
            resetIso = resetIso,
            oneDecimal = true,
            observedAtMs = w.observedAtMs ?: 0L,
            accountDeltaUsedPercent = w.deltaUsedPercent,
        )
    }
}

/** Runtime-specific observations must not borrow another environment's quota. */
private fun ChatViewModel.quotaAccountRow(
    catalog: ScopedRustAuthCatalog, provider: ProviderId, conversation: Conversation?,
): ProviderAuthStatus? {
    val profile = rustSessionHub.chatStorageProfile()
    val backend = backendRegistry.rustBackend(provider)
    val matching = conversation?.takeIf { it.toProviderId() == provider }
    val boundRuntime = matching?.id?.let(backend::sessionRuntimeId)
    val defaultRuntime = if (AuthPreferences.isRemoteEndpoint()) {
        "remote:${AuthPreferences.currentBridgeHttpUrl}"
    } else {
        com.agclio.data.local.RuntimeEnvironments.current(getApplication<Application>()).id
    }
    val runtime = boundRuntime ?: defaultRuntime.takeIf { matching == null || backend.isDraft(matching.id) }
    // A confirmed conversation without a runtime binding is not a profile-wide
    // account. For a selected runtime, an unscoped row is not its quota receipt.
    if (runtime == null) return null
    return RustBridgeControlStore.currentAuthRow(catalog, provider, profile, runtime)
}

/** Reactive quota status for routed/ACP composer popovers, with RustBridgeControlStore pre-message fallback. */
internal fun ChatViewModel.observeChatControlQuotaImpl(
    conversationId: String?,
    primaryAgent: AgentKind?,
): Flow<com.agclio.data.agent.AgentQuotaStatus?> {
    val conversation = store.currentConversation.value?.takeIf { it.id == conversationId }
    val agyAcp = conversation?.acpProvider == "agy" || (conversation == null && primaryAgent == AgentKind.AGY &&
        !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() &&
        com.agclio.data.agent.acp.AcpPreferences.get(getApplication<Application>()).selection(AgentKind.AGY) == "acp")
    if (agyAcp) return observeAgyAcpGroupQuota(conversationId)
    val controlFlow = conversation?.let { backendRegistry.controlBackend(it)?.quotas(it.id) } ?: flowOf(null)
    val provider = conversation?.toProviderId() ?: primaryAgent?.toProviderId()
    if (provider == ProviderId.CLAUDE && focusedClaudeId(conversation) != null) {
        val rustClaudeGroups = combine(
            RustBridgeControlStore.scopedAuthCatalog,
            com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
            runtimeSelection,
        ) { catalog, _, _ ->
            claudeQuotaGroupsFromRustAuth(quotaAccountRow(catalog, ProviderId.CLAUDE, conversation))
        }.distinctUntilChanged()
        return combine(rustClaudeGroups, claudeChatUsage, claudeBackend.selectedModelId) { rustGroups, usage, modelId ->
            if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(modelId).isNotEmpty()) return@combine null
            if (focusedClaudeId(store.currentConversation.value) != conversationId) return@combine null
            val sourceGroups = rustGroups.ifEmpty { com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(usage) }
            val groups = sourceGroups.map { group ->
                com.agclio.data.agent.AgentQuotaGroup(group.title, group.headerWindows.map { window ->
                    com.agclio.data.agent.AgentQuotaWindow(window.label, window.remaining, window.resetIso,
                        observedAtMs = window.observedAtMs)
                })
            }
            groups.takeIf { it.isNotEmpty() }?.let { com.agclio.data.agent.AgentQuotaStatus(groups = it) }
        }.distinctUntilChanged()
    }
    val rustFallbackFlow = if (provider == null || provider == ProviderId.CLAUDE || provider == ProviderId.AGY || provider == ProviderId.ACP) flowOf(null) else {
        combine(
            RustBridgeControlStore.scopedAuthCatalog,
            com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
            runtimeSelection,
        ) { catalog, _, _ ->
            val auth = quotaAccountRow(catalog, provider, conversation) ?: return@combine null
            val windows = quotaWindowsFromRustAuth(auth).map { w ->
                com.agclio.data.agent.AgentQuotaWindow(w.label, w.remaining, w.resetIso, w.accountDeltaUsedPercent, w.observedAtMs)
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
    return when (backend) {
        claudeBackend -> if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(model.id).isNotEmpty()) {
            flowOf(emptyList())
        } else {
            val rustClaudeGroups = combine(
                RustBridgeControlStore.scopedAuthCatalog,
                store.currentConversation,
                com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(application),
                runtimeSelection,
            ) { catalog, conversation, _, _ ->
                if (conversation != null && conversation.toProviderId() != ProviderId.CLAUDE) return@combine emptyList()
                claudeQuotaGroupsFromRustAuth(quotaAccountRow(catalog, ProviderId.CLAUDE, conversation))
            }.distinctUntilChanged()
            combine(
                rustClaudeGroups,
                claudeChatUsage,
                ModelGroupPrefs.overrides(QuotaAgent.CLAUDE),
            ) { rustGroups, usage, overrides ->
                val groups = rustGroups.ifEmpty { com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(usage) }
                com.agclio.data.agent.claude.ClaudeQuotaGroups.groupOf(model.id, model.displayName, groups, overrides)
                    ?.headerWindows.orEmpty()
            }
        }
        codexBackend -> combine(
            RustBridgeControlStore.scopedAuthCatalog, store.currentConversation,
            com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(application), runtimeSelection,
        ) { catalog, conversation, _, _ ->
            if (conversation != null && conversation.toProviderId() != ProviderId.CODEX) return@combine emptyList()
            quotaWindowsFromRustAuth(quotaAccountRow(catalog, ProviderId.CODEX, conversation))
        }.distinctUntilChanged()
        agyBackend -> {
            val selectedOwner = combine(
                store.currentConversation, com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(application),
                runtimeSelection, agyBackend.rustBackend.observeAgyHubOwner(),
            ) { conversation, _, _, hub -> conversation to hub }
            combine(RustBridgeControlStore.scopedAuthCatalog, selectedOwner, ModelGroupPrefs.overrides(QuotaAgent.AGY)) { catalog, owner, overrides ->
                val (conversation, hub) = owner
                if (conversation != null && conversation.toProviderId() != ProviderId.AGY) return@combine emptyList()
                val status = quotaAccountRow(catalog, ProviderId.AGY, conversation) ?: return@combine emptyList()
                val boundGeneration = hub?.generation
                    ?.takeIf { conversation != null && !agyBackend.rustBackend.isDraft(conversation.id) &&
                        hub.runtimeId == status.runtimeId }
                val generation = boundGeneration ?: status.runtimeId?.let(com.agclio.data.local.LocalServerManager::currentAgyHubRpcBinding)?.generation?.toString()
                agyQuickModelWindows(status, generation, model, overrides)
            }.distinctUntilChanged()
        }
        openCodeBackend -> combine(
            RustBridgeControlStore.scopedAuthCatalog, store.currentConversation,
            com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(application), runtimeSelection,
        ) { catalog, conversation, _, _ ->
            if (conversation != null && conversation.toProviderId() != ProviderId.OPENCODE) return@combine emptyList()
            quotaWindowsFromRustAuth(quotaAccountRow(catalog, ProviderId.OPENCODE, conversation))
        }.distinctUntilChanged()
        else -> flowOf(emptyList())
    }
}


private fun ChatViewModel.dshBalanceRuntime(conversation: Conversation?): String? =
    conversation?.takeIf { it.toProviderId() == ProviderId.DSH }
        ?.id?.let(backendRegistry.rustBackend(ProviderId.DSH)::sessionRuntimeId)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun ChatViewModel.observeNativeComposerBalanceImpl(backend: AgentChatOptionsBackend): Flow<ComposerBalanceUi?> {
    if (backend !== dshBackend) return flowOf(null)
    val native = backendRegistry.rustBackend(ProviderId.DSH)
    val focus = store.currentConversation.flatMapLatest { conv ->
        if (conv?.toProviderId() != ProviderId.DSH) flowOf(conv to null)
        else native.observeFocusedSnapshot(conv.id).map { conv to it }
    }
    val owner = combine(focus, runtimeSelection, dshBackend.remoteBaseUrl,
        com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>())) { focused, runtime, direct, _ ->
        Triple(focused, runtime.id, direct)
    }
    return combine(dshBackend.accountState, RustBridgeControlStore.scopedAuthCatalog, owner) { state, rustCatalog, (focused, selectedRuntime, direct) ->
        val (conv, snapshot) = focused
        if (conv != null && conv.toProviderId() != ProviderId.DSH) return@combine null
        val bound = dshBalanceRuntime(conv)
        val draft = conv == null || backendRegistry.rustBackend(ProviderId.DSH).isDraft(conv.id)
        val runtime = bound ?: selectedRuntime.takeIf { draft && !AuthPreferences.isRemoteEndpoint() }
        // An unknown/foreign local session owner must never borrow the profile-wide account.
        val auth = if ((direct.isBlank() || AuthPreferences.isRemoteEndpoint()) && (runtime != null || AuthPreferences.isRemoteEndpoint()))
            RustBridgeControlStore.currentAuthRow(rustCatalog, ProviderId.DSH, rustSessionHub.chatStorageProfile(), runtime)
        else null
        val directGeneration = snapshot?.canonicalMeta?.chatChrome?.dshDirectOwnerGeneration
        val directRoute = !AuthPreferences.isRemoteEndpoint() && direct.isNotBlank() &&
            (draft || directGeneration != null)
        val ownsLiveAccount = dshBackend.currentAccountMatches(bound, draft, directGeneration)
        projectDshComposerBalance(auth, state.takeIf { ownsLiveAccount }, directRoute)
    }
}

/** Managed/native balance facts belong to Rust. A real direct DSH owner may
 * use its host receipt; the two routes must never compete on timestamps. */
internal fun projectDshComposerBalance(
    auth: ProviderAuthStatus?,
    state: com.agclio.data.agent.dsh.DshAccountManager.State?,
    directRoute: Boolean = false,
): ComposerBalanceUi? {
    // A checked native sign-out or account transition can invalidate a late
    // Rust receipt, but never supplies managed balance facts.
    if (!directRoute && state?.phase in setOf(com.agclio.data.agent.dsh.DshAccountManager.Phase.SIGNED_OUT,
            com.agclio.data.agent.dsh.DshAccountManager.Phase.SIGNING_IN)) return null
    val directState = state?.takeIf { it.signedIn }
    val signedAuth = auth?.takeIf { it.phase == AuthPhase.SIGNED_IN }
    if (directRoute && directState == null || !directRoute && signedAuth == null) return null
    val directAccount = directState?.profile?.id?.takeIf { it.isNotBlank() }
    val receiptAccount = signedAuth?.resolvedAccountId
    if (!directRoute && directAccount != null && receiptAccount != null && directAccount != receiptAccount) return null
    val matchingState = directState?.takeIf {
        directRoute || directAccount == null || receiptAccount == null || directAccount == receiptAccount
    }
    val rustLinks = if (!directRoute) signedAuth?.canonicalMeta?.accountLinks else null
    val actions = ComposerBalanceUi(
        totalText = null,
        topUpUrl = rustLinks?.topUpUrl?.takeIf { it.isNotBlank() }
            ?: matchingState?.links?.topUpUrl?.takeIf { it.isNotBlank() },
        usageUrl = rustLinks?.usageUrl?.takeIf { it.isNotBlank() }
            ?: matchingState?.links?.usageUrl?.takeIf { it.isNotBlank() },
    )
    val balance = signedAuth?.normalizedBalance
    val currency: String
    val total: Double
    val low: Boolean
    val observed: Long
    if (directRoute) {
        // An unmanaged native route has no authoritative Rust account row.
        // This presentation fallback combines only explicitly labeled wallets.
        val receipt = directState?.balance ?: return actions
        val wallet = (receipt.recharge + receipt.bonus).mapNotNull { row ->
            val curr = row.currency.trim().uppercase(java.util.Locale.US).takeIf(String::isNotEmpty)
            val amount = row.balance.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
            if (curr != null && amount != null) curr to amount else null
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
            .let { totals -> totals["CNY"]?.let { "CNY" to it } ?: totals.toSortedMap().entries.firstOrNull()?.toPair() }
            ?: return actions
        currency = wallet.first
        val rawTotal = wallet.second.takeIf { it.isFinite() } ?: return actions
        total = (kotlin.math.round(rawTotal * 100.0) / 100.0).takeIf { it.isFinite() } ?: return actions
        low = total < 5.0
        observed = directState.balanceObservedAtMs
    } else {
        val row = balance ?: return actions
        currency = row.currency
        total = row.totalBalance
        low = row.isLow
        observed = signedAuth?.balanceObservedAtMs ?: 0L
    }
    val formatted = when (currency.uppercase(java.util.Locale.US)) {
        "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.2f", total)
        "USD" -> String.format(java.util.Locale.US, "$%.2f", total)
        else -> String.format(java.util.Locale.US, "%.2f %s", total, currency)
    }
    return actions.copy(totalText = formatted, isLow = low, observedAtMs = observed)
}

private suspend fun ChatViewModel.refreshDshComposerBalance(conversation: Conversation?) {
    // The direct DSH instance carries its own owner receipt and must not update
    // a shared profile row. The managed route's explicit native probe publishes
    // the same account/getBalance receipt into the durable Rust catalog.
    if (!AuthPreferences.isRemoteEndpoint() && dshBackend.remoteBaseUrl.value.isNotBlank()) {
        dshBackend.refreshBalance()
        return
    }
    if (!dshBackend.chatConnected.value && !AuthPreferences.isRemoteEndpoint()) {
        refreshSelectedQuotaCatalog(ProviderId.DSH, conversation)
        return
    }
    refreshSelectedQuotaCatalog(ProviderId.DSH, conversation, force = true)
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
        if (provider in setOf(ProviderId.CODEX, ProviderId.DSH) && force) {
            RustBridgeControlStore.updateAuthStatus(com.agclio.data.session.AuthStatusUpdateRequest(
                provider, profile, probeOnly = true))
        } else RustBridgeControlStore.refreshAuthStatuses(profile)
        return
    }
    val runtime = boundRuntime ?: if (conversation == null || backend.isDraft(conversation.id)) {
        if (remote) return else RuntimeEnvironments.current(getApplication<Application>()).id
    } else return
    if (provider in setOf(ProviderId.CODEX, ProviderId.DSH) && force) {
        // This is the requested native quota read, not a readiness check. Rust returns
        // its scoped cached receipt if the native refresh is temporarily unavailable.
        RustBridgeControlStore.updateAuthStatus(com.agclio.data.session.AuthStatusUpdateRequest(
            provider, profile, probeOnly = true), runtime)
        return
    }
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
    if (status == null || status.phase != AuthPhase.SIGNED_IN) return false
    val windows = status.canonicalMeta?.displayQuotaWindows.orEmpty()
    if (windows.isEmpty()) return false
    return windows.all { window ->
        val observed = window.observedAtMs ?: 0L
        observed in 1..now && now - observed < com.agclio.data.agent.AgentQuotaStatus.NATIVE_FRESHNESS_MS &&
            window.resetsAtMs?.let { reset -> reset > 0L && reset <= now } != true
    }
}

internal suspend fun ChatViewModel.refreshNativeComposerQuotaImpl(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String) {
    if (!isFocusedNativeOptionsBackend(backend, conversationId)) return
    when (backend) {
        claudeBackend -> if (com.agclio.data.agent.claude.ClaudeSessionFacade.providerOf(modelId).isEmpty()) refreshClaudeChatAccount()
        codexBackend -> {
            if (codexBackend.availableModels.value.isEmpty()) codexBackend.refreshModels()
            refreshSelectedQuotaCatalog(ProviderId.CODEX, store.currentConversation.value, force = true)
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
        dshBackend -> refreshDshComposerBalance(store.currentConversation.value)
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
                    refreshSelectedQuotaCatalog(ProviderId.CODEX, focused, force)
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
            AgentKind.DSH -> viewModelScope.launch { refreshDshComposerBalance(conversation) }
            else -> agyBackend.refreshQuotas(force, showToastFeedback)
        }
    }
}
