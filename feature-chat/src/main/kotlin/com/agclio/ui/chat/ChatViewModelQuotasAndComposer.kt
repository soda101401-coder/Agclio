package com.agclio.ui.chat

import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionRunDirectory
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.data.session.toProviderId
import com.agclio.data.agent.AgentChatBackend
import android.app.Application
import androidx.lifecycle.viewModelScope
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.ModelQuota
import com.agclio.domain.model.AiModel
import kotlinx.coroutines.flow.first
import com.agclio.domain.model.TokenUsage
import com.agclio.domain.model.ModelFamily
import com.agclio.domain.model.QuotaWindowUi
import com.agclio.domain.model.ModelGroupPrefs
import com.agclio.domain.model.QuotaAgent
import com.agclio.domain.model.AgyQuotaGroups
import com.agclio.domain.model.groupModelsByBaseName
import com.agclio.data.agent.AgentChatOptionsBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import com.agclio.ui.chat.ChatViewModel.*

internal fun ChatViewModel.buildActiveRunStatesFlow(): StateFlow<SessionRunDirectory> =
    combine(
        backendRegistry.nativeRunChanges(),
        com.agclio.data.local.AgentPersistentStorage.observeActiveProfile(getApplication<Application>()),
        endpointChanges,
        authPreferences.observeRemoteRequestHeaders(),
        combine(com.agclio.data.local.LocalServerManager.rustHostStatus, dshRemoteBaseUrl) { _, _ -> Unit },
    ) { _, _, _, _, _ ->
        backendRegistry.currentRunDirectory(rustSessionHub.chatStorageProfile())
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, SessionRunDirectory())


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

internal fun ChatViewModel.buildMessagesFlow(): StateFlow<List<ChatMessage>> = combine(
    rawMessages,
    turnQuotaDeltas
) { list, deltas ->
    if (deltas.isEmpty()) return@combine list
    var changed = false
    val updated = list.map { msg ->
        val delta = deltas[msg.id] ?: return@map msg
        val baseUsage = msg.tokenUsage ?: TokenUsage()
        if (baseUsage.quotaDeltaLabel == delta) return@map msg
        changed = true
        msg.copy(tokenUsage = baseUsage.copy(quotaDeltaLabel = delta))
    }
    if (changed) updated else list
}.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())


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
        ProviderId.AGY, ProviderId.ACP -> return@combine emptyList()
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

private fun quotaWindowsFromRustAuth(status: com.agclio.data.session.ProviderAuthStatus?): List<QuotaWindowUi> {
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
        QuotaWindowUi(label = label, remaining = remaining, resetIso = resetIso, oneDecimal = true)
    }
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
            val auth = RustBridgeControlStore.currentAuthRows(catalog)[provider]?.takeIf {
                it.profile == rustSessionHub.chatStorageProfile() && it.runtimeId == null
            } ?: return@combine null
            val windows = quotaWindowsFromRustAuth(auth).map { w ->
                com.agclio.data.agent.AgentQuotaWindow(w.label, w.remaining, w.resetIso)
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
    fun scopedAuthFor(catalog: com.agclio.data.session.ScopedRustAuthCatalog, provider: ProviderId) =
        RustBridgeControlStore.currentAuthRows(catalog)[provider]?.takeIf {
            it.profile == rustSessionHub.chatStorageProfile() && it.runtimeId == null
        }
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
        agyBackend -> RustBridgeControlStore.scopedAuthCatalog.map { rustCatalog ->
            quotaWindowsFromRustAuth(scopedAuthFor(rustCatalog, ProviderId.AGY))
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
        // The account page and composer use the same engine-provided links.
        val actions = ComposerBalanceUi(
            totalText = null,
            topUpUrl = state.links?.topUpUrl?.takeIf { it.isNotBlank() },
            usageUrl = state.links?.usageUrl?.takeIf { it.isNotBlank() }
        )
        val rustNormalized = RustBridgeControlStore.currentAuthRows(rustCatalog)[ProviderId.DSH]
            ?.takeIf { it.profile == rustSessionHub.chatStorageProfile() && it.runtimeId == null }
            ?.normalizedBalance
        if (rustNormalized != null) {
            val formatted = when (rustNormalized.currency.uppercase(java.util.Locale.US)) {
                "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.2f", rustNormalized.totalBalance)
                "USD" -> String.format(java.util.Locale.US, "$%.2f", rustNormalized.totalBalance)
                else -> String.format(java.util.Locale.US, "%.2f %s", rustNormalized.totalBalance, rustNormalized.currency)
            }
            return@combine actions.copy(totalText = formatted, isLow = rustNormalized.isLow)
        }
        val balance = state.balance ?: return@combine actions
        val all = balance.recharge + balance.bonus
        if (all.isEmpty()) return@combine actions
        val primaryCurrency = all.firstOrNull {
            it.currency.equals("CNY", ignoreCase = true) || it.currency.equals("RMB", ignoreCase = true)
        }?.currency?.uppercase(java.util.Locale.US) ?: all.first().currency.uppercase(java.util.Locale.US)
        val total = all.filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
            .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return@combine actions }
        val formatted = when (primaryCurrency) {
            "CNY", "RMB" -> String.format(java.util.Locale.US, "¥%.2f", total)
            "USD" -> String.format(java.util.Locale.US, "$%.2f", total)
            else -> String.format(java.util.Locale.US, "%.2f %s", total, primaryCurrency)
        }
        actions.copy(totalText = formatted, isLow = total < 5.0)
    }
}


