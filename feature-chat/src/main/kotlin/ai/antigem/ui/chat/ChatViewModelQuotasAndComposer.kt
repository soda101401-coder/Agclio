package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.AgentChatBackend
import android.app.Application
import androidx.lifecycle.viewModelScope
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.AiModel
import kotlinx.coroutines.flow.first
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.AgyQuotaGroups
import ai.antigem.domain.model.groupModelsByBaseName
import ai.antigem.data.agent.AgentChatOptionsBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import ai.antigem.ui.chat.ChatViewModel.*

internal fun ChatViewModel.buildActiveRunStatesFlow(): StateFlow<Map<String, ai.antigem.domain.model.AgentRunSnapshot>> =
    combine(
        backendRegistry.nativeRunStates(),
        acpRunSnapshots,
        paseoBackend.runStates,
    ) { native, acp, paseo ->
        buildMap {
            native.forEach { snapshot ->
                if (snapshot.conversationId.isNotBlank() ||
                    (snapshot.agent == AgentKind.DSH && snapshot.phase == AgentRunPhase.WAITING_MODEL)
                ) put(snapshot.conversationId, snapshot)
            }
            putAll(acp)
            putAll(paseo)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())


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
        ?: conv?.paseoProvider?.takeIf { it.isNotBlank() }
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
    val transcript = acpBackend.sessions.value[conversation.id]?.transcript?.takeIf { it.hasHistory } ?: return null
    // Focus may change before the routed flow catches up. Reuse the selected transcript meanwhile.
    return if (routedMessages.firstOrNull()?.conversationId == conversation.id) routedMessages else transcript.messages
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
        if (runtimeId == null) claudeAccount.clearSessionAccount()
        else claudeAccount.refreshSessionAccount(id, runtimeId, force)
    } else {
        claudeAccount.clearSessionAccount()
        if (force) claudeAccount.refreshUsage(force = true, recheckSignIn = true)
        else claudeAccount.refreshStatus()
    }
}


