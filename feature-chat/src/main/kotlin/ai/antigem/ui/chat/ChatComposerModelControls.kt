@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class
)

package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.ui.components.ChatToastType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntRect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

@Composable
internal fun ChatComposerQuickModelPopoverHost(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    currentConv: Conversation?,
    activeControls: AgentChatControls?,
    composerWidthPx: Int,
    quickModelOpen: Boolean,
    quickAnchor: IntRect?,
    quickDrag: QuickModelDragState,
    onFinishQuickModel: (QuickModelEntry?) -> Unit,
) {
    if (!quickModelOpen || quickAnchor == null || composerWidthPx <= 0 || state.isPaseoChat || state.isReadOnlyChat) return
    val claudeBackend = viewModel.claudeBackend
    val claudeInfos = if (state.isClaudeChat) claudeBackend.modelInfos.collectAsStateWithLifecycle().value else emptyList()
    val activeQuickModelId = activeControls?.modelId?.takeIf { currentConv?.acpProvider != null }
        ?: state.selectedModelId
    val allModelsLabel = stringResource(R.string.chat_quick_model_all_models)
    val quickEntries = remember(
        allModelsLabel,
        currentConv?.acpProvider,
        activeControls?.models,
        state.isClaudeChat,
        claudeInfos,
        state.enabledModels,
        activeQuickModelId
    ) {
        val raw: List<QuickModelEntry> = when {
            currentConv?.acpProvider != null -> activeControls?.models.orEmpty().map { m ->
                QuickModelEntry(
                    id = m.id,
                    name = m.displayName.ifBlank { m.id },
                    family = m.family
                )
            }
            state.isClaudeChat && claudeInfos.isNotEmpty() -> claudeInfos.filterNot { it.disabled }.map { m ->
                QuickModelEntry(
                    id = m.value,
                    name = m.displayName.ifBlank { m.value },
                    family = ModelFamily.CLAUDE
                )
            }
            else -> state.enabledModels.map { m ->
                QuickModelEntry(
                    id = m.id,
                    name = m.displayName.ifBlank { m.id },
                    family = m.family
                )
            }
        }
        val capped = if (raw.size <= 6) raw else {
            val top = raw.take(6).toMutableList()
            val cur = raw.firstOrNull { it.id == activeQuickModelId }
            if (cur != null && top.none { it.id == cur.id }) {
                top[top.lastIndex] = cur
            }
            top
        }
        buildList {
            add(QuickModelEntry(id = "__more__", name = allModelsLabel, isMore = true))
            addAll(capped)
        }
    }
    ComposerQuickModelPopover(
        entries = quickEntries,
        currentModelId = activeQuickModelId,
        composerWidth = with(LocalDensity.current) { composerWidthPx.toDp() },
        anchor = quickAnchor,
        drag = quickDrag,
        onSelect = { onFinishQuickModel(it) },
        onDismiss = { onFinishQuickModel(null) }
    )
}

private enum class ComposerControlSource {
    UNAVAILABLE, ROUTED, NATIVE_OPTIONS, AGY_ACP_DRAFT
}

private fun composerControlSource(
    activeControls: AgentChatControls?,
    hasBackendControls: Boolean,
    modelControlsReady: Boolean,
    isAgyAcp: Boolean,
    hasNativeOptions: Boolean,
): ComposerControlSource = when {
    !modelControlsReady -> ComposerControlSource.UNAVAILABLE
    hasBackendControls -> if (activeControls == null) ComposerControlSource.UNAVAILABLE else ComposerControlSource.ROUTED
    isAgyAcp -> ComposerControlSource.AGY_ACP_DRAFT
    hasNativeOptions -> ComposerControlSource.NATIVE_OPTIONS
    else -> ComposerControlSource.UNAVAILABLE
}