internal fun ChatViewModel.observeQuotaTurnConsumption() {
    viewModelScope.launch {
        var wasStreaming = false
        var pendingBefore: List<QuotaWindowUi>? = null
        var pendingBackend: AgentChatOptionsBackend? = null
        var pendingConvId: String? = null
        var pendingModel: AiModel? = null

        isStreaming.collect { streaming ->
            val conv = store.currentConversation.value
            val backend = nativeChatOptionsBackend(conv, newChatAgent.value)
            val isQuotaBackend = backend === codexBackend || backend === claudeBackend
            val currentModelId = selectedModelId.value.ifBlank { conv?.modelId.orEmpty() }
            val currentModel = availableModels.value.firstOrNull { it.id == currentModelId }
                ?: AiModel(id = currentModelId, displayName = currentModelId, family = ModelFamily.OTHER)

            if (!wasStreaming && streaming && isQuotaBackend && backend != null && conv != null && conv.id.isNotBlank()) {
                val before = runCatching { observeNativeComposerQuota(backend, currentModel).first() }.getOrNull().orEmpty()
                if (before.isNotEmpty()) {
                    pendingBefore = before
                    pendingBackend = backend
                    pendingConvId = conv.id
                    pendingModel = currentModel
                    sessionBaselineQuotas.putIfAbsent(conv.id, before)
                }
            } else if (wasStreaming && !streaming && pendingBackend != null && pendingConvId != null && pendingModel != null) {
                val b = pendingBackend!!
                val cid = pendingConvId!!
                val m = pendingModel!!
                val before = pendingBefore.orEmpty()
                pendingBefore = null
                pendingBackend = null
                pendingConvId = null
                pendingModel = null
                val lastAssistantId = rawMessages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
                viewModelScope.launch {
                    runCatching { refreshNativeComposerQuota(b, cid, m.id) }
                    delay(700L)
                    val after = runCatching { observeNativeComposerQuota(b, m).first() }.getOrNull().orEmpty()
                    if (after.isEmpty()) return@launch
                    formatQuotaDelta(before, after)?.let { turnDelta ->
                        val targetId = lastAssistantId ?: rawMessages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
                        if (!targetId.isNullOrBlank()) {
                            turnQuotaDeltas.update { it + (targetId to turnDelta) }
                        }
                    }
                    sessionBaselineQuotas[cid]?.let { baseline ->
                        formatQuotaDelta(baseline, after)?.let { sessionDelta ->
                            sessionQuotaDeltas.update { it + (cid to sessionDelta) }
                        }
                    }
                }
            }
            wasStreaming = streaming
        }
    }
}


internal fun ChatViewModel.formatQuotaDelta(before: List<QuotaWindowUi>, after: List<QuotaWindowUi>): String? {
    if (before.isEmpty() || after.isEmpty()) return null
    val beforeByLabel = before.associateBy { it.label }
    val drops = after.mapNotNull { afterWin ->
        val prev = beforeByLabel[afterWin.label] ?: return@mapNotNull null
        val dropPct = (prev.remaining - afterWin.remaining) * 100f
        if (dropPct < 0.05f) return@mapNotNull null
        val formatted = if (dropPct >= 1f && kotlin.math.abs(dropPct - kotlin.math.round(dropPct)) < 0.05f) {
            "-${kotlin.math.round(dropPct).toInt()}%"
        } else {
            String.format(java.util.Locale.US, "-%.1f%%", dropPct)
        }
        "${afterWin.label} $formatted"
    }
    return drops.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}


internal fun ChatViewModel.isFocusedNativeOptionsBackendImpl(backend: AgentChatOptionsBackend, conversationId: String?): Boolean {
    val conversation = store.currentConversation.value
    return conversation?.id == conversationId &&
        nativeChatOptionsBackend(conversation, newChatAgent.value) === backend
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
        dshBackend -> dshBackend.refreshBalance()
    }
}

internal fun ChatViewModel.refreshQuotasImpl(force: Boolean = true, showToastFeedback: Boolean = false) {
    viewModelScope.launch { RustBridgeControlStore.refreshAuthStatuses(rustSessionHub.chatStorageProfile()) }
    val conversation = store.currentConversation.value
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> refreshChatControlQuota()
        AgentBackendRegistry.Owner.NATIVE -> when (conversation?.agent) {
            AgentKind.CODEX -> {
                val id = conversation.id
                codexBackend.refreshModels()
                viewModelScope.launch {
                    val focused = store.currentConversation.value
                    if (focused?.id != id || backendRegistry.nativeAgentOf(focused) != AgentKind.CODEX) return@launch
                    if (codexBackend.nativeRuntimeId(id) != null) codexBackend.refreshFocusedNativeAccount(id)
                    else codexBackend.refreshRateLimits()
                }
            }
            AgentKind.OPENCODE -> openCodeBackend.refreshChatModels()
            AgentKind.CLAUDE -> {
                claudeBackend.refreshInfo(force)
                refreshClaudeChatAccount(force)
            }
            AgentKind.DSH -> dshBackend.onAppForegrounded()
            else -> agyBackend.refreshQuotas(force, showToastFeedback)
        }
    }
}