internal fun ChatViewModel.buildClaudeQuotasFlow(): Flow<List<ModelQuota>> =
    combine(
        claudeBackend.selectedModelId,
        claudeBackend.rateLimits,
        claudeChatUsage,
        ai.antigem.domain.model.ModelGroupPrefs.overrides(ai.antigem.domain.model.QuotaAgent.CLAUDE),
        ai.antigem.domain.model.ModelGroupPrefs.pillWindow(ai.antigem.domain.model.QuotaAgent.CLAUDE)
    ) { modelId, live, usage, overrides, pill ->
        // plan limits belong to Claude's own models; a custom provider's model has none
        if (ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(modelId).isNotEmpty()) return@combine emptyList()
        val groups = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groups(usage, live)
        val group = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groupOf(modelId, claudeBackend.modelLabel(modelId), groups, overrides)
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

/** On-demand presentation of existing quota state; opening a panel does not create a persistent subscription. */
internal fun ChatViewModel.observeNativeComposerQuotaImpl(backend: AgentChatOptionsBackend, model: AiModel): Flow<List<QuotaWindowUi>> {
    val application = getApplication<Application>()
    ModelGroupPrefs.init(application)
    return when (backend) {
        claudeBackend -> if (ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(model.id).isNotEmpty()) {
            flowOf(emptyList())
        } else combine(claudeBackend.rateLimits, claudeChatUsage, ModelGroupPrefs.overrides(QuotaAgent.CLAUDE)) { limits, usage, overrides ->
            val groups = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groups(usage, limits)
            ai.antigem.data.agent.claude.ClaudeQuotaGroups.groupOf(model.id, model.displayName, groups, overrides)
                ?.headerWindows.orEmpty()
        }
        codexBackend -> codexBackend.chatRateLimits.map { ai.antigem.ui.codex.codexQuotaWindows(it, application.resources) }
        agyBackend -> combine(agyBackend.enabledModels, agyBackend.quotaSummary, agyBackend.quotas,
            ModelGroupPrefs.overrides(QuotaAgent.AGY)) { models, summary, quotas, overrides ->
            val quotaModel = groupModelsByBaseName(models).firstOrNull { family ->
                family.variants.any { it.model.id == model.id }
            }?.variants?.firstOrNull()?.model ?: models.firstOrNull { it.id == model.id } ?: model
            val windows = AgyQuotaGroups.groupOf(quotaModel, AgyQuotaGroups.groups(summary), overrides)
                ?.headerWindows.orEmpty()
            windows.ifEmpty {
                val quota = quotas.firstOrNull { it.modelId == model.id }
                buildList {
                    quota?.remainingFraction?.let { fraction ->
                        add(QuotaWindowUi("5 小时", fraction, resetIso = quota.resetTime, countdown = quota.resetCountdown))
                    }
                    quota?.weeklyRemainingFraction?.let { fraction ->
                        add(QuotaWindowUi("7 天", fraction, countdown = quota.weeklyResetCountdown))
                    }
                }
            }
        }
        else -> flowOf(emptyList())
    }
}


internal fun ChatViewModel.observeNativeComposerBalanceImpl(backend: AgentChatOptionsBackend): Flow<ComposerBalanceUi?> {
    if (backend !== dshBackend) return flowOf(null)
    return dshBackend.accountState.map { state ->
        if (!state.signedIn) return@map null
        // The account page and composer use the same engine-provided links.
        val actions = ComposerBalanceUi(
            totalText = null,
            topUpUrl = state.links?.topUpUrl?.takeIf { it.isNotBlank() },
            usageUrl = state.links?.usageUrl?.takeIf { it.isNotBlank() }
        )
        val balance = state.balance ?: return@map actions
        val all = balance.recharge + balance.bonus
        if (all.isEmpty()) return@map actions
        val primaryCurrency = all.firstOrNull {
            it.currency.equals("CNY", ignoreCase = true) || it.currency.equals("RMB", ignoreCase = true)
        }?.currency?.uppercase(java.util.Locale.US) ?: all.first().currency.uppercase(java.util.Locale.US)
        val total = all.filter { it.currency.equals(primaryCurrency, ignoreCase = true) }
            .sumOf { it.balance.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return@map actions }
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
            val isQuotaBackend = backend === codexBackend || backend === claudeBackend || backend === agyBackend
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


internal fun ChatViewModel.attachConfirmedComposerImpl(binding: NativeComposerBinding) {
    visibleComposerBindings.add(binding)
}


internal fun ChatViewModel.detachConfirmedComposerImpl(binding: NativeComposerBinding) {
    visibleComposerBindings.remove(binding)
    _confirmedComposerChoices.update { all ->
        all.filterNot { (key, pending) -> key.binding == binding && pending.inFlight == null }
    }
}


internal fun ChatViewModel.nativeComposerBindingImpl(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String): NativeComposerBinding? {
    if (!isFocusedNativeOptionsBackend(backend, conversationId)) return null
    if ((backend as? AgentChatBackend)?.selectedModelId?.value != modelId) return null
    val scope = backend.confirmedChatOptionsScope() ?: return null
    return NativeComposerBinding(backend, conversationId, modelId, scope)
}

// Owned by the chat, not a popover. All releases and completion callbacks are reduced on Main.

internal fun ChatViewModel.selectConfirmedComposerChoiceImpl(binding: NativeComposerBinding, option: ai.antigem.data.agent.AgentControl, choice: String) {
    if (nativeComposerBinding(binding.backend, binding.conversationId, binding.modelId) != binding) return
    val key = NativeComposerKey(binding, option.id)
    val previous = _confirmedComposerChoices.value[key]
    if (previous?.inFlight != null && previous.target == choice) return
    val securityScope = when (option.semantic) {
        ai.antigem.data.agent.AgentControlCategory.PERMISSION,
        ai.antigem.data.agent.AgentControlCategory.REVIEW -> option.scope
        else -> null
    }
    val next = previous?.select(choice) ?: ConfirmedComposerChoice(choice, choice, securityScope)
    _confirmedComposerChoices.update { it + (key to next) }
    if (previous?.inFlight == null) submitConfirmedComposerChoice(key, choice)
}


internal fun ChatViewModel.submitConfirmedComposerChoice(key: NativeComposerKey, choice: String) {
    val binding = key.binding
    if (nativeComposerBinding(binding.backend, binding.conversationId, binding.modelId) != binding) {
        _confirmedComposerChoices.update { it - key }
        return
    }
    binding.backend.selectConfirmedChatOption(binding.conversationId, binding.modelId, key.optionId, choice) { accepted ->
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val current = _confirmedComposerChoices.value[key] ?: return@launch
            if (current.inFlight != choice) return@launch
            val next = current.complete(choice, accepted)
            if (nativeComposerBinding(binding.backend, binding.conversationId, binding.modelId) != binding) {
                _confirmedComposerChoices.update { it - key }
                return@launch
            }
            _confirmedComposerChoices.update {
                if (next == null || (next.inFlight == null && binding !in visibleComposerBindings)) it - key
                else it + (key to next)
            }
            if (next?.inFlight != null) submitConfirmedComposerChoice(key, next.inFlight)
        }
    }
}


internal fun ChatViewModel.observeConfirmedComposerChoicesImpl(binding: NativeComposerBinding, options: List<ai.antigem.data.agent.AgentControl>) {
    val liveById = options.associateBy { it.id }
    _confirmedComposerChoices.update { all ->
        all.filterNot { (key, pending) ->
            if (key.binding == binding) {
                val live = liveById[key.optionId]
                pending.observe(live?.selectedId, live?.choices?.any { it.id == pending.target } == true) == null
            } else key.binding.backend === binding.backend && pending.inFlight == null
        }
    }
}


internal suspend fun ChatViewModel.refreshNativeComposerQuotaImpl(backend: AgentChatOptionsBackend, conversationId: String?, modelId: String) {
    if (!isFocusedNativeOptionsBackend(backend, conversationId)) return
    when (backend) {
        claudeBackend -> if (ai.antigem.data.agent.claude.ClaudeChatBackend.providerOf(modelId).isEmpty()) refreshClaudeChatAccount()
        codexBackend -> {
            if (codexBackend.availableModels.value.isEmpty()) codexBackend.refreshModels()
            if (conversationId != null && codexBackend.nativeRuntimeId(conversationId) != null)
                codexBackend.refreshFocusedNativeAccount(conversationId)
            else codexBackend.refreshRateLimits()
        }
        agyBackend -> agyBackend.refreshQuotas(force = true, showToastFeedback = false)
        dshBackend -> dshBackend.refreshBalance()
    }
}

internal fun ChatViewModel.refreshQuotasImpl(force: Boolean = true, showToastFeedback: Boolean = false) {
    val conversation = store.currentConversation.value
    when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.PASEO -> paseoBackend.refreshProviders()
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