/** Independent composition scope for the model card and native control projections. */
@Composable
internal fun ChatComposerModelControls(
    viewModel: ChatViewModel,
    inputState: TextFieldState,
    state: ChatComposerUiState,
    callbacks: ChatComposerCallbacks,
    composerSpan: IntRange,
    activeModelAnchor: IntRect?,
    activeControls: AgentChatControls?,
    hasBackendControls: Boolean,
    isUploadingAttachment: Boolean,
) {
    if (!state.isModelPopoverOpen || state.isReadOnlyChat || composerSpan.isEmpty() || activeModelAnchor == null) return
    val chatControlQuota = if (hasBackendControls && state.showModelQuota)
        viewModel.activeChatQuota.collectAsStateWithLifecycle().value else null
    val context = LocalContext.current
    val currentConv = state.currentConv
    val draftAgent = state.draftAgent
    val selectedModelId = state.selectedModelId
    val currentModel = state.currentModel
    val isPaseoChat = state.isPaseoChat
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)
    val modelControlsReady = resolveComposerAvailability(state, activeControls, hasBackendControls).controlsReady
    val primaryAgent = when {
        isPaseoChat -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider)
        else -> currentConv?.agent ?: draftAgent
    }
    val teamSupported = primaryAgent?.let { ai.antigem.data.agent.paseo.teamProviderId(it) } != null
    val isAgyAcp = currentConv?.acpProvider == "agy" ||
        (currentConv == null && primaryAgent == AgentKind.AGY &&
            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp")
    val nativeOptionsBackend = viewModel.nativeChatOptionsBackend(currentConv, draftAgent)
    val source = composerControlSource(
        activeControls, hasBackendControls, modelControlsReady, isAgyAcp,
        nativeOptionsBackend != null
    )
    val sections = when (source) {
        ComposerControlSource.UNAVAILABLE, ComposerControlSource.AGY_ACP_DRAFT -> ComposerCardSections()
        ComposerControlSource.ROUTED -> routedComposerSections(viewModel, state, checkNotNull(activeControls), chatControlQuota)
        ComposerControlSource.NATIVE_OPTIONS -> nativeComposerSections(
            viewModel, checkNotNull(nativeOptionsBackend), currentConv?.id, currentModel, selectedModelId, state.showModelQuota
        )
    }

    // Execution owner is distinct from native Build/Plan and other Agent modes.
    val teamSwitchScope = rememberCoroutineScope()
    var switchingTeam by remember(state.activeConversationKey) { mutableStateOf(false) }
    fun canSwitchOwner(): Boolean {
        if (inputState.text.isNotBlank() || state.attachments.isNotEmpty() || isUploadingAttachment) {
            showToast(context.getString(R.string.composer_finish_draft), ChatToastType.INFO)
            return false
        }
        return !switchingTeam
    }
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val localTeamSelectedIds by viewModel.codexBackend.localTeam.selected.collectAsStateWithLifecycle()
    val isLocalTeam = currentConv?.id?.let { it in localTeamSelectedIds } == true
    val canOfferLocalTeam = !isPaseoChat && primaryAgent == AgentKind.CODEX &&
        currentConv?.acpProvider == null && currentConv?.isCloud != true &&
        (isLocalTeam || (viewModel.codexBackend.localTeam.hasEnabledMemberKind(enabledAgents) && viewModel.codexBackend.localTeam.available() &&
            (currentConv == null || currentConv.id.startsWith("codex-new-"))))
    val soloLabel = stringResource(R.string.composer_run_solo)
    val teamModeLabel = stringResource(R.string.chat_history_drawer_team)
    val localTeamLabel = stringResource(R.string.chat_local_team_mode)
    val paseoTeamLabel = stringResource(R.string.chat_local_team_paseo_mode)
    val paseoProvidersList = state.paseoProviders
    val acpProviderId = currentConv?.acpProvider?.takeIf { it.isNotBlank() }
    val matchingPaseoAcpProvider = acpProviderId?.let { id ->
        paseoProvidersList.firstOrNull { it.available && it.id.equals(id, ignoreCase = true) }?.id
    }
    val hasPaseoAntigravity = paseoProvidersList.any { it.available && it.id == "antigravity" }
    val fallbackTeamAgent = enabledAgents.firstOrNull {
        it != AgentKind.AGY && ai.antigem.data.agent.paseo.teamProviderId(it) != null
    }
    val isAgyNonCloud = primaryAgent == AgentKind.AGY && currentConv?.isCloud != true
    val executionModes = buildList {
        if (isAgyNonCloud && !isPaseoChat) {
            add(ComposerControlOption("agy-hub", "Hub", !isAgyAcp) {
                if (canSwitchOwner() && isAgyAcp) {
                    if (viewModel.switchAgyProtocol(currentConv?.id, useAcp = false)) {
                        callbacks.onSetModelPopoverOpen(false)
                    }
                }
            })
            if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                add(ComposerControlOption("agy-acp", "ACP", isAgyAcp) {
                    if (canSwitchOwner() && !isAgyAcp) {
                        if (viewModel.switchAgyProtocol(currentConv?.id, useAcp = true)) {
                            callbacks.onSetModelPopoverOpen(false)
                        }
                    }
                })
            }
            val agyTeamAgent = if (hasPaseoAntigravity || fallbackTeamAgent == null) AgentKind.AGY else fallbackTeamAgent
            val agyTeamModel = if (agyTeamAgent == AgentKind.AGY) selectedModelId else ""
            if (hasPaseoAntigravity || fallbackTeamAgent != null) {
                add(ComposerControlOption("paseo-team", if (switchingTeam) "$teamModeLabel…" else teamModeLabel, false) {
                    if (canSwitchOwner()) {
                        switchingTeam = true
                        teamSwitchScope.launch {
                            try {
                                if (viewModel.enterTeamMode(currentConv?.id, agyTeamAgent, agyTeamModel)) {
                                    callbacks.onSetModelPopoverOpen(false)
                                }
                            } finally {
                                switchingTeam = false
                            }
                        }
                    }
                })
            }
        } else {
            val canEnterTeam = isPaseoChat || ((teamSupported || matchingPaseoAcpProvider != null) && currentConv?.isCloud != true)
            if ((canEnterTeam || canOfferLocalTeam) && (!isPaseoChat || primaryAgent != null)) {
                add(ComposerControlOption("native-solo", soloLabel, !isPaseoChat && !isLocalTeam) {
                    if (canSwitchOwner()) {
                        val changed = when {
                            isPaseoChat -> viewModel.leaveTeamMode(currentConv?.id)
                            isLocalTeam -> viewModel.chooseLocalTeam(currentConv?.id, enabled = false)
                            else -> false
                        }
                        if (changed) callbacks.onSetModelPopoverOpen(false)
                    }
                })
            }
            if (canOfferLocalTeam) {
                add(ComposerControlOption("native-local-team", localTeamLabel, isLocalTeam) {
                    if (!isLocalTeam && canSwitchOwner() && viewModel.chooseLocalTeam(currentConv?.id, enabled = true)) {
                        callbacks.onSetModelPopoverOpen(false)
                    }
                })
            }
            if (canEnterTeam) {
                val teamLabel = if (canOfferLocalTeam) paseoTeamLabel else teamModeLabel
                add(ComposerControlOption("paseo-team", if (switchingTeam) "$teamLabel…" else teamLabel, isPaseoChat) {
                    if (canSwitchOwner()) {
                        switchingTeam = true
                        teamSwitchScope.launch {
                            try {
                                val entered = when {
                                    matchingPaseoAcpProvider != null && primaryAgent == null ->
                                        viewModel.enterTeamModeForProvider(currentConv?.id, matchingPaseoAcpProvider, selectedModelId)
                                    primaryAgent != null ->
                                        viewModel.enterTeamMode(currentConv?.id, primaryAgent, selectedModelId)
                                    else -> false
                                }
                                if (entered) {
                                    callbacks.onSetModelPopoverOpen(false)
                                }
                            } finally {
                                switchingTeam = false
                            }
                        }
                    }
                })
            }
        }
    }

    // Keep selectedModelId out of the popover key so switching reasoning tiers
    // (including AGY Hub model-variant tiers) preserves DsSlidingSelector spring
    // animations instead of tearing down and recreating the popup on every slide.
    val unifiedControlGroups = buildList {
        addAll(sections.controlGroups)
        if (isPaseoChat && state.isActivelyRunning) {
            add(
                ComposerOptionGroup(
                    category = AgentControlCategory.OTHER,
                    title = stringResource(R.string.agclio_composer_send_while_running),
                    advanced = false,
                    id = "paseo-turn-behavior",
                    options = listOf(
                        ComposerControlOption(
                            id = "steer",
                            label = stringResource(R.string.paseo_composer_steer),
                            selected = state.paseoTurnBehavior == "steer",
                            onSelect = { callbacks.onSetPaseoTurnBehavior("steer") }
                        ),
                        ComposerControlOption(
                            id = "interrupt",
                            label = stringResource(R.string.paseo_composer_interrupt),
                            selected = state.paseoTurnBehavior == "interrupt",
                            onSelect = { callbacks.onSetPaseoTurnBehavior("interrupt") }
                        )
                    )
                )
            )
        }
    }
    val acpSettingsTarget = if (!isPaseoChat && sections.controlGroups.acpAdvancedSessionGroups().isNotEmpty()) {
        val provider = currentConv?.acpProvider
        val id = currentConv?.id
        val nativeSession = id?.let { viewModel.acpBackend.sessions.value[it]?.transcript?.conversation?.sessionId }
        if (id != null && provider != null && !nativeSession.isNullOrBlank()) {
            AcpSessionSettingsTarget(id, provider, nativeSession)
        } else null
    } else null
    key(state.activeConversationKey, source, nativeOptionsBackend) {
        ComposerModelCardPopover(
            currentModel = currentModel,
            composerSpan = composerSpan,
            anchor = activeModelAnchor,
            quotaWindows = sections.quotaWindows.takeIf { state.showModelQuota }.orEmpty(),
            quotaSections = sections.quotaSections.takeIf { state.showModelQuota }.orEmpty(),
            accountBalance = sections.accountBalance.takeIf { state.showModelQuota },
            quotaLoading = state.showModelQuota && source == ComposerControlSource.ROUTED && chatControlQuota?.loading == true,
            quotaError = chatControlQuota?.error.takeIf { state.showModelQuota && source == ComposerControlSource.ROUTED },
            executionModes = executionModes.takeIf { it.size > 1 }.orEmpty(),
            controlGroups = unifiedControlGroups,
            extraActions = emptyList(),
            onOpenAcpSessionSettings = acpSettingsTarget?.let { target ->
                { callbacks.onOpenAcpSessionSettings(target) }
            },
            onOpenFullPicker = { callbacks.onOpenModelSelector() },
            onDismiss = { callbacks.onSetModelPopoverOpen(false) },
        )
    }
}

