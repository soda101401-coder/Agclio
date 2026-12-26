@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class
)

package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.theme.DsPopupTriggerState
import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.session.ProviderControlCatalog
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.toAgentControl
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.toProviderId
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.ui.components.AgentControlText
import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelFamily
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.ui.components.ChatToastType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntRect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    quickModels: List<AiModel>,
    activeQuickModelId: String,
    quickAnchor: IntRect?,
    quickDrag: QuickModelDragState,
    onFinishQuickModel: (QuickModelEntry?) -> Unit,
    modelMenuTrigger: DsPopupTriggerState,
) {
    if (!quickModelOpen || quickAnchor == null || composerWidthPx <= 0 || state.isPaseoChat || state.isReadOnlyChat) return
    val allModelsLabel = stringResource(R.string.chat_quick_model_all_models)
    val quickEntries = remember(
        allModelsLabel,
        currentConv?.acpProvider,
        activeControls?.models,
        quickModels,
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
            else -> quickModels.map { m ->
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
        onDismiss = { onFinishQuickModel(null) },
        trigger = modelMenuTrigger,
    )
}

internal enum class ComposerControlSource {
    UNAVAILABLE, ROUTED, NATIVE_OPTIONS, AGY_ACP_DRAFT
}

internal fun composerControlSource(
    activeControls: AgentChatControls?,
    hasBackendControls: Boolean,
    modelControlsReady: Boolean,
    isAgyAcp: Boolean,
    hasNativeOptions: Boolean,
): ComposerControlSource = when {
    !modelControlsReady -> ComposerControlSource.UNAVAILABLE
    hasBackendControls -> if (activeControls?.connection == AgentConnection.READY) {
        ComposerControlSource.ROUTED
    } else {
        ComposerControlSource.UNAVAILABLE
    }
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
    modelMenuTrigger: DsPopupTriggerState,
    activeControls: AgentChatControls?,
    hasBackendControls: Boolean,
    isUploadingAttachment: Boolean,
) {
    if (!state.isModelPopoverOpen || state.isReadOnlyChat || composerSpan.isEmpty() || activeModelAnchor == null) return
    val context = LocalContext.current
    val currentConv = state.currentConv
    val draftAgent = state.draftAgent
    val selectedModelId = state.selectedModelId
    val currentModel = state.currentModel
    val isPaseoChat = state.isPaseoChat
    fun showToast(message: String, type: ChatToastType? = null) = callbacks.showToast(message, type)
    val primaryAgent = when {
        isPaseoChat -> ai.antigem.data.agent.paseo.paseoAgentKind(currentConv?.paseoProvider)
        else -> currentConv?.agent ?: draftAgent
    }
    val chatControlQuotaFlow = remember(viewModel, currentConv?.id, primaryAgent) {
        viewModel.observeChatControlQuota(currentConv?.id, primaryAgent)
    }
    val chatControlQuota by chatControlQuotaFlow.collectAsStateWithLifecycle(initialValue = null)
    val isAgyAcp = currentConv?.acpProvider == "agy" ||
        (currentConv == null && primaryAgent == AgentKind.AGY &&
            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
            ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp")
    val nativeOptionsBackend = viewModel.nativeChatOptionsBackend(currentConv, draftAgent)
    val unifiedControls by viewModel.unifiedComposerControls.collectAsStateWithLifecycle()
    val rustSession = currentConv?.let { conversation ->
        viewModel.backendRegistry.rustBackendFor(conversation)?.let { backend ->
            !backend.isDraft(conversation.id)
        }
    } == true
    val effectiveControls = (if (rustSession) unifiedControls else activeControls)
        ?.takeIf { it.conversationId == currentConv?.id }
    val routedOwner = hasBackendControls || rustSession
    val modelControlsReady = resolveComposerAvailability(state, effectiveControls, routedOwner).controlsReady
    val source = composerControlSource(effectiveControls, routedOwner, modelControlsReady, isAgyAcp, nativeOptionsBackend != null)
    val sections = when (source) {
        ComposerControlSource.UNAVAILABLE, ComposerControlSource.AGY_ACP_DRAFT -> ComposerCardSections()
        ComposerControlSource.ROUTED -> {
            val controls = checkNotNull(effectiveControls)
            if (nativeOptionsBackend != null) {
                // Native facade may supply quota details, never a second live control surface.
                val routedGroups = viewModel.routedControlSurface(controls)
                    ?.let { liveComposerControlGroups(viewModel, it, controls.options) }.orEmpty()
                nativeComposerSections(viewModel, nativeOptionsBackend, currentConv?.id, currentModel,
                    selectedModelId, state.showModelQuota, includeControlGroups = false)
                    .copy(controlGroups = routedGroups)
            } else routedComposerSections(viewModel, state, controls, chatControlQuota)
        }
        ComposerControlSource.NATIVE_OPTIONS -> nativeComposerSections(
            viewModel, checkNotNull(nativeOptionsBackend), currentConv?.id, currentModel, selectedModelId, state.showModelQuota,
        )
    }
    val draftControls = rememberDraftQuickPanelControls(viewModel, state,
        currentConv?.toProviderId() ?: primaryAgent?.toProviderId(), sections.controlGroups.isNotEmpty())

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
    val nativeLabel = stringResource(R.string.composer_run_native)
    val paseoLabel = stringResource(R.string.settings_section_paseo_title)
    val acpProvider = currentConv?.acpProvider
    val primaryEnabled = primaryAgent != null && primaryAgent in enabledAgents
    val nativePaseoProvider = primaryAgent?.takeIf {
        primaryEnabled && (acpProvider == null || ai.antigem.data.agent.acp.AcpPreferences.builtIn(it)?.id == acpProvider)
    }?.let { ai.antigem.data.agent.paseo.teamProviderId(it) }
    val matchingPaseoAcpProvider = acpProvider?.let { id ->
        state.paseoProviders.firstOrNull { it.available && it.id.equals(id, ignoreCase = true) }?.id
    }
    val paseoUi by viewModel.paseoUiState.collectAsStateWithLifecycle()
    val paseoConfig = paseoUi.config
    val paseoStartupPhase = paseoUi.startupPhase
    val paseoTarget = paseoDraftSwitchTarget(
        nativePaseoProvider ?: matchingPaseoAcpProvider,
        enabled = paseoConfig.enabled,
        catalogReady = state.paseoConnected && paseoStartupPhase == PaseoStartupPhase.READY,
        providers = state.paseoProviders,
    )
    val isLoading by viewModel.isLoadingConversation.collectAsStateWithLifecycle()
    val isUnsent = state.messages.isEmpty() && !state.isActivelyRunning && !state.isReadOnlyChat && !isLoading
    val isNativeDraft = isUnsent && !isPaseoChat && currentConv?.isCloud != true &&
        (currentConv == null || currentConv.title == "New Chat")
    val canChooseRuntime = if (isPaseoChat) {
        isUnsent && primaryEnabled && isPaseoDraftId(currentConv?.id)
    } else {
        isNativeDraft && paseoTarget != null
    }
    val executionModes = if (canChooseRuntime) listOf(
        ComposerControlOption("native", nativeLabel, !isPaseoChat) {
            if (isPaseoChat && canSwitchOwner() && viewModel.leaveTeamMode(currentConv?.id)) {
                callbacks.onSetModelPopoverOpen(false)
            }
        },
        ComposerControlOption("paseo", if (switchingTeam) "$paseoLabel…" else paseoLabel, isPaseoChat) {
            if (!isPaseoChat && paseoTarget != null && canSwitchOwner()) {
                switchingTeam = true
                teamSwitchScope.launch {
                    try {
                        val entered = if (nativePaseoProvider != null && primaryAgent != null) {
                            viewModel.enterTeamMode(currentConv?.id, primaryAgent, selectedModelId)
                        } else {
                            viewModel.enterTeamModeForProvider(currentConv?.id, paseoTarget, selectedModelId)
                        }
                        if (entered) callbacks.onSetModelPopoverOpen(false)
                    } finally {
                        switchingTeam = false
                    }
                }
            }
        },
    ) else emptyList()

    // Keep selectedModelId out of the popover key so switching reasoning tiers
    // (including AGY Hub model-variant tiers) preserves DsSlidingSelector spring
    // animations instead of tearing down and recreating the popup on every slide.
    val foldSteps = ai.antigem.ui.components.LocalChatDisplayMode.current != ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val unifiedControlGroups = buildList {
        addAll(draftControls?.groups ?: sections.controlGroups)
        if (isPaseoChat && state.isActivelyRunning) {
            add(
                ComposerOptionGroup(
                    category = AgentControlCategory.OTHER,
                    title = stringResource(R.string.agclio_composer_send_while_running),
                    advanced = false,
                    id = "paseo-turn-behavior",
                    options = listOf(
                        ComposerControlOption(
                            id = "queue",
                            label = stringResource(R.string.composer_delivery_mode_queue),
                            selected = state.paseoTurnBehavior == "queue",
                            onSelect = { callbacks.onSetPaseoTurnBehavior("queue") }
                        ),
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
        } else if (state.isActivelyRunning && effectiveControls?.canSteer == true && effectiveControls.canQueue) {
            add(
                ComposerOptionGroup(
                    category = AgentControlCategory.OTHER,
                    title = stringResource(R.string.agclio_composer_send_while_running),
                    advanced = false,
                    id = "busy-delivery-mode",
                    options = listOf(
                        ComposerControlOption(
                            id = "followUp",
                            label = stringResource(R.string.composer_delivery_mode_queue),
                            selected = state.busyDeliveryMode != "steer",
                            onSelect = { callbacks.onSetBusyDeliveryMode("followUp") }
                        ),
                        ComposerControlOption(
                            id = "steer",
                            label = stringResource(R.string.composer_delivery_mode_steer),
                            selected = state.busyDeliveryMode == "steer",
                            onSelect = { callbacks.onSetBusyDeliveryMode("steer") }
                        )
                    )
                )
            )
        }
        if (isPaseoChat && state.messages.isNotEmpty()) {
            add(ComposerOptionGroup(
                category = AgentControlCategory.OTHER,
                title = stringResource(R.string.paseo_composer_steps),
                id = "paseo-step-visibility",
                advanced = false,
                options = listOf(
                    ComposerControlOption("fold", stringResource(R.string.paseo_composer_fold_steps), foldSteps) {
                        if (!foldSteps) callbacks.onSetPaseoFoldOverride(true)
                    },
                    ComposerControlOption("show", stringResource(R.string.paseo_composer_show_steps), !foldSteps) {
                        if (foldSteps) callbacks.onSetPaseoFoldOverride(false)
                    },
                ),
            ))
        }
    }
    val shortcutActions = callbacks.onRetainBackgroundTurn?.let {
        listOf(stringResource(R.string.chat_background_start) to it)
    }.orEmpty()
    val acpSettings = resolveAcpSessionSettingsTarget(currentConv, activeControls)
    key(currentConv?.toProviderId() ?: primaryAgent?.toProviderId()) {
        ComposerModelCardPopover(
            currentModel = currentModel,
            composerSpan = composerSpan,
            anchor = activeModelAnchor,
            trigger = modelMenuTrigger,
            quotaWindows = sections.quotaWindows.takeIf { state.showModelQuota }.orEmpty(),
            quotaSections = sections.quotaSections.takeIf { state.showModelQuota }.orEmpty(),
            accountBalance = sections.accountBalance.takeIf { state.showModelQuota },
            quotaLoading = state.showModelQuota && source == ComposerControlSource.ROUTED && chatControlQuota?.loading == true,
            quotaError = chatControlQuota?.error.takeIf { state.showModelQuota && source == ComposerControlSource.ROUTED },
            executionModes = executionModes.takeIf { it.size > 1 }.orEmpty(),
            controlGroups = unifiedControlGroups,
            extraActions = shortcutActions,
            retryControlRead = draftControls?.retry?.let { stringResource(R.string.chat_screen_retry) to it },
            onOpenFullPicker = { callbacks.onOpenModelSelector() },
            onOpenAcpSessionSettings = acpSettings?.let { target -> { callbacks.onOpenAcpSessionSettings(target) } },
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
    val surface = viewModel.routedControlSurface(controls)
    val controlGroups = when {
        surface == null -> emptyList()
        provider == null -> liveComposerControlGroups(viewModel, surface, controls.options)
        else -> {
            val nativeSession = state.currentConv?.takeIf { it.id == controls.conversationId }?.sessionId
            projectAcpSessionControlGroups(context, viewModel, controls, provider, nativeSession)
        }
    }
    LaunchedEffect(controls.conversationId, state.showModelQuota) {
        if (state.showModelQuota) viewModel.refreshChatControlQuota()
    }
    return ComposerCardSections(quotaSections = quotaSections, controlGroups = controlGroups)
}

/** The native driver is consulted for a MISS even when there is no Android runtime.
 * Only a real cached response can bypass the selected-provider live request. */
internal suspend fun readSelectedDraftCatalog(
    cached: ai.antigem.data.session.ProviderControlCatalogResponse?,
    readNative: suspend () -> ai.antigem.data.session.ProviderControlCatalogResponse,
): ai.antigem.data.session.ProviderControlCatalogResponse =
    cached?.takeIf { it.source == "atRestCached" } ?: readNative()

private data class DraftQuickPanelPresentation(
    val groups: List<ComposerOptionGroup>,
    val retry: (() -> Unit)? = null,
)

/** One catalog, same composer groups while the native session is being created or asleep. */
@Composable
private fun rememberDraftQuickPanelControls(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    provider: ProviderId?,
    hasNativeOptions: Boolean,
): DraftQuickPanelPresentation? {
    val panelProvider = provider ?: return null
    val backend = viewModel.backendRegistry.rustBackend(panelProvider) ?: return null
    val context = LocalContext.current
    val conversationId by rememberUpdatedState(state.currentConv?.id)
    val currentModel by rememberUpdatedState(state.selectedModelId)
    fun ownerNow() = backend.draftControlOwner(conversationId)
    val owners = remember(viewModel, context, backend, panelProvider) {
        combine(
            viewModel.runtimeSelection,
            AgentPersistentStorage.observeActiveProfile(context),
            viewModel.authPreferences.observeRemoteRequestHeaders(),
            LocalServerManager.rustHostStatus,
            backend.observeScopedRunChanges(),
        ) { _, _, _, _, _ -> ownerNow() }.distinctUntilChanged()
    }
    val observedOwner by owners.collectAsStateWithLifecycle(initialValue = null)
    // Read the same scoped catalog used by the backend owner fence. Runtime rows
    // are never substituted with profile-wide account readiness.
    val authCatalog by ai.antigem.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val owner = ownerNow()
    val nativeSignal: Any? = if ((owner?.runtimeId == null && owner?.host?.scope?.startsWith("dsh-direct:") != true) ||
        ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
        state.rustAuthStatus?.let { listOf(it.profile, it.phase, it.accountLabel, it.email, it.authMode) }
    } else when (panelProvider) {
        ProviderId.CODEX -> listOf(viewModel.codexState.collectAsStateWithLifecycle().value,
            viewModel.codexAccount.collectAsStateWithLifecycle().value)
        ProviderId.CLAUDE -> listOf(viewModel.claudeAccountState.collectAsStateWithLifecycle().value,
            viewModel.claudeAccountStatus.collectAsStateWithLifecycle().value?.auth)
        ProviderId.DSH -> viewModel.dshChatAccountState.collectAsStateWithLifecycle().value.let {
            listOf(it.phase, it.profile?.id, it.profile?.contact)
        }
        ProviderId.AGY -> LocalServerManager.agyHubStatuses.collectAsStateWithLifecycle().value[owner?.runtimeId.orEmpty()]?.let {
            listOf(it.phase, it.accountRevision)
        }
        ProviderId.OPENCODE -> listOf(viewModel.openCodeConnectedProviders.collectAsStateWithLifecycle().value,
            viewModel.openCodeBackend.providerSignIns.collectAsStateWithLifecycle().value.map {
                listOf(it.integrationId, it.active, it.completed)
            })
        else -> null
    }
    val latestNativeSignal by rememberUpdatedState(nativeSignal)
    var acceptedNativeSignal by remember(owner?.host?.scope, owner?.runtimeId, owner?.conversationId) {
        mutableStateOf(nativeSignal)
    }
    // Collecting the store causes a re-read of the owner when a genuine runtime
    // auth receipt changes; global quota-only rows must not relaunch this effect.
    val observedAuthOwner = remember(authCatalog, owner) { ownerNow() }
    var catalog by remember(owner, nativeSignal) { mutableStateOf<ProviderControlCatalog?>(null) }
    var painting by remember(backend) {
        mutableStateOf<Pair<RustAgentChatBackend.DraftControlOwner, ProviderControlCatalog>?>(null)
    }
    var resolving by remember(owner, nativeSignal) { mutableStateOf(true) }
    var failure by remember(owner, nativeSignal) { mutableStateOf<String?>(null) }
    var retry by remember(owner, nativeSignal) { mutableStateOf(0) }
    LaunchedEffect(owner, observedOwner, observedAuthOwner, nativeSignal, state.paseoConnected, retry) {
        owner ?: return@LaunchedEffect
        fun current() = ownerNow() == owner && latestNativeSignal == nativeSignal
        if (!current()) return@LaunchedEffect
        resolving = true
        failure = null
        try {
            val localNative = owner.runtimeId != null && panelProvider != ProviderId.ACP &&
                panelProvider != ProviderId.PASEO && !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
            var authVerified = !localNative
            if (localNative) {
                check(viewModel.prepareVisibleNativeAgent(backend.kind,
                    viewModel.chatSessionKeyFor(state.currentConv), checkNotNull(owner.runtimeId), checkOnly = true)) {
                    "Selected native provider scope changed"
                }
                if (LocalServerManager.rustHostConnection().generation != null) {
                    val auth = ai.antigem.data.session.RustBridgeControlStore.readScopedAuthStatus(panelProvider,
                        checkNotNull(owner.runtimeId), owner.profile, probe = true, mayPublish = ::current)
                    if (!current()) return@LaunchedEffect
                    // No old account cache may seed a new native read after the
                    // selected owner's genuine account probe failed.
                    auth.getOrThrow()
                    authVerified = true
                }
            }
            val cached = if (retry == 0 && nativeSignal == acceptedNativeSignal &&
                (authVerified || LocalServerManager.rustHostConnection().generation == null)) {
                backend.readProviderControls(conversationId = owner.conversationId, runtimeId = owner.runtimeId,
                    cwd = owner.cwd, allowWake = false, cacheOnly = true).getOrNull()
            } else null
            if (!current()) return@LaunchedEffect
            when (panelProvider) {
                ProviderId.ACP, ProviderId.PASEO -> {
                    if (cached?.source == "atRestCached") {
                        catalog = cached.catalog
                        return@LaunchedEffect
                    }
                    check(panelProvider == ProviderId.ACP || state.paseoConnected) { "Native provider is not connected" }
                    val negotiated = backend.previewDraftControls(owner).getOrThrow()
                    if (current()) {
                        catalog = negotiated
                        acceptedNativeSignal = nativeSignal
                    }
                }
                else -> {
                    val reply = readSelectedDraftCatalog(cached) {
                        if (localNative) {
                            check(viewModel.prepareVisibleNativeAgent(backend.kind,
                                viewModel.chatSessionKeyFor(state.currentConv), checkNotNull(owner.runtimeId))) {
                                "Selected native provider scope changed"
                            }
                            check(current()) { "Selected native provider scope changed" }
                        }
                        // Only this selected provider may wake; a remote draft
                        // legitimately has no Android runtime ID.
                        backend.readProviderControls(owner.conversationId, owner.runtimeId,
                            cwd = owner.cwd, allowWake = true).getOrThrow()
                    }
                    if (!current()) return@LaunchedEffect
                    if (reply.source == "native" || (reply.source == "atRestCached" && (authVerified || !localNative))) {
                        catalog = reply.catalog
                        failure = reply.catalogError
                        if (reply.source == "native" || failure == null) acceptedNativeSignal = nativeSignal
                    } else error(reply.catalogError ?: "Native control catalog unavailable")
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (current()) failure = error.message ?: "Native control catalog unavailable"
        } finally {
            resolving = false
        }
    }
    val selection by backend.draftControlSelection.collectAsStateWithLifecycle()
    SideEffect {
        if (owner != null && catalog != null) painting = owner to checkNotNull(catalog)
        else if (hasNativeOptions) painting = null
    }
    val handoff = painting?.takeIf { owner == null && !hasNativeOptions &&
        backend.isDraftControlPromotion(it.first, state.currentConv?.id) }
    val target = owner ?: handoff?.first ?: return null
    val status = if (owner == null) null else if (resolving) stringResource(R.string.main_ui_loading_models) else failure
    val statusGroups = status?.let {
        listOf(ComposerOptionGroup(AgentControlCategory.OTHER, it,
            emptyList(), advanced = false, id = "rust-controls-status", type = ai.antigem.data.agent.AgentControlType.READ_ONLY))
    }.orEmpty()
    val retryAction: (() -> Unit)? = if (failure != null && !resolving) ({ retry++ }) else null
    val currentCatalog = catalog ?: handoff?.second ?: return DraftQuickPanelPresentation(statusGroups, retryAction)
    val staged = selection?.takeIf { it.owner == target }?.choices.orEmpty()
    fun visibleModel(): String = currentModel.ifBlank {
        backend.selectedModelId.value.ifBlank { state.currentConv?.modelId.orEmpty() }
    }.ifBlank {
        if (panelProvider == ProviderId.DSH) {
            val default = currentCatalog.configOptions.firstOrNull { it.id == "model" }?.value
            (default as? kotlinx.serialization.json.JsonPrimitive)?.let {
                if (it.isString) it.content else ""
            }.orEmpty()
        } else ""
    }
    val model = visibleModel()
    val native = backend.draftCatalogOptions(target, currentCatalog, model)
    val options = native.map { option ->
        val current = option.toAgentControl()
        val desired = staged[option.id]?.takeIf {
            if (it.modelControl) it.id == model else !it.modelScoped || it.modelId == model
        }
        current.copy(selectedId = desired?.id?.takeIf { id -> current.choices.any { it.id == id } } ?: current.selectedId)
    }
    val byId = native.associateBy { it.id }
    val nativeConversation = state.currentConv?.id
    val acpKey = target.conversationId.takeIf { panelProvider == ProviderId.ACP }
    val groups = projectComposerControlGroups(options, {
        if (panelProvider == ProviderId.ACP) acpControlText(context, it) else AgentControlText.localize(context, it)
    }, acpSessionKey = acpKey) { control, choice ->
        if (ownerNow() == target && model == visibleModel() && latestNativeSignal == nativeSignal) {
            byId[control.id]?.let { backend.stageDraftControl(target, it, choice, model) }
        } else if (nativeConversation != null && backend.isDraftControlPromotion(target, nativeConversation)) {
            // Resolve this tap against the real current native control binding, never a stale receipt.
            backend.selectPromotedDraftControl(target, nativeConversation, control.id, choice)
        }
    }
    return DraftQuickPanelPresentation(groups + statusGroups, retryAction)
}

@Composable
private fun nativeComposerSections(
    viewModel: ChatViewModel,
    backend: AgentChatOptionsBackend,
    conversationId: String?,
    currentModel: AiModel,
    selectedModelId: String,
    showQuota: Boolean,
    includeControlGroups: Boolean = true,
): ComposerCardSections {
    LaunchedEffect(backend, conversationId, selectedModelId, showQuota) {
        if (!showQuota) return@LaunchedEffect
        while (isActive) {
            viewModel.refreshNativeComposerQuota(backend, conversationId, selectedModelId)
            delay(30_000L)
        }
    }
    return key(backend, conversationId) {
        val windows = if (showQuota) {
            val quotaFlow = remember(viewModel, backend, currentModel) { viewModel.observeNativeComposerQuota(backend, currentModel) }
            quotaFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        } else emptyList()
        val accountBalance = if (showQuota) {
            val balanceFlow = remember(viewModel, backend) { viewModel.observeNativeComposerBalance(backend) }
            balanceFlow.collectAsStateWithLifecycle(initialValue = null).value
        } else null
        val controlGroups = if (includeControlGroups) {
            val modelIdFlow = remember { MutableStateFlow(selectedModelId) }
            SideEffect { if (modelIdFlow.value != selectedModelId) modelIdFlow.value = selectedModelId }
            val optionsFlow = remember { modelIdFlow.flatMapLatest { id -> backend.observeChatOptions(id) } }
            val options by optionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
            val surface = viewModel.nativeControlSurface(backend, conversationId, selectedModelId)
            if (surface != null) liveComposerControlGroups(viewModel, surface, options) else emptyList()
        } else emptyList()
        ComposerCardSections(quotaWindows = windows, accountBalance = accountBalance, controlGroups = controlGroups)
    }
}
