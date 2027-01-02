@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class
)

package com.agclio.ui.chat


import com.agclio.theme.DsPopupTriggerState
import com.agclio.core.resources.R
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.session.ProviderControlCatalog
import com.agclio.data.session.ProviderId
import com.agclio.data.session.toAgentControl
import com.agclio.data.session.explicitlyUnsupportedControlIds
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.toProviderId
import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentQuotaStatus
import com.agclio.ui.components.AgentControlText
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ModelFamily
import com.agclio.domain.model.QuotaWindowUi
import com.agclio.ui.components.ChatToastType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    quickAnchorState: State<IntRect?>,
    quickDrag: QuickModelDragState,
    onFinishQuickModel: (QuickModelEntry?) -> Unit,
    modelMenuTrigger: DsPopupTriggerState,
) {
    if (!quickModelOpen || composerWidthPx <= 0 || state.isReadOnlyChat) return
    val quickAnchor = quickAnchorState.value ?: return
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
    hasBackendControls -> if (activeControls?.connection == AgentConnection.READY ||
        activeControls?.options?.any { it.isChatControl } == true) {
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
    composerSpanState: State<IntRange>,
    activeModelAnchorState: State<IntRect?>,
    modelMenuTrigger: DsPopupTriggerState,
    activeControls: AgentChatControls?,
    unifiedControls: AgentChatControls?,
    hasBackendControls: Boolean,
    isUploadingAttachment: Boolean,
) {
    val provider = state.currentConv?.toProviderId() ?: state.draftAgent.toProviderId()
    val backend = viewModel.backendRegistry.rustBackend(provider)
    // Keep the same owner-scoped presentation mounted before the first popup
    // and during draft-to-native promotion; its cached reads do not wake a CLI.
    val composerSpan = if (state.isModelPopoverOpen && !state.isReadOnlyChat) composerSpanState.value else IntRange.EMPTY
    val panelRequested = state.isModelPopoverOpen && !state.isReadOnlyChat && !composerSpan.isEmpty()
    val activeModelAnchor = if (panelRequested) activeModelAnchorState.value else null
    val panelOpen = panelRequested && activeModelAnchor != null
    val panel = rememberComposerPanel(viewModel, state, backend) {
        if (state.isReadOnlyChat) null
        else readComposerPanel(viewModel, state, activeControls, unifiedControls, hasBackendControls, provider, panelOpen)
    }
    if (!panelOpen || panel == null) return
    val anchor = activeModelAnchor ?: return
    // Keep model-variant changes inside the same selector animation.
    key(provider) {
        ComposerModelCardPopover(
            currentModel = panel.model,
            composerSpan = composerSpan,
            anchor = anchor,
            trigger = modelMenuTrigger,
            quotaSections = panel.quotas,
            accountBalance = panel.balance,
            balanceDeadline = panel.balanceDeadline,
            controlGroups = panel.groups,
            onOpenFullPicker = { callbacks.onOpenModelSelector() },
            onDismiss = { callbacks.onSetModelPopoverOpen(false) },
        )
    }
}

@Composable
private fun readComposerPanel(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    activeControls: AgentChatControls?,
    unifiedControls: AgentChatControls?,
    hasBackendControls: Boolean,
    provider: ProviderId,
    panelOpen: Boolean,
): ComposerPanelSnapshot {
    val context = LocalContext.current
    val currentConv = state.currentConv
    val draftAgent = state.draftAgent
    val selectedModelId = state.selectedModelId
    val currentModel = state.currentModel
    val primaryAgent = currentConv?.agent ?: draftAgent
    // Quota observations are not needed while this high-frequency popup is closed.
    val observeQuota = state.showModelQuota && panelOpen
    val chatControlQuota = if (observeQuota) {
        val flow = remember(viewModel, currentConv?.id, primaryAgent) {
            viewModel.observeChatControlQuota(currentConv?.id, primaryAgent)
        }
        flow.collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val isAgyAcp = currentConv?.acpProvider == "agy" ||
        (currentConv == null && primaryAgent == AgentKind.AGY &&
            !com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
            com.agclio.data.agent.acp.AcpPreferences.get(context).selection(AgentKind.AGY) == "acp")
    val nativeOptionsBackend = viewModel.nativeChatOptionsBackend(currentConv, draftAgent)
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
        ComposerControlSource.UNAVAILABLE -> ComposerCardSections(
            quotaSections = if (isAgyAcp) chatControlQuota?.groupQuotaSections(System.currentTimeMillis()).orEmpty()
                else emptyList(),
        )
        ComposerControlSource.AGY_ACP_DRAFT -> ComposerCardSections(
            quotaSections = chatControlQuota?.groupQuotaSections(System.currentTimeMillis()).orEmpty(),
        )
        ComposerControlSource.ROUTED -> {
            val controls = checkNotNull(effectiveControls)
            if (nativeOptionsBackend != null) {
                // Native facade may supply quota details, never a second live control surface.
                val routedGroups = viewModel.routedControlSurface(controls)
                    ?.let { liveComposerControlGroups(viewModel, it, controls.options) }.orEmpty()
                nativeComposerSections(viewModel, nativeOptionsBackend, currentConv?.id, currentModel,
                    selectedModelId, observeQuota, includeControlGroups = false)
                    .copy(controlGroups = routedGroups)
            } else routedComposerSections(viewModel, state, controls, chatControlQuota, observeQuota)
        }
        ComposerControlSource.NATIVE_OPTIONS -> nativeComposerSections(
            viewModel, checkNotNull(nativeOptionsBackend), currentConv?.id, currentModel, selectedModelId, observeQuota,
        )
    }
    val draftControls = rememberDraftQuickPanelControls(viewModel, currentConv, selectedModelId, state.rustAuthStatus,
        provider, sections.controlGroups.isNotEmpty(), nativeGroups = sections.controlGroups, allowNativeRead = panelOpen)

    val all = if (draftControls?.promoted == true) sections.controlGroups + draftControls.groups
        else draftControls?.groups ?: sections.controlGroups
    fun quick(groups: List<ComposerOptionGroup>) = projectQuickComposerControlGroups(
        if (provider == ProviderId.CODEX) groups.withoutPersistentEffort() else groups)
    val pendingEffort = draftControls?.pendingChoices?.get("effort")
    val persistent = provider == ProviderId.CODEX && (
        pendingEffort?.let { it == "persistent" } ?: (sections.controlGroups.takeIf {
            draftControls?.promoted == true && it.any { group -> group.id == "effort" }
        } ?: all).any { group ->
            group.persistentChoice()?.let { it.selected || it.prepared || group.options.size == 1 } == true
        })
    val groups = if (draftControls?.promoted == true) {
        // Both projections represent the same verified native promotion. Keep the
        // draft's interactive rebind for missing rows; live callbacks win as they arrive.
        mergeComposerSlots(quick(draftControls.groups), quick(sections.controlGroups), persistent = false,
            pendingChoices = draftControls.pendingChoices)
    } else quick(all)
    val visibleGroups = if (pendingEffort == "persistent") groups.filterNot { it.id == "effort" } else groups
    val quotas = sections.quotaSections.ifEmpty {
        if (sections.quotaWindows.isEmpty()) emptyList() else listOf("" to sections.quotaWindows)
    }
    val status = chatControlQuota.takeIf { isAgyAcp || nativeOptionsBackend == null && source == ComposerControlSource.ROUTED }
    val windows = remember(quotas, status?.observedAtMs, status?.nativeBuckets) {
        panelQuotas(quotas, status, System.currentTimeMillis())
    }
    return ComposerPanelSnapshot(
        model = currentModel,
        groups = visibleGroups,
        quotas = windows.takeIf { state.showModelQuota }.orEmpty(),
        balance = sections.accountBalance.takeIf { state.showModelQuota },
        balanceDeadline = sections.accountBalance?.observedAtMs?.takeIf { it in 1..System.currentTimeMillis() }
            ?.let { it + AgentQuotaStatus.NATIVE_FRESHNESS_MS } ?: 0L,
        persistent = persistent,
        retiredControlIds = if (rustSession) currentConv?.let {
            viewModel.backendRegistry.rustBackendFor(it)?.confirmedUnsupportedControls(it.id)
        }.orEmpty() else draftControls?.retiredControlIds.orEmpty(),
    )
}

/** One immutable presentation of the existing model card; native state remains in its backend. */
private data class ComposerCardSections(
    val quotaWindows: List<QuotaWindowUi> = emptyList(),
    val quotaSections: List<Pair<String, List<QuotaWindowUi>>> = emptyList(),
    val accountBalance: ComposerBalanceUi? = null,
    val controlGroups: List<ComposerOptionGroup> = emptyList(),
)

private fun AgentQuotaStatus.groupQuotaSections(now: Long): List<Pair<String, List<QuotaWindowUi>>> =
    displayGroups(now).map { group -> group.label to group.windows.map { window ->
        QuotaWindowUi(window.label, window.remaining, window.resetIso, oneDecimal = true,
            accountDeltaUsedPercent = window.accountDeltaUsedPercent, observedAtMs = window.observedAtMs)
    } }

@Composable
private fun routedComposerSections(
    viewModel: ChatViewModel,
    state: ChatComposerUiState,
    controls: AgentChatControls,
    chatControlQuota: AgentQuotaStatus?,
    observeQuota: Boolean,
): ComposerCardSections {
    val quotaSections = if (!observeQuota || chatControlQuota == null) emptyList() else {
        val observed = chatControlQuota.observedAtMs
        var quotaNow by remember(observed) { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(observed) {
            if (observed == null || chatControlQuota.nativeBuckets.isEmpty()) return@LaunchedEffect
            quotaNow = System.currentTimeMillis()
            while (quotaNow - observed <= AgentQuotaStatus.NATIVE_FRESHNESS_MS) {
                delay(1000)
                quotaNow = System.currentTimeMillis()
            }
        }
        chatControlQuota.groupQuotaSections(quotaNow)
    }
    val context = LocalContext.current
    val provider = state.currentConv?.acpProvider
    val surface = viewModel.routedControlSurface(controls)
    val controlGroups = when {
        surface == null -> emptyList()
        provider == null -> liveComposerControlGroups(viewModel, surface, controls.options)
        else -> {
            val nativeSession = state.currentConv?.takeIf { it.id == controls.conversationId }?.sessionId
            projectAcpSessionControlGroups(context, viewModel, controls, provider, nativeSession)
        }
    }
    LaunchedEffect(controls.conversationId, observeQuota) {
        if (observeQuota) viewModel.refreshChatControlQuota()
    }
    return ComposerCardSections(quotaSections = quotaSections, controlGroups = controlGroups)
}

/** Cache-only prefetch never negotiates a missing native capability. */
internal enum class DraftCatalogRead { CACHED, DEFER, NATIVE }
internal fun draftCatalogRead(source: String?, panelOpen: Boolean): DraftCatalogRead = when {
    source == "atRestCached" -> DraftCatalogRead.CACHED
    panelOpen -> DraftCatalogRead.NATIVE
    else -> DraftCatalogRead.DEFER
}

internal data class DraftQuickPanelPresentation(
    val groups: List<ComposerOptionGroup>,
    val retry: (() -> Unit)? = null,
    val loading: Boolean = false,
    val promoted: Boolean = false,
    val pendingChoices: Map<String, String> = emptyMap(),
    val retiredControlIds: Set<String> = emptySet(),
)

/** One catalog, same composer groups while the native session is being created or asleep. */
@Composable
internal fun rememberDraftQuickPanelControls(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    selectedModelId: String,
    rustAuthStatus: com.agclio.data.session.ProviderAuthStatus?,
    provider: ProviderId?,
    hasNativeOptions: Boolean,
    nativeGroups: List<ComposerOptionGroup>? = null,
    allowNativeRead: Boolean = true,
): DraftQuickPanelPresentation? {
    val panelProvider = provider ?: return null
    val backend = viewModel.backendRegistry.rustBackend(panelProvider) ?: return null
    val context = LocalContext.current
    val conversationId by rememberUpdatedState(currentConv?.id)
    val currentModel by rememberUpdatedState(selectedModelId)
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
    val authCatalog by com.agclio.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val owner = ownerNow()
    val nativeSignal: Any? = if ((owner?.runtimeId == null && owner?.host?.scope?.startsWith("dsh-direct:") != true) ||
        com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) {
        rustAuthStatus?.let { listOf(it.profile, it.phase, it.accountLabel, it.email, it.authMode) }
    } else when (panelProvider) {
        ProviderId.CODEX -> listOf(viewModel.codexState.collectAsStateWithLifecycle().value,
            viewModel.codexAccount.collectAsStateWithLifecycle().value)
        ProviderId.CLAUDE -> listOf(viewModel.claudeAccountState.collectAsStateWithLifecycle().value,
            viewModel.claudeAccountStatus.collectAsStateWithLifecycle().value?.auth)
        ProviderId.DSH -> viewModel.dshChatAccountState.collectAsStateWithLifecycle().value.let {
            listOf(it.phase, it.profile?.id, it.profile?.contact)
        }
        ProviderId.AGY -> LocalServerManager.agyHubStatuses.collectAsStateWithLifecycle().value[owner?.runtimeId.orEmpty()]?.let {
            listOf(it.phase, it.generation, it.accountRevision)
        }
        ProviderId.OPENCODE -> listOf(viewModel.openCodeConnectedProviders.collectAsStateWithLifecycle().value,
            viewModel.openCodeBackend.providerSignIns.collectAsStateWithLifecycle().value.map {
                listOf(it.integrationId, it.active, it.completed)
            })
        else -> null
    }
    val latestNativeSignal by rememberUpdatedState(nativeSignal)
    // Collecting the store causes a re-read of the owner when a genuine runtime
    // auth receipt changes; global quota-only rows must not relaunch this effect.
    val observedAuthOwner = remember(authCatalog, owner) { ownerNow() }
    // Connection and quota observations are not catalog identity. Keep the last verified
    // directory throughout ordinary CLI sleep/wake and native auth refreshes.
    var catalog by remember(owner) { mutableStateOf<ProviderControlCatalog?>(null) }
    var painting by remember(backend) {
        mutableStateOf<Pair<RustAgentChatBackend.DraftControlOwner, ProviderControlCatalog>?>(null)
    }
    var resolving by remember(owner) { mutableStateOf(true) }
    var failure by remember(owner) { mutableStateOf<String?>(null) }
    var retry by remember(owner) { mutableStateOf(0) }
    val readIdentity = listOf(owner, observedOwner, observedAuthOwner, nativeSignal, retry)
    var resolvedIdentity by remember(owner) { mutableStateOf<List<Any?>?>(null) }
    var liveValidatedIdentity by remember(owner) { mutableStateOf<List<Any?>?>(null) }
    LaunchedEffect(readIdentity, allowNativeRead) {
        owner ?: return@LaunchedEffect
        fun current() = ownerNow() == owner && latestNativeSignal == nativeSignal
        val canRevalidateLiveAgy = allowNativeRead && panelProvider == ProviderId.AGY &&
            liveValidatedIdentity != readIdentity &&
            (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() ||
                LocalServerManager.currentAgyHubRpcBinding(owner.runtimeId) != null)
        if (!current() || (resolvedIdentity == readIdentity && catalog != null && !canRevalidateLiveAgy)) return@LaunchedEffect
        // Do not show a loading strip or erase choices on a background observation.
        resolving = catalog == null
        failure = null
        try {
            val localNative = owner.runtimeId != null && panelProvider != ProviderId.ACP &&
                !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
            // Android publishes native readiness/auth after its enabled CLI
            // launch. A passive model panel must never wake or restart it.
            val cached = if (retry == 0 && resolvedIdentity != readIdentity) {
                backend.readProviderControls(conversationId = owner.conversationId, runtimeId = owner.runtimeId,
                    cwd = owner.cwd, allowWake = false, cacheOnly = true).getOrNull()
            } else null
            if (!current()) return@LaunchedEffect
            when (draftCatalogRead(cached?.source, allowNativeRead)) {
                DraftCatalogRead.CACHED -> {
                    val receipt = checkNotNull(cached)
                    catalog = receipt.catalog
                    failure = receipt.catalogError
                    resolvedIdentity = readIdentity
                    resolving = false
                    if (!canRevalidateLiveAgy) return@LaunchedEffect
                }
                // Closed/sleeping owners never trigger native negotiation or a prepare.
                DraftCatalogRead.DEFER -> if (resolvedIdentity != readIdentity) {
                    if (localNative && cached?.source == "atRestMiss") {
                        val live = backend.readProviderControls(owner.conversationId, owner.runtimeId,
                            cwd = owner.cwd, allowWake = false, refresh = true).getOrNull()
                        if (current() && live?.source in setOf("native", "atRestCached")) {
                            catalog = live?.catalog
                            failure = live?.catalogError
                            resolvedIdentity = readIdentity
                        }
                    }
                    return@LaunchedEffect
                }
                DraftCatalogRead.NATIVE -> Unit
            }
            if (canRevalidateLiveAgy && resolvedIdentity == readIdentity && catalog != null) {
                val live = backend.readProviderControls(owner.conversationId, owner.runtimeId,
                    cwd = owner.cwd, allowWake = false, refresh = true).getOrNull()
                if (current() && live != null && live.source == "native") {
                    catalog = live.catalog
                    failure = live.catalogError
                    liveValidatedIdentity = readIdentity
                }
                return@LaunchedEffect
            }
            if (localNative) {
                check(viewModel.prepareVisibleNativeAgent(backend.kind,
                    viewModel.chatSessionKeyFor(currentConv), checkNotNull(owner.runtimeId), checkOnly = true)) {
                    "Selected native provider scope changed"
                }
            }
            if (!current()) return@LaunchedEffect
            when (panelProvider) {
                ProviderId.ACP -> {
                    val negotiated = backend.previewDraftControls(owner).getOrThrow()
                    if (current()) {
                        catalog = negotiated
                        resolvedIdentity = readIdentity
                    }
                }
                else -> {
                    val reply = backend.readProviderControls(owner.conversationId, owner.runtimeId,
                        cwd = owner.cwd, allowWake = !localNative).getOrThrow()
                    if (!current()) return@LaunchedEffect
                    if (reply.source == "native" || reply.source == "atRestCached") {
                        catalog = reply.catalog
                        failure = reply.catalogError
                        resolvedIdentity = readIdentity
                        if (reply.source == "native") liveValidatedIdentity = readIdentity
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
    val handoff = painting?.takeIf { owner == null && (!hasNativeOptions || nativeGroups != null) &&
        backend.isDraftControlPromotion(it.first, currentConv?.id) }
    SideEffect {
        if (owner != null && catalog != null) painting = owner to checkNotNull(catalog)
        else if (owner == null && handoff == null) painting = null
    }
    val target = owner ?: handoff?.first ?: return null
    val retryAction: (() -> Unit)? = if (catalog == null && failure != null && !resolving) ({ retry++ }) else null
    val currentCatalog = catalog ?: handoff?.second ?: return DraftQuickPanelPresentation(emptyList(), retryAction, loading = resolving)
    val staged = (if (handoff == null) selection?.takeIf { it.owner == target }
        else currentConv?.id?.let { backend.promotedDraftSelection(target, it) })
        ?.choices.orEmpty()
    fun visibleModel(): String = staged.values.firstOrNull { it.modelControl }?.id ?: backend.selectedModelId.value.ifBlank {
        currentConv?.modelId.orEmpty().ifBlank { currentModel }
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
        current.copy(selectedId = desired?.id?.takeIf { id -> current.choices.any { it.id == id } }
            ?: current.selectedId.takeIf { handoff == null })
    }
    val byId = native.associateBy { it.id }
    val nativeConversation = currentConv?.id
    val acpKey = target.conversationId.takeIf { panelProvider == ProviderId.ACP }
    val groups = projectComposerControlGroups(options, {
        if (panelProvider == ProviderId.ACP) acpControlText(context, it) else AgentControlText.localize(context, it)
    }, acpSessionKey = acpKey) { control, choice ->
        if (ownerNow() == target && model == visibleModel()) {
            byId[control.id]?.let { backend.stageDraftControl(target, it, choice, model) }
        } else if (nativeConversation != null && backend.isDraftControlPromotion(target, nativeConversation)) {
            // Resolve this tap against the real current native control binding, never a stale receipt.
            backend.selectPromotedDraftControl(target, nativeConversation, control.id, choice)
        }
    }
    val pendingChoices = if (handoff == null) emptyMap() else staged.mapValues { it.value.id }
    if (handoff != null && nativeGroups != null && composerHandoffComplete(
            projectQuickComposerControlGroups(groups), projectQuickComposerControlGroups(nativeGroups), pendingChoices)) {
        SideEffect { if (painting == handoff) painting = null }
    }
    return DraftQuickPanelPresentation(groups, retryAction, promoted = handoff != null, pendingChoices = pendingChoices,
        retiredControlIds = currentCatalog.explicitlyUnsupportedControlIds(model))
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
        if (showQuota) viewModel.refreshNativeComposerQuota(backend, conversationId, selectedModelId)
    }
    return key(backend, conversationId) {
        val windows = if (showQuota) key(currentModel.id) {
            val quotaFlow = remember(viewModel, backend, currentModel) { viewModel.observeNativeComposerQuota(backend, currentModel) }
            quotaFlow.collectAsStateWithLifecycle(initialValue = emptyList()).value
        } else emptyList()
        val accountBalance = if (showQuota) {
            val balanceFlow = remember(viewModel, backend) { viewModel.observeNativeComposerBalance(backend) }
            balanceFlow.collectAsStateWithLifecycle(initialValue = null).value
        } else null
        val controlGroups = if (includeControlGroups) key(selectedModelId) {
            val optionsFlow = remember { backend.observeChatOptions(selectedModelId) }
            val options by optionsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
            val surface = viewModel.nativeControlSurface(backend, conversationId, selectedModelId)
            if (surface != null) liveComposerControlGroups(viewModel, surface, options) else emptyList()
        } else emptyList()
        ComposerCardSections(quotaWindows = windows, accountBalance = accountBalance, controlGroups = controlGroups)
    }
}