/** One immutable presentation of the existing model card; native state remains in its backend. */
private data class ComposerCardSections(
    val quotaWindows: List<QuotaWindowUi> = emptyList(),
    val quotaSections: List<Pair<String, List<QuotaWindowUi>>> = emptyList(),
    val accountBalance: ComposerBalanceUi? = null,
    val controlGroups: List<ComposerOptionGroup> = emptyList(),
)

@Composable
private fun routedComposerSections(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    controls: AgentChatControls,
    chatControlQuota: AgentQuotaStatus?,
): ComposerCardSections {
    val quotaSections = if (!state.showModelQuota || chatControlQuota == null) emptyList() else {
        val observed = chatControlQuota.observedAtMs
        var quotaNow by remember(observed) { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(observed) {
            if (observed == null || chatControlQuota.nativeBuckets.isEmpty()) return@LaunchedEffect
            quotaNow = System.currentTimeMillis()
            while (quotaNow - observed <= 300_000L) {
                delay(1000)
                quotaNow = System.currentTimeMillis()
            }
        }
        chatControlQuota.displayGroups(quotaNow).map { group ->
            group.label to group.windows.map { window ->
                QuotaWindowUi(window.label, window.remaining, window.resetIso, oneDecimal = true)
            }
        }
    }
    val context = LocalContext.current
    val provider = state.currentConv?.acpProvider?.takeUnless { state.isPaseoChat }
    val sessionId = state.currentConv?.sessionId
    val controlGroups = remember(controls.options, controls.conversationId, controls.modelId, provider,
        sessionId, context, LocalConfiguration.current.locales, viewModel) {
        if (provider == null) {
            projectComposerControlGroups(context, controls.options) { option, choice ->
                viewModel.selectChatOption(option.id, choice, controls.conversationId)
            }
        } else {
            val id = controls.conversationId
            val nativeSession = viewModel.acpBackend.sessions.value[id]?.transcript?.conversation?.sessionId
            projectAcpSessionControlGroups(context, viewModel, controls, provider, nativeSession)
        }
    }
    LaunchedEffect(controls.conversationId, state.showModelQuota) {
        if (state.showModelQuota) viewModel.refreshChatControlQuota()
    }
    return ComposerCardSections(quotaSections = quotaSections, controlGroups = controlGroups)
}

@Composable
private fun nativeComposerSections(
    viewModel: ChatViewModel,
    backend: AgentChatOptionsBackend,
    conversationId: String?,
    currentModel: AiModel,
    selectedModelId: String,
    showQuota: Boolean,
): ComposerCardSections {
    LaunchedEffect(backend, conversationId, selectedModelId, showQuota) {
        if (showQuota) viewModel.refreshNativeComposerQuota(backend, conversationId, selectedModelId)
    }
    return key(backend, conversationId) {
        val context = LocalContext.current
        val modelIdFlow = remember { MutableStateFlow(selectedModelId) }
        SideEffect {
            if (modelIdFlow.value != selectedModelId) modelIdFlow.value = selectedModelId
        }
        val optionsFlow = remember {
            modelIdFlow.flatMapLatest { id -> backend.observeChatOptions(id) }
        }
        val options by optionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
        val windows = if (showQuota) {
            val quotaFlow = remember(viewModel, backend, currentModel) { viewModel.observeNativeComposerQuota(backend, currentModel) }
            quotaFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        } else emptyList()
        val accountBalance = if (showQuota) {
            val balanceFlow = remember(viewModel, backend) { viewModel.observeNativeComposerBalance(backend) }
            balanceFlow.collectAsStateWithLifecycle(initialValue = null).value
        } else null
        val pending by viewModel.confirmedComposerChoices.collectAsStateWithLifecycle()
        val binding = viewModel.nativeComposerBinding(backend, conversationId, selectedModelId)
        DisposableEffect(binding) {
            if (binding != null) viewModel.attachConfirmedComposer(binding)
            onDispose { if (binding != null) viewModel.detachConfirmedComposer(binding) }
        }
        LaunchedEffect(binding, options, pending) {
            if (binding != null) viewModel.observeConfirmedComposerChoices(binding, options)
        }
        // A native settings refresh can temporarily omit a confirmed control. Preserve its
        // measured row only while the same native owner still has a pending selection.
        val lastOptions = remember(binding) { linkedMapOf<String, AgentControl>() }
        SideEffect {
            options.forEach { lastOptions[it.id] = it }
        }
        val liveOptions = options.associateBy { it.id }
        val waiting = lastOptions.values.filter { option ->
            option.id !in liveOptions && binding != null &&
                pending.containsKey(ChatViewModel.NativeComposerKey(binding, option.id))
        }
        val displayOptions = if (waiting.isEmpty()) options else {
            val retained = waiting.associateBy { it.id }
            lastOptions.keys.mapNotNull { liveOptions[it] ?: retained[it] } +
                options.filter { it.id !in lastOptions }
        }
        val controlGroups = remember(displayOptions, pending, binding, context, LocalConfiguration.current.locales, viewModel, backend, conversationId, selectedModelId) {
            projectComposerControlGroups(
                context = context,
                controls = displayOptions,
                pendingOf = { option -> binding?.let { pending[ChatViewModel.NativeComposerKey(it, option.id)] } },
            ) { option, choice ->
                if (option.confirmedWrite) {
                    if (binding != null) viewModel.selectConfirmedComposerChoice(binding, option, choice)
                } else if (viewModel.isFocusedNativeOptionsBackend(backend, conversationId)) {
                    backend.selectChatOption(conversationId, selectedModelId, option.id, choice)
                }
            }
        }
        ComposerCardSections(quotaWindows = windows, accountBalance = accountBalance, controlGroups = controlGroups)
    }
}
