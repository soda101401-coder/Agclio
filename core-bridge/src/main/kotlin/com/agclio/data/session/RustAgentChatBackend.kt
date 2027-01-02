package com.agclio.data.session

import com.agclio.data.agent.AgentChatBackend
import com.agclio.data.agent.AgentChatControlBackend
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlType
import com.agclio.data.agent.AgentControlRequest
import com.agclio.data.agent.AgentControlBinding
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentMessageDeliveryBackend
import com.agclio.data.agent.ChatSessionStore
import com.agclio.data.agent.updateFocusedConversation
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatAttachment
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.FirstPromptHandoff
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.SessionUsageSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified thin Kotlin [AgentChatBackend] + [AgentChatControlBackend] + [AgentMessageDeliveryBackend]
 * delegating all session execution, state projection, controls, approvals, and streaming to Rust
 * `session-runtime-v2` via [AgclioSessionClient].
 */
class RustAgentChatBackend(
    val provider: ProviderId,
    internal val client: AgclioSessionClient,
    internal val store: ChatSessionStore = ChatSessionStore(),
    private val profileProvider: () -> String = { "default" },
    internal val extraHeadersProvider: () -> Map<String, String> = { emptyMap() },
    parentScope: CoroutineScope? = null,
    private val connectionIdentity: () -> Pair<String, String?> = { "" to null },
    private val prepareDirectDsh: (suspend (String?) -> String?)? = null,
    private val selectedRuntimeIntent: () -> String? = { null },
    private val prepareChatHost: (suspend () -> Unit)? = null,
    private val attachmentContext: android.content.Context? = null,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AgentChatBackend, AgentChatControlBackend, AgentMessageDeliveryBackend {

    internal val scope = CoroutineScope(
        (parentScope?.coroutineContext ?: Dispatchers.IO) + SupervisorJob(parentScope?.coroutineContext?.get(Job))
    )

    internal val policy: RustProviderSessionPolicy = RustProviderSessionPolicy.forProvider(provider)
    override val kind: AgentKind = provider.toAgentKind()
    internal val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    override val messages: StateFlow<List<ChatMessage>> = store.messages.asStateFlow()
    override val conversationError: StateFlow<String?> = store.conversationError.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow("")
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    private val focusedRunLive = MutableStateFlow(false)
    override val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    private val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    override val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()

    private val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<ApprovalItem>>(emptyList())
    val pendingApprovals: StateFlow<List<ApprovalItem>> = _pendingApprovals.asStateFlow()
    // Full interaction surface; pendingApprovals keeps its existing blocking-only semantics.
    private val _pendingRequests = MutableStateFlow<List<ApprovalItem>>(emptyList())
    val pendingRequests: StateFlow<List<ApprovalItem>> = _pendingRequests.asStateFlow()

    private val _configOptions = MutableStateFlow<List<ConfigOption>>(emptyList())
    val configOptions: StateFlow<List<ConfigOption>> = _configOptions.asStateFlow()

    private val _planModeActive = MutableStateFlow(false)
    val planModeActive: StateFlow<Boolean> = _planModeActive.asStateFlow()
    private data class ControlCatalogObservation(val route:Route,val key:SessionKey?,val authority:CatalogAuthority,val basis:CatalogSignature,val catalog:ProviderControlCatalogResponse)
    private var controlCatalogObservation: ControlCatalogObservation? = null
    @Volatile private var controlCatalogAttempt: Any? = null
    private data class CatalogAuthority(val owner:Focus,val epoch:Long,val runtime:String?,val cwd:String?,val nativeOwners:List<JsonElement?>,val model:JsonElement?)
    private fun catalogAuthority(snap:SessionSnapshot,owner:Focus):CatalogAuthority{
        val ext=snap.nativeExt as? JsonObject
        val model=(if(policy.useNativeExtSelectedModel)dshNativeSelectedModel(snap.canonicalMeta.providerPresentation?.dshControls)?.let(::JsonPrimitive) else null)
            ?:snap.configOptions.firstOrNull{it.id=="model"||it.category=="model"}?.value?:ext?.get("modelId")
        return CatalogAuthority(owner,snap.bridgeEpoch,snap.canonicalMeta.runtimeId,snap.canonicalMeta.cwd,
            listOf("codexOwner","claudeOwner","agyHub","openCodeOwner","opencodeOwner","dshOwner","executionId","provider").map{ext?.get(it)},model)
    }
    private data class CatalogSignature(val authority:CatalogAuthority,val options:List<ConfigOption>,val nativeSelection:List<Any?>)
    private var catalogRefreshSignature: CatalogSignature? = null
    private var catalogRefreshJob: Job? = null
    private fun catalogSignature(snap:SessionSnapshot,owner:Focus):CatalogSignature {
        val ext=snap.nativeExt as? JsonObject
        fun field(key:String)=ext?.get(key)
        fun nested(key:String,member:String)=(field(key) as? JsonObject)?.get(member)
        val canonicalDsh = snap.canonicalMeta.providerPresentation?.dshControls
        val selection = if (snap.key.provider == ProviderId.DSH && canonicalDsh != null) listOf(canonicalDsh)
            else listOf(field("modelSelection"),nested("permissions","currentValue"),field("agentPreset"),field("agentPresetSelectable"),nested("plan","active"))
        return CatalogSignature(catalogAuthority(snap,owner),snap.configOptions,selection)
    }
    private fun clearBoundControlCatalog() {
        controlCatalogAttempt = null
        catalogRefreshJob?.cancel()
        catalogRefreshJob = null
        catalogRefreshSignature = null
        controlCatalogObservation = null
    }

    private fun refreshBoundControlCatalog(snap: SessionSnapshot, force:Boolean=false, prepared:CatalogSignature?=null) {
        val owner=focus?.takeIf{isCurrentFocus(it)&&it.key==snap.key}?:return
        if(isDraft(snap.key.conversationId))return
        if (snap.ownsAcpSessionControls()) {
            clearBoundControlCatalog()
            return
        }
        val signature=prepared?.takeIf { it.authority.owner == owner } ?: catalogSignature(snap,owner)
        if(!force&&catalogRefreshSignature==signature)return
        if(controlCatalogObservation?.authority!=signature.authority){
            controlCatalogObservation=null
        }
        catalogRefreshJob?.cancel()
        catalogRefreshSignature=signature
        catalogRefreshJob=scope.launch {
            // Paint the exact saved session/catalog first. Cache-only never wakes
            // a CLI, and reaching the next live read cannot erase that receipt.
            if (controlCatalogObservation == null) {
                readProviderControls(snap.key.conversationId,cwd=snap.canonicalMeta.cwd,
                    allowWake=false,cacheOnly=true)
                if(!isCurrentFocus(owner)||catalogRefreshSignature!=signature)return@launch
            }
            for(attempt in 0..2){
                if(!isCurrentFocus(owner)||catalogRefreshSignature!=signature)return@launch
                val reply=readProviderControls(snap.key.conversationId,cwd=snap.canonicalMeta.cwd,allowWake=false,
                    refresh=true)
                if(!isCurrentFocus(owner)||catalogRefreshSignature!=signature)return@launch
                if (reply.getOrNull()?.let { it.source == "native" ||
                    (it.source in setOf("atRestCached","sessionCached") && it.catalogError == null) } == true) return@launch
                // A verified scoped catalog with usable choices already renders
                // controls. Do not re-probe it three times on a sleeping CLI;
                // real connection/native owner/control changes refresh it.
                // Preserve bounded retry on a genuine cold miss, not on an
                // already displayed receipt.
                if (reply.getOrNull()?.catalog?.configOptions.orEmpty().any { it.id == "model" && it.choices.isNotEmpty() } ||
                    controlCatalogObservation?.takeIf { it.authority == signature.authority }?.catalog?.catalog?.configOptions.orEmpty()
                        .any { it.id == "model" && it.choices.isNotEmpty() }) return@launch
                if(attempt<2)delay(1_000L*(attempt+1))
            }
        }
    }

    /** Caller may supply the actual host-selected runtime; UI never selects another session's native owner. */
    suspend fun readProviderControls(
        conversationId: String? = null,
        runtimeId: String? = null,
        headers: Map<String, String> = emptyMap(),
        cwd: String? = null,
        allowWake:Boolean=true,
        cacheOnly: Boolean = false,
        refresh: Boolean = false,
    ): Result<ProviderControlCatalogResponse> = runCatching {
        val route = currentRoute()
        val id = conversationId?.takeUnless(::isDraft)
        val key = id?.let { SessionKey(route.profile, provider, it) }
        val routedHeaders = headers.ifEmpty {
            when {
                key != null -> headersForSession(key)
                policy.isDirectRoute(route.scope) && allowWake && !cacheOnly ->
                    sessionCommandHeaders(conversationId, start = true)
                else -> extraHeadersProvider()
            }
        }
        val focusBefore = focus
        val snapshotBefore=lastSnapshot.value?.takeIf{it.key==key}
        val signatureBefore=focusBefore?.let{owner->snapshotBefore?.let{catalogSignature(it,owner)}}
        val authorityBefore=signatureBefore?.authority
        val attempt = Any()
        val publish = key != null && activeKey == key &&
            lastSnapshot.value?.takeIf { it.key == key }?.ownsAcpSessionControls() != true
        if (publish) controlCatalogAttempt = attempt
        val cloudOwner = if (key == null) draftAgyCloudOwner(currentConversation.value) else null
        val selectedRuntime = if(key==null)cloudOwner?.runtimeId ?: runtimeId ?: selectedRuntimeIntent() else key.conversationId.let(::sessionRuntimeId) ?: runtimeId
        val runtimeBefore = cloudOwner?.runtimeId ?: selectedRuntimeIntent()
        val accountBefore = if (provider == ProviderId.ACP) null else cloudOwner?.account ?: RustBridgeControlStore.controlAccountBinding(route.profile, provider, selectedRuntime)
        val acpDraft = conversationId?.takeIf { provider == ProviderId.ACP && isDraft(it) }
        val acpOwner = acpDraft?.let(::draftControlOwner)
        val draftOwner = conversationId?.takeIf { key == null && provider != ProviderId.ACP }?.let(::draftControlOwner)
        val reply = client.providerControls(route.profile, provider, acpDraft ?: id, selectedRuntime, routedHeaders,
            cwd.takeUnless { cloudOwner != null || (provider == ProviderId.AGY && currentConversation.value?.isCloud == true) },
            allowWake = allowWake, cacheOnly = cacheOnly, refresh = refresh,
            acpProviderId = acpOwner?.nativeProvider).getOrThrow()
        check(isCurrentRoute(route) && (!publish || focusBefore === focus && activeKey == key && controlCatalogAttempt === attempt)) { "Provider control scope changed" }
        check((acpDraft == null || acpOwner == draftControlOwner(acpDraft)) &&
            accountBefore == (if (provider == ProviderId.ACP) null else if (cloudOwner != null) draftAgyCloudOwner(currentConversation.value)?.account
            else RustBridgeControlStore.controlAccountBinding(route.profile, provider, selectedRuntime)) &&
            (key != null || runtimeBefore == (draftAgyCloudOwner(currentConversation.value)?.runtimeId ?: selectedRuntimeIntent()))) { "Provider control account or runtime changed" }
        check(reply.profile == route.profile && reply.catalog.provider == provider) { "Catalog scope does not match the request" }
        if(publish){
            val snapshotNow=lastSnapshot.value?.takeIf{it.key==key}
            val signatureNow=focusBefore?.let{owner->snapshotNow?.let{catalogSignature(it,owner)}}
            val authorityNow=signatureNow?.authority
            check(authorityBefore==authorityNow&&reply.snapshotEpoch?.let{epoch->authorityNow?.epoch==epoch}!=false){"Provider catalog model or native owner changed"}
            if (signatureNow != null && authorityNow != null && reply.source in setOf("native", "atRestCached", "sessionCached")) {
                val prior = controlCatalogObservation?.takeIf { it.authority == authorityNow }?.catalog
                // Do not replace an already verified session catalog with an incomplete
                // fallback while the provider is asleep or reconnecting.
                if (prior == null || reply.source == "native" ||
                    (prior.source == "sessionCached" && reply.source == "atRestCached")) {
                    val model = (authorityNow.model as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (reply.sessionOptions != null) {
                        // Rust already combined the same native session with its
                        // model-bound catalog. A late reply may not establish
                        // a different observed control basis.
                        val revision = reply.snapshotRevision
                        val exactCurrent = revision != null && revision == snapshotNow?.revision
                        val sameBasis = signatureBefore == signatureNow && revision != null &&
                            revision >= (snapshotBefore?.revision ?: Long.MAX_VALUE)
                        if (exactCurrent || sameBasis) {
                            controlCatalogObservation = ControlCatalogObservation(route, key, authorityNow, signatureNow, reply)
                        }
                    } else {
                        // Compatibility only: previous bridge has no authoritative
                        // resolved session option contract.
                        val stable = if (prior != null) reply.copy(catalog = reply.catalog.retainKnownModelStructure(prior.catalog, model)) else reply
                        controlCatalogObservation = ControlCatalogObservation(route, key, authorityNow, signatureNow, stable)
                    }
                }
            }
        }
        if (publish) lastSnapshot.value?.takeIf { key == it.key && activeKey == it.key }?.let { snap ->
            _configOptions.value = snapshotWithCatalog(snap).configOptions
            extractModels(snap)
            refreshAcpControls()
        }
        // Both cold cached and live catalogs carry Rust's accepted provider defaults.
        if (draftOwner != null && draftControlOwner(draftOwner.conversationId) == draftOwner &&
            reply.source in setOf("native", "atRestCached")) {
            val (models, selected) = reply.catalog.projectDraftModels()
            if (models.isNotEmpty()) _availableModels.value = models
            val explicit = _draftControlSelection.value?.takeIf { it.owner == draftOwner }
                ?.choices?.values?.any { it.modelControl } == true
            if (!explicit && selected != null) {
                _selectedModelId.value = selected
                store.currentConversation.updateFocusedConversation(draftOwner.conversationId) { it.copy(modelId = selected) }
            }
        }
        reply
    }.onFailure { if (it is CancellationException) throw it }

    fun confirmedUnsupportedControls(conversationId: String?): Set<String> {
        val observation = controlCatalogObservation ?: return emptySet()
        val owner = focus?.takeIf { isCurrentFocus(it) && it.key.conversationId == conversationId } ?: return emptySet()
        val snapshot = lastSnapshot.value?.takeIf { it.key == owner.key } ?: return emptySet()
        if (observation.key != snapshot.key || observation.authority != catalogAuthority(snapshot,owner)) return emptySet()
        val model = (observation.authority.model as? JsonPrimitive)?.contentOrNull.orEmpty()
        observation.catalog.unsupportedSessionControls?.let { ids ->
            return if (observation.catalog.canUseSessionOptions(snapshot.bridgeEpoch,snapshot.revision,
                observation.basis == catalogSignature(snapshot, owner))) ids.toSet() else emptySet()
        }
        return observation.catalog.catalog.explicitlyUnsupportedControlIds(model)
    }

    private fun snapshotWithCatalog(snap: SessionSnapshot): SessionSnapshot {
        if (snap.ownsAcpSessionControls()) return snap
        val observation = controlCatalogObservation ?: return snap
        val owner=focus?:return snap
        if(!isCurrentRoute(observation.route)||observation.key!=snap.key||observation.authority!=catalogAuthority(snap,owner))return snap
        val native = snap.configOptions.associateBy { it.id }
        val response=observation.catalog
        response.sessionOptions?.let { resolved ->
            // The native snapshot can advance on ordinary message deltas;
            // only a changed control basis retires this Rust receipt.
            val exactBasis=response.canUseSessionOptions(snap.bridgeEpoch,snap.revision,
                observation.basis==catalogSignature(snap,owner))
            return if (exactBasis) snap.copy(configOptions=resolved) else snap
        }
        val baseline=response.snapshotValues
        val newer=response.snapshotEpoch==snap.bridgeEpoch&&response.snapshotRevision?.let{snap.revision>it}==true&&baseline!=null
        val model = (observation.authority.model as? JsonPrimitive)?.contentOrNull.orEmpty()
        val catalogOptions = projectModelBoundDraftControls(response.catalog, model, draftDefaults = false)
        val dsh = snap.key.provider == ProviderId.DSH
        val dshControls = snap.canonicalMeta.providerPresentation?.dshControls
        val dshAgentPresetHidden = dsh && dshControls?.agentPresetSelectable == false
        val options=catalogOptions.filterNot { dshAgentPresetHidden && it.id == "agentPreset" }.map { candidate ->
            val actual=native[candidate.id]
            val observed = if (dsh) dshObservedControlValue(dshControls, candidate.id) else actual?.value
            val value = if (dsh && candidate.id == "reasoningEffort" && observed == JsonNull)
                response.catalog.modelControlMeta[model]?.defaultEffort?.let(::JsonPrimitive) ?: observed else observed
            val nullDefault = (dsh && candidate.id == "reasoningEffort") ||
                (snap.key.provider == ProviderId.OPENCODE && candidate.id == "variant")
            if (response.source != "native") {
                // A dormant catalog supplies structure, never a session default as an observed value.
                // DSH's native ext projection is an equally authoritative current observation.
                candidate.copy(choices = candidate.choices.takeIf { it.isNotEmpty() } ?: actual?.choices.orEmpty())
                    .withObservedCatalogValue(value, nullDefault)
            } else if(newer && (dsh || actual != null) && value != baseline?.get(candidate.id))
                candidate.withObservedCatalogValue(value, nullDefault)
            else candidate
        }+snap.configOptions.filter{actual->catalogOptions.none{it.id==actual.id} &&
            !response.catalog.explicitlyUnsupportedControl(model,actual.id)}
        return snap.copy(configOptions = options)
    }


    private data class CapabilityRoute(val profile: String, val scope: String, val generation: String?, val owner: Focus?)
    private data class CapabilityObservation(val route: CapabilityRoute, val value: ProviderCapabilities)
    private val capabilityObservation = MutableStateFlow<CapabilityObservation?>(null)
    val capabilities: StateFlow<ProviderCapabilities?> = capabilityObservation.map { it?.value }
        .stateIn(scope, SharingStarted.Eagerly, null)
    @Volatile private var capabilitiesAttempt: Any? = null

    private val _acpControls = MutableStateFlow<AgentChatControls?>(null)
    val acpControls: StateFlow<AgentChatControls?> = _acpControls.asStateFlow()
    private val _chatChrome = MutableStateFlow<CanonicalChatChrome?>(null)
    val chatChrome: StateFlow<CanonicalChatChrome?> = _chatChrome.asStateFlow()

    private var stream: SessionStream? = null
    private var collectorJob: Job? = null
    internal class Route(val profile: String, val scope: String, @Volatile var generation: String?)
    internal class Focus(val key: SessionKey, val route: Route)

    @Volatile internal var focus: Focus? = null
    private var streamRoute: Route? = null
    private class StreamAttempt(val owner: Focus)
    private var streamAttempt: StreamAttempt? = null
    private var catalogRoute: Route? = null
    // Metadata only: this never participates in session/command ownership.
    private var historyStorageRoute: Route? = null
    private var confirmedCatalogRoute: Route? = null
    private var catalogReadRoute: Route? = null
    private var catalogReadJob: Job? = null
    private val _historyCatalogChanges = MutableStateFlow(0L)
    val historyCatalogChanges: StateFlow<Long> = _historyCatalogChanges.asStateFlow()
    private var catalogAttempt: Any? = null
    private var sessionCatalogOwners = emptyMap<String, String>()
    private var localCatalogRows = linkedMapOf<String, Conversation>()
    internal val activeKey: SessionKey? get() = focus?.takeIf(::isCurrentFocus)?.key

    internal fun currentRoute(): Route {
        val (scope, generation) = connectionIdentity()
        return Route(profileProvider(), scope, generation)
    }

    private fun isSameHistoryStorage(route: Route): Boolean =
        route.profile == profileProvider() && route.scope == connectionIdentity().first

    // A restart changes process authority, not the identity of durable history.
    // A retained row is only an intent to open; native resume/snapshot still
    // decides whether that session exists on the current host.
    fun historySelectionCandidate(id: String): Conversation? =
        historyStorageRoute?.takeIf(::isSameHistoryStorage)?.let {
            conversations.value.singleOrNull { row ->
                row.id == id && !isDraft(row.id) &&
                    // Remote/Cloud account identity must be confirmed by its
                    // current directory. Never reopen stale Cloud rows by ID.
                    (!row.isCloud || catalogRoute?.let(::isCurrentRoute) == true)
            }
        }

    internal fun isCurrentRoute(route: Route): Boolean {
        val (scope, generation) = connectionIdentity()
        if (route.scope != scope || route.profile != profileProvider()) return false
        // Before first host startup no generation exists. Bind once, rather than
        // treating the initial on-demand startup as a connection replacement.
        return synchronized(route) {
            if (route.generation == null) route.generation = generation
            route.generation == generation
        }
    }

    internal fun isCurrentFocus(owner: Focus): Boolean = focus === owner && isCurrentRoute(owner.route)

    /** A tapped card must belong to the currently rendered transcript, not just a matching ID. */
    suspend fun readAttachmentPreview(attachment: ChatAttachment): ChatAttachment? {
        val resource=attachment.rustResourceId ?: return null
        val context=attachmentContext ?: return null
        val owner=focus?.takeIf(::isCurrentFocus) ?: return null
        val row=messages.value.singleOrNull { message ->
            message.conversationId==owner.key.conversationId && message.attachments.any { it === attachment }
        } ?: return null
        fun current()=isCurrentFocus(owner) && messages.value.any { message ->
            message.conversationId==owner.key.conversationId && message.id==row.id &&
                message.attachments.any { it.rustResourceId==resource }
        }
        if (!current()) return null
        val preview=com.agclio.data.files.AttachedFiles.cacheResourcePreview(context,attachment) { output ->
            client.copyResource(owner.key,row.id,resource,headersForSession(owner.key),output,::current)
        }
        return preview.takeIf { current() }
    }
    private suspend fun resumeAcp(owner: Focus, headers: Map<String, String>): Result<SessionSnapshot> =
        client.resumeSession(owner.key, buildJsonObject { put("ensureConnected", true) }, headers)

    // Runtime intent belongs to a new session only. Rust resolves existing native owners and
    // performs process preparation. The separate DSH transport needs its authenticated route.
    internal suspend fun sessionCommandHeaders(conversationId: String? = null, start: Boolean = true): Map<String, String> {
        val route = currentRoute()
        if (policy.isDirectRoute(route.scope)) {
            val ready = if (start) prepareDirectDsh?.invoke(conversationId?.let(::sessionRuntimeId)) else null
            check(isCurrentRoute(route)) { "DSH 远程连接已切换" }
            val headers = extraHeadersProvider()
            return if (ready == null) headers else headers + (AgclioSessionClient.INSTANCE_ID_HEADER to ready)
        }
        val headers = extraHeadersProvider()
        val existing = conversationId?.takeUnless(::isDraft)
        val selected = if (existing == null && !policy.omitSelectedRuntimeIntentForDraft)
            draftAgyCloudOwner(currentConversation.value)?.runtimeId ?: selectedRuntimeIntent() else null
        val clean = headers.filterKeys { !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true) }
        return if (selected == null) clean else clean + (AgclioSessionClient.INSTANCE_ID_HEADER to selected)
    }

    internal fun selectFocus(key: SessionKey, route: Route): Focus {
        val previous = focus
        if (previous?.key == key && isCurrentRoute(previous.route) && isCurrentRoute(route) &&
            previous.route.profile == route.profile && previous.route.scope == route.scope &&
            previous.route.generation == route.generation) {
            // A repeated selection of the same native owner can reuse its
            // live subscription; A -> B -> A and a new host epoch still get a new owner.
            return previous
        }
        if (previous == null || previous.key != key || !isCurrentRoute(previous.route)) clearProjection()
        return Focus(key, route).also { focus = it }
    }
    internal var draftId: String? = null
    internal var agyCloudDraftOwner: Pair<String, AgyCloudOwnerV2>? = null
    private val draftSends = ConcurrentHashMap.newKeySet<String>()

    /** Native controls that explicitly create a draft share First Send's
     * creation claim; an ordinary read never acquires this claim. */
    fun claimDraftNativeCreation(id: String): Boolean =
        currentConversation.value?.id == id && isDraft(id) && draftSends.add(id)

    fun releaseDraftNativeCreation(id: String) { draftSends.remove(id) }

    /** A staged choice is a request for the next turn, never evidence that a CLI applied it. */
    data class DraftControlOwner internal constructor(
        val host: SessionRunHost,
        val profile: String,
        val runtimeId: String?,
        val conversationId: String,
        val cwd: String?,
        val accountBinding: String?,
        val nativeProvider: String?,
    )
    data class DraftControlChoice(
        val id: String,
        val wireValue: JsonElement,
        val modelId: String,
        val modelControl: Boolean,
        val modelScoped: Boolean,
    )
    data class DraftControlSelection(val owner: DraftControlOwner, val choices: Map<String, DraftControlChoice>)

    private val _draftControlSelection = MutableStateFlow<DraftControlSelection?>(null)
    val draftControlSelection = _draftControlSelection.asStateFlow()
    private val acpDraftProbe = Mutex()
    private data class DraftPanelPromotion(
        val owner: DraftControlOwner,
        val nativeKey: SessionKey,
        val runtimeCwd: String?,
        val firstTurn: FrozenFirstTurn?,
    )
    private data class FrozenFirstTurn(
        val selection: DraftControlSelection,
        val model: String,
        val values: Map<String, JsonElement>,
        val receipt: FirstNativeDraftReceipt,
        val initialValues: Map<String, JsonElement>,
        val initialEpoch: Long,
        val initialTerminal: com.agclio.domain.model.AgentNativeTerminalReceipt?,
    )
    @Volatile private var draftPanelPromotion: DraftPanelPromotion? = null
    private data class AcpPreview(val owner: DraftControlOwner, val catalog: ProviderControlCatalog, val needsRelease: Boolean)
    private var acpPreview: AcpPreview? = null

    /** Read-only seam while the same draft is being bound to its known native owner. */
    fun isDraftControlPromotion(owner: DraftControlOwner, conversationId: String?): Boolean {
        val promoted = draftPanelPromotion ?: return false
        val current = currentConversation.value ?: return false
        if (promoted.owner != owner || promoted.nativeKey != activeKey ||
            current.id != conversationId || current.id != promoted.nativeKey.conversationId ||
            promoted.nativeKey.provider != provider || promoted.nativeKey.profile != profileProvider() ||
            owner.host.scope != currentRunHost().scope ||
            owner.host.generation?.let { it != currentRunHost().generation } == true
        ) return false
        val runtime = sessionRuntimeId(current.id) ?: selectedRuntimeIntent()
        val account = if (provider == ProviderId.AGY && current.isCloud)
            currentCloudAccount()
            else if (provider == ProviderId.ACP) null else RustBridgeControlStore.controlAccountBinding(owner.profile, provider, runtime)
        if (owner.runtimeId != runtime || owner.accountBinding != account ||
            owner.nativeProvider != (current.agyCloudControlScope() ?: current.acpProvider)) return false
        return matchesDraftControlCwd(owner.cwd, promoted.runtimeCwd, draftCwd(current))
    }

    /** Presentation-only first-turn intent. A delivery ACK is not a control snapshot;
     * keep the frozen visual selection available during the exact native handoff. */
    fun promotedDraftSelection(owner: DraftControlOwner, conversationId: String): DraftControlSelection? =
        _draftControlSelection.value?.takeIf { it.owner == owner && isDraftControlPromotion(owner, conversationId) }

    fun promotedDraftSelection(conversationId: String): DraftControlSelection? =
        draftPanelPromotion?.let { promotedDraftSelection(it.owner, conversationId) }

    internal fun hasFocusedCloudProject(owner: Focus): Boolean =
        lastSnapshot.value?.takeIf { it.key == owner.key && isCurrentFocus(owner) }?.canonicalCloudProjectId() != null

    fun currentCloudAccount(): String? =
        lastSnapshot.value?.canonicalMeta?.chatChrome?.cloudAccount

    fun hasDshInternalSubagent(id: String): Boolean =
        lastSnapshot.value?.canonicalMeta?.chatChrome?.dshInternalSubagentIds?.contains(id) == true

    private fun resolveAgyHubOwner(snap: SessionSnapshot?): CanonicalAgyHubOwner? =
        snap?.canonicalMeta?.chatChrome?.agyHubOwner

    fun currentAgyHubOwner(): CanonicalAgyHubOwner? = resolveAgyHubOwner(lastSnapshot.value)

    fun observeAgyHubOwner(): Flow<CanonicalAgyHubOwner?> =
        lastSnapshot.map(::resolveAgyHubOwner).distinctUntilChanged()

    fun observeClaudeQuotaSignal(): Flow<Any?> =
        lastSnapshot.map { it?.canonicalMeta?.chatChrome?.claudeQuotaSignal }.distinctUntilChanged()

    fun currentClaudeOwnerSignal(): Any? =
        lastSnapshot.value?.canonicalMeta?.chatChrome?.claudeOwnerSignal

    fun observeDshActivePermission(): Flow<String> =
        lastSnapshot.map { it?.canonicalMeta?.chatChrome?.dshActivePermission.orEmpty() }.distinctUntilChanged()

    fun observeDshReasoningEffort(): Flow<String> =
        lastSnapshot.map { it?.canonicalMeta?.chatChrome?.dshReasoningEffort.orEmpty() }.distinctUntilChanged()

    fun currentDshOwnerRuntimeId(): String? =
        lastSnapshot.value?.canonicalMeta?.chatChrome?.dshOwnerRuntimeId

    private fun retirePromotedControl(key: SessionKey, optionId: String?) {
        val promotion = draftPanelPromotion?.takeIf { it.nativeKey == key && isDraftControlPromotion(it.owner, key.conversationId) } ?: return
        val staged = _draftControlSelection.value?.takeIf { it.owner == promotion.owner } ?: return
        val remaining = if (optionId == null) emptyMap() else staged.choices - optionId
        _draftControlSelection.compareAndSet(staged, staged.copy(choices = remaining).takeIf { remaining.isNotEmpty() })
    }

    /** A real native observation settles a visual intent, not the transport ACK.
     * The creation snapshot may still report provider defaults before the first prompt. */
    private fun observePromotedControls(snapshot: SessionSnapshot) {
        val promotion = draftPanelPromotion?.takeIf { it.nativeKey == snapshot.key } ?: return
        val first = promotion.firstTurn ?: return
        val remaining = _draftControlSelection.value?.takeIf { it.owner == promotion.owner }?.choices
            ?.takeIf { it.isNotEmpty() } ?: return
        if (snapshot.bridgeEpoch != first.initialEpoch || snapshot.runState.phase == RunPhase.ERROR ||
            snapshot.nativeTerminalReceipt()?.let { it != first.initialTerminal } == true) {
            retirePromotedControl(snapshot.key, null)
            return
        }
        for (option in snapshot.configOptions) {
            if (option.id !in remaining) continue
            val desired = first.selection.choices[option.id] ?: continue
            if (option.value != JsonNull && (option.value == desired.wireValue ||
                    option.toAgentControl().selectedId == desired.id ||
                    first.initialValues[option.id]?.takeUnless { it == JsonNull }?.let { it != option.value } == true)) {
                retirePromotedControl(snapshot.key, option.id)
            }
        }
    }

    private sealed interface PromotedControlResolution {
        data class Ready(val offered: AgentControl, val binding: AgentControlBinding) : PromotedControlResolution
        data object Cancelled : PromotedControlResolution
    }

    fun selectPromotedDraftControl(owner: DraftControlOwner, conversationId: String, optionId: String, choiceId: String) {
        if (!isDraftControlPromotion(owner, conversationId)) return
        scope.launch {
            // Reactively await the promoted Rust snapshot / model catalog instead of polling.
            val resolved = withTimeoutOrNull(960L) {
                merge(lastSnapshot, _availableModels, _isLoadingConversation, currentConversation)
                    .map {
                        if (!isDraftControlPromotion(owner, conversationId)) {
                            PromotedControlResolution.Cancelled
                        } else {
                            val offered = controls(conversationId)?.options?.singleOrNull { it.id == optionId }
                            val binding = offered?.takeIf { it.choices.any { c -> c.id == choiceId } }
                                ?.let { controlBinding(conversationId, it) }
                            if (offered != null && binding != null) {
                                PromotedControlResolution.Ready(offered, binding)
                            } else null
                        }
                    }
                    .filterNotNull()
                    .first()
            }
            when (resolved) {
                is PromotedControlResolution.Ready -> {
                    selectOption(AgentControlRequest(resolved.binding, optionId, choiceId, resolved.offered.semantic)) { outcome ->
                        if (outcome is AgentControlWriteState.Rejected && !outcome.reason.isNullOrBlank() &&
                            activeKey?.conversationId == conversationId) store.conversationError.value = outcome.reason
                    }
                }
                PromotedControlResolution.Cancelled -> Unit
                null -> if (isDraftControlPromotion(owner, conversationId)) {
                    store.conversationError.value = "The provider did not confirm this control: $optionId."
                }
            }
        }
    }

    private fun releaseAbandonedAcpPreview() {
        val preview = acpPreview ?: return
        val owner = preview.owner
        if (!preview.needsRelease) { acpPreview = null; return }
        val route = currentRoute()
        val draft = currentConversation.value?.takeIf { it.id == owner.conversationId } ?: return
        acpPreview = null
        if (draftControlOwner(draft.id) != owner || draftSends.contains(draft.id)) return
        scope.launch {
            // This receipt can only close its exact already-negotiated draft; Rust
            // ignores an absent/adopted receipt and never launches a replacement.
            if (!isCurrentRoute(route)) return@launch
            val params = draftCreateParams(provider, "", owner.cwd, owner.nativeProvider, draft)
                .withAcpDraftRelease(owner.conversationId)
            client.createSession(owner.profile, provider, params, sessionCommandHeaders(owner.conversationId, start = false),
                runtimeId = owner.runtimeId).onFailure { if (it is CancellationException) throw it }
        }
    }

    /** Native ACP options preview uses session/options when negotiated; older agents need a real session/new. */
    suspend fun previewDraftControls(owner: DraftControlOwner): Result<ProviderControlCatalog> = runCatching {
        check(draftControlOwner(owner.conversationId) == owner) { "Draft control owner changed" }
        if (policy.previewDraftViaCreateSession) {
            acpDraftProbe.withLock {
                check(draftControlOwner(owner.conversationId) == owner) { "Draft control owner changed" }
                require(!owner.runtimeId.isNullOrBlank()) { "Select the ACP execution environment first" }
                require(owner.cwd?.startsWith("/") == true) { "ACP has no absolute workspace binding" }
                val already = acpPreview?.takeIf { it.owner == owner }
                if (already != null) return@withLock already.catalog
                val draft = checkNotNull(currentConversation.value)
                val nativeProvider = requireNotNull(owner.nativeProvider?.takeIf(String::isNotBlank))
                prepareChatHost?.invoke()
                check(owner.matchesFirstSend(draftControlOwner(owner.conversationId))) { "Draft control owner changed" }
                val params = draftCreateParams(provider, "", owner.cwd, nativeProvider, draft)
                    .withAcpDraftReceipt(owner.conversationId, preview = true)
                val created = client.createSession(owner.profile, provider, params, sessionCommandHeaders(owner.conversationId),
                    runtimeId = owner.runtimeId).getOrThrow()
                check(owner.matchesFirstSend(draftControlOwner(owner.conversationId)) &&
                    created.key.profile == owner.profile && created.key.provider == provider &&
                    created.canonicalMeta.providerPresentation?.acpProvider == nativeProvider &&
                    created.canonicalMeta.runtimeId == owner.runtimeId) { "Draft control owner changed" }
                ProviderControlCatalog(provider, created.configOptions).also { catalog ->
                    val exactOwner = draftControlOwner(owner.conversationId)
                    if (exactOwner != null) acpPreview = AcpPreview(exactOwner, catalog, created.canonicalMeta.providerPresentation?.acpOptionsPreview != true)
                }
            }
        } else {
            val observation = readProviderControls(owner.conversationId, owner.runtimeId, cwd = owner.cwd,
                allowWake = true).getOrThrow()
            check(draftControlOwner(owner.conversationId) == owner) { "Draft control owner changed" }
            observation.catalog
        }
    }.onFailure { if (it is CancellationException) throw it }

    fun draftCatalogOptions(owner: DraftControlOwner, catalog: ProviderControlCatalog, modelId: String): List<ConfigOption> =
        projectModelBoundDraftControls(catalog, modelId)

    fun draftControlOwner(conversationId: String?): DraftControlOwner? {
        val conversation = currentConversation.value?.takeIf {
            it.id == conversationId && it.toProviderId() == provider && isDraft(it.id) &&
                (!it.isCloud || provider == ProviderId.AGY)
        } ?: return null
        val profile = profileProvider()
        val cloudOwner = draftAgyCloudOwner(conversation)
        if (conversation.isCloud && cloudOwner == null) return null
        val runtime = cloudOwner?.runtimeId ?: selectedRuntimeIntent()
        return DraftControlOwner(currentRunHost(), profile, runtime, conversation.id, draftCwd(conversation),
            if (provider == ProviderId.ACP) null else cloudOwner?.account ?: RustBridgeControlStore.controlAccountBinding(profile, provider, runtime),
            conversation.agyCloudControlScope() ?: conversation.acpProvider)
    }

    fun stageDraftControl(owner: DraftControlOwner, option: ConfigOption, choiceId: String, selectedModel: String): Boolean {
        if (draftControlOwner(owner.conversationId) != owner) return false
        val control = option.toAgentControl()
        if (!control.isChatControl || control.type == AgentControlType.READ_ONLY) return false
        val native = option.nativeComposerChoiceValue(choiceId) ?: return false
        val modelControl = control.semantic == AgentControlCategory.MODEL
        val modelScoped = control.semantic in setOf(AgentControlCategory.REASONING, AgentControlCategory.SPEED, AgentControlCategory.MODEL_CONFIG)
        val choice = DraftControlChoice(choiceId, native, selectedModel, modelControl, modelScoped)
        val previous = _draftControlSelection.value?.takeIf { it.owner == owner }?.choices.orEmpty()
        // Dependent values must never be reused for a different model.
        val retained = previous.filterValues { !modelControl || !it.modelControl && (!it.modelScoped || it.modelId == choiceId) }
        _draftControlSelection.value = DraftControlSelection(owner, retained + (option.id to choice))
        if (modelControl) {
            _selectedModelId.value = choiceId
            store.currentConversation.updateFocusedConversation(owner.conversationId) { it.copy(modelId = choiceId) }
        }
        // Choosing an effort for DSH's published default commits to that exact model on first send.
        else if (policy.commitModelOnScopedDraftControl && modelScoped && _selectedModelId.value.isBlank() && selectedModel.isNotBlank()) {
            _selectedModelId.value = selectedModel
        }
        persistDraftControlDefault(owner, option.id, choice)
        return true
    }

    private val draftDefaultWrites = Mutex()

    private fun persistDraftControlDefault(owner: DraftControlOwner, configId: String, choice: DraftControlChoice) {
        if (currentConversation.value?.isCloud == true ||
            com.agclio.data.preferences.ChatDisplayPrefs.quickControlPersistence.value !=
                com.agclio.data.preferences.QuickControlPersistenceMode.PERSIST_DEFAULTS) return
        val persistedModel = (if (choice.modelControl) choice.id else choice.modelId).takeIf(String::isNotBlank)
        scope.launch {
            draftDefaultWrites.withLock {
                client.saveProviderDefault(
                    profile = owner.profile,
                    provider = provider,
                    runtimeId = owner.runtimeId,
                    configId = configId,
                    value = choice.wireValue,
                    modelId = persistedModel,
                    modelScoped = choice.modelScoped,
                    conversationId = owner.conversationId.takeIf { provider == ProviderId.ACP },
                    acpProviderId = owner.nativeProvider.takeIf { provider == ProviderId.ACP },
                    cwd = owner.cwd.takeIf { provider == ProviderId.ACP },
                    extraHeaders = extraHeadersProvider(),
                    mayDispatch = {
                        currentRunHost() == owner.host && profileProvider() == owner.profile &&
                            selectedRuntimeIntent() == owner.runtimeId &&
                            (provider == ProviderId.ACP && draftControlOwner(owner.conversationId) == owner ||
                                provider != ProviderId.ACP && RustBridgeControlStore.controlAccountBinding(owner.profile, provider, owner.runtimeId) == owner.accountBinding)
                    },
                ).onFailure { error ->
                    if (error is CancellationException) throw error
                    if (draftControlOwner(owner.conversationId) == owner) {
                        store.conversationError.value = error.message ?: "Failed to save provider defaults"
                    }
                }
            }
        }
    }

    private fun draftCwd(conversation: Conversation?): String? =
        if (provider == ProviderId.AGY && conversation?.isCloud == true) null
        else (conversation?.workingDirectory ?: conversation?.workspaceUri?.removePrefix("file://"))?.takeIf(String::isNotBlank)
            ?: policy.defaultDraftCwd

    private fun DraftControlOwner.matchesFirstSend(other: DraftControlOwner?): Boolean =
        other != null && copy(host = host.copy(generation = host.generation ?: other.host.generation)) == other

    private val _claudeDraftOptions = MutableStateFlow<Map<String, String>>(emptyMap())
    val claudeDraftOptions: StateFlow<Map<String, String>> = _claudeDraftOptions.asStateFlow()

    fun setClaudeDraftOption(draft: String, name: String, value: String?) {
        if (!policy.supportsDraftOptionsMap || !isDraft(draft) || currentConversation.value?.id != draft) return
        val current = _claudeDraftOptions.value
        _claudeDraftOptions.value = if (value == null) current - name else current + (name to value)
    }
    private val lastSnapshot = MutableStateFlow<SessionSnapshot?>(null)
    val queuedMessages: StateFlow<List<com.agclio.domain.model.QueuedMessage>> = lastSnapshot.map { snapshot ->
        val owner=focus
        snapshot?.takeIf{owner!=null&&isCurrentFocus(owner)&&it.key==owner.key&&it.key==activeKey}?.canonicalMeta?.queuedItems.orEmpty().map(SessionQueueEntry::asQueuedMessage)
    }.stateIn(scope,SharingStarted.Eagerly,emptyList())

    fun observeFocusedSnapshot(conversationId: String): Flow<SessionSnapshot?> = lastSnapshot.map { snapshot ->
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) }
        snapshot?.takeIf { owner != null && it.key == owner.key && it.key == activeKey }
    }

    // Provider receipts without a canonical field remain scoped reads of the single
    // published snapshot. Never mirror the raw extension payload into a second flow.
    private fun focusedProviderSnapshot(snapshot: SessionSnapshot?, provider: ProviderId): SessionSnapshot? {
        val owner = focus?.takeIf { it.key.provider == provider && isCurrentFocus(it) } ?: return null
        return snapshot?.takeIf { it.key == owner.key && it.key == activeKey }
    }

    fun currentCodexTurnContext(conversationId: String): Pair<String?, String?>? =
        focusedProviderSnapshot(lastSnapshot.value, ProviderId.CODEX)
            ?.takeIf { it.key.conversationId == conversationId }
            ?.let { it.runState.activeTurnId to it.canonicalMeta.cwd }

    fun currentCodexExtensionReceipt(): JsonObject? =
        (focusedProviderSnapshot(lastSnapshot.value, ProviderId.CODEX)?.nativeExt as? JsonObject)
            ?.get("extensionReceipt") as? JsonObject

    private fun dshReceipt(snapshot: SessionSnapshot?, name: String): JsonElement? =
        (focusedProviderSnapshot(snapshot, ProviderId.DSH)?.nativeExt as? JsonObject)?.get(name)

    fun observeDshUserQuestions(): Flow<JsonObject?> =
        lastSnapshot.map { dshReceipt(it, "userQuestions") as? JsonObject }.distinctUntilChanged()

    fun observeDshGoalReceipt(): Flow<JsonElement?> =
        lastSnapshot.map { dshReceipt(it, "goal") }.distinctUntilChanged()

    fun currentDshGoalReceipt(): JsonElement? = dshReceipt(lastSnapshot.value, "goal")

    fun observeDshActionCards(): Flow<JsonArray?> =
        lastSnapshot.map { dshReceipt(it, "actionCards") as? JsonArray }.distinctUntilChanged()

    fun observeDshAgentTeam(): Flow<JsonObject?> =
        lastSnapshot.map { dshReceipt(it, "agentTeam") as? JsonObject }.distinctUntilChanged()

    fun currentDshOwnerReceipt(): JsonObject? = dshReceipt(lastSnapshot.value, "dshOwner") as? JsonObject

    fun observeDshControls(): Flow<CanonicalDshControls?> =
        lastSnapshot.map { focusedProviderSnapshot(it, ProviderId.DSH)?.canonicalMeta?.providerPresentation?.dshControls }
            .distinctUntilChanged()

    private fun canWindowFocusedHistory(owner: Focus): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || policy.isDirectRoute(owner.route.scope)) return false
        val conv = currentConversation.value?.takeIf { it.id == owner.key.conversationId && !it.isCloud } ?: return false
        if (localDelivery.rows.value.values.any { row ->
                isCurrentRoute(row.route) && row.hasOwner(conv) && row.message.deliveryFeedback != MessageDeliveryFeedback.Echoed
            }) return false
        if (offlineControllerDelegate.isInitialized() && offlineOutbox.value.any { it.key == owner.key }) return false
        return true
    }

    fun loadOlderFocusedHistory(conversationId: String): Boolean {
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) } ?: return false
        return stream?.takeIf { streamAttempt?.owner === owner && it.activeKey == owner.key }?.loadOlderHistory() == true
    }

    suspend fun restoreCurrentHistory(conversationId: String): Boolean {
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) } ?: return false
        return restoreFocusedHistory(owner)
    }

    fun hasOmittedHistory(conversationId: String): Boolean = lastSnapshot.value?.let {
        it.key.conversationId == conversationId && it.historyWindow != null
    } == true

    /** The window is a presentation, never a new authority for active sends. */
    private suspend fun restoreFocusedHistory(owner: Focus): Boolean {
        val cached = lastSnapshot.value?.takeIf { it.key == owner.key } ?: return true
        if (cached.historyWindow == null) return true
        fun fullReceipt(full: SessionSnapshot): Boolean = full.key == owner.key && full.historyWindow == null &&
            full.bridgeEpoch > 0 && full.revision > 0 &&
            (if (full.bridgeEpoch == cached.bridgeEpoch) full.revision >= cached.revision
             else stream?.takeIf { streamAttempt?.owner === owner && it.observationLive.value }
                 ?.snapshot?.value?.let { it.key == owner.key && it.bridgeEpoch == full.bridgeEpoch } == true)
        fun published(full: SessionSnapshot): Boolean = isCurrentFocus(owner) && lastSnapshot.value?.let {
            fullReceipt(it) && it.bridgeEpoch == full.bridgeEpoch && it.revision >= full.revision
        } == true
        val active = stream?.takeIf { streamAttempt?.owner === owner && it.activeKey == owner.key }
        if (active?.restoreFullHistory() == true) {
            val full = active.snapshot.value?.takeIf(::fullReceipt) ?: return false
            applyFocusedSnapshot(owner, full) { isCurrentFocus(owner) && stream === active }
            return published(full)
        }
        if (!isCurrentFocus(owner)) return false
        // The ordinary full read remains available if the observation socket
        // disconnected between pressing Send and requesting a complete view.
        val result = client.snapshot(owner.key, extraHeaders = headersForSession(owner.key))
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val full = result.getOrNull()?.takeIf(::fullReceipt) ?: return false
        if (!isCurrentFocus(owner)) return false
        applyFocusedSnapshot(owner, full)
        return published(full)
    }

    fun currentRunHost(): SessionRunHost = connectionIdentity().let { SessionRunHost(it.first, it.second) }
    fun currentRunCatalogSnapshot(): SessionRunCatalogSnapshot? =
        if (catalogRoute?.let(::isCurrentRoute) == true)
            SessionRunCatalogSnapshot(profileProvider(), provider, conversations.value)
        else null

    // Route-bound observations are invalidated on detach, profile/host switches, and restart.
    fun currentScopedRun(): ScopedSessionRun? {
        val owner = focus?.takeIf(::isCurrentFocus) ?: return null
        val host = SessionRunHost(owner.route.scope, owner.route.generation)
        if (host != currentRunHost()) return null
        val live = stream?.takeIf { streamAttempt?.owner === owner && streamRoute == owner.route && it.observationLive.value }
            ?.snapshot?.value?.takeIf { it.key == owner.key }
        val snapshot = live ?: lastSnapshot.value?.takeIf { it.key == owner.key } ?: return null
        val run = ScopedSessionRun(SessionRunOwner(owner.key, host), snapshot.toAgentRunSnapshot(),
            snapshot.revision, snapshot.bridgeEpoch)
        return if (live != null) run else run.withoutLiveTransport()
    }

    fun observeScopedRunChanges(): Flow<Unit> = combine(
        runState, lastSnapshot.map { it?.key }.distinctUntilChanged(),
        conversations.map { rows -> rows.map { it.id } }.distinctUntilChanged(),
        focusedRunLive,
    ) { _, _, _, _ -> Unit }

    internal fun upsertCatalogConversation(conversation: Conversation, route: Route = currentRoute(), runtimeId: String? = null) {
        if (!isCurrentRoute(route) || conversation.id.isBlank() || isDraft(conversation.id)) return
        if (catalogRoute?.let(::isCurrentRoute) != true) {
            catalogRoute = route
            historyStorageRoute = route
            confirmedCatalogRoute = null
            _historyCatalogChanges.value++
            sessionCatalogOwners = emptyMap()
            localCatalogRows.clear()
            _conversations.value = emptyList()
        }
        if (!runtimeId.isNullOrBlank()) {
            sessionCatalogOwners = sessionCatalogOwners + (conversation.id to runtimeId)
        }
        localCatalogRows.remove(conversation.id)
        localCatalogRows[conversation.id] = conversation
        _conversations.value = listOf(conversation) + _conversations.value.filterNot { it.id == conversation.id }
    }

    internal fun forgetLocalCatalogConversation(conversationId: String) {
        localCatalogRows.remove(conversationId)
        sessionCatalogOwners = sessionCatalogOwners - conversationId
    }

    /** Catalog or focus evidence on this exact Rust connection/profile, not a provider guess. */
    fun ownsKnownSession(conversationId: String): Boolean =
        conversationId.isNotBlank() && (activeKey?.conversationId == conversationId ||
            (conversations.value.any { it.id == conversationId } && catalogRoute?.let(::isCurrentRoute) == true))

    fun focusedSessionToken(conversationId: String? = null, requireCurrentConversation: Boolean = false): Any? =
        focus?.takeIf { isCurrentFocus(it) && (conversationId == null || it.key.conversationId == conversationId) && (!requireCurrentConversation || currentConversation.value?.id == conversationId) }

    fun dshFocusToken(id: String? = null): Any? = if (policy.useNativeExtSelectedModel) focusedSessionToken(id) else null

    fun reportDshFailure(message: String) {
        if (policy.useNativeExtSelectedModel) store.conversationError.value = message
    }

    internal fun headersForSession(key: SessionKey): Map<String, String> {
        val headers = extraHeadersProvider()
        val route = currentRoute()
        if (policy.preserveExtraHeadersOnSession || policy.isDirectRoute(route.scope)) return headers
        val clean = headers.filterKeys { !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true) }
        val owner = key.takeIf { it.profile == route.profile && it.provider == provider }
            ?.conversationId?.let(::sessionRuntimeId)
        return if (owner == null) clean else clean + (AgclioSessionClient.INSTANCE_ID_HEADER to owner)
    }

    fun sessionRuntimeId(conversationId: String): String? {
        val owner = focus
        val snapshot = lastSnapshot.value
        if (owner != null && snapshot?.key == owner.key && owner.key.conversationId == conversationId &&
            isCurrentFocus(owner) && lastSnapshot.value === snapshot) {
            if (snapshot.revision > 0L) return snapshot.canonicalMeta.runtimeId
            snapshot.canonicalMeta.runtimeId?.let { return it }
        }
        return conversationId.takeIf { catalogRoute?.let(::isCurrentRoute) == true }
            ?.let(sessionCatalogOwners::get)
    }

    private fun capabilityRoute(): CapabilityRoute = currentRoute().let { route ->
        val owner = focus?.takeIf { policy.capabilitiesScopedToFocusedSession && isCurrentFocus(it) }
        CapabilityRoute(route.profile, route.scope, route.generation, owner)
    }
    fun currentCapabilities(conversationId: String? = null): ProviderCapabilities? =
        capabilityObservation.value?.takeIf { it.route == capabilityRoute() &&
            (conversationId == null || it.route.owner == null || it.route.owner.key.conversationId == conversationId) }?.value

    fun refreshCapabilities() {
        val route = capabilityRoute()
        val attempt = Any().also { capabilitiesAttempt = it }
        if (capabilityObservation.value?.route != route) capabilityObservation.value = null
        scope.launch {
            if (capabilityRoute() != route) return@launch
            client.providerCapabilities(
                profile = route.profile,
                provider = provider,
                extraHeaders = extraHeadersProvider(), conversationId = route.owner?.key?.conversationId,
            ).onSuccess { rows ->
                if (capabilityRoute() == route && capabilitiesAttempt === attempt) {
                    capabilityObservation.value = rows.firstOrNull { it.provider == provider }
                        ?.let { CapabilityObservation(route, it) }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
            }
        }
    }
    fun historyCatalogSlice(): HistoryCatalogSlice = HistoryCatalogSlice(
        provider,
        conversations.value.takeIf { historyStorageRoute?.let(::isSameHistoryStorage) == true }
            .orEmpty().let { rows ->
                if (catalogRoute?.let(::isCurrentRoute) == true) rows
                else rows.filterNot { it.isCloud }
                    .map { if (it.isRunning) it.copy(isRunning = false) else it }
            },
        confirmedCatalogRoute?.let(::isCurrentRoute) == true,
        !policy.isDirectRoute(currentRoute().scope),
    )

    /** Host-ready edge: just the existing native directory read, not control discovery or focus. */
    fun warmHistoryCatalog() {
        if (confirmedCatalogRoute?.let(::isCurrentRoute) == true ||
            (catalogReadJob?.isActive == true && catalogReadRoute?.let(::isCurrentRoute) == true)) return
        refreshSessions(refreshCapabilityCatalog = false)
    }

    fun refreshSessions() = refreshSessions(refreshCapabilityCatalog = true)

    private fun refreshSessions(refreshCapabilityCatalog: Boolean) {
        val route = currentRoute()
        if (refreshCapabilityCatalog && currentCapabilities() == null) {
            refreshCapabilities()
        }
        val attempt = Any().also { catalogAttempt = it }
        if (catalogRoute?.let(::isCurrentRoute) != true) {
            confirmedCatalogRoute = null
            // A new generation's successful native listing must supersede old
            // local optimistic rows; do not reclassify them as confirmed.
            localCatalogRows.clear()
            sessionCatalogOwners = emptyMap()
            if (historyStorageRoute?.let(::isSameHistoryStorage) != true) {
                historyStorageRoute = null
                _conversations.value = emptyList()
            }
            _historyCatalogChanges.value++
        }
        catalogReadJob?.cancel()
        catalogReadRoute = route
        catalogReadJob = scope.launch {
            if (!isCurrentRoute(route)) return@launch
            val headers = try { sessionCommandHeaders(start = false) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return@launch }
            if (!isCurrentRoute(route)) return@launch
            client.listSessions(profile = route.profile, provider = provider, extraHeaders = headers)
                .onSuccess { rows ->
                    if (isCurrentRoute(route) && catalogAttempt === attempt) {
                        catalogRoute = route
                        historyStorageRoute = route
                        val (mappedOwners, mappedConversations, mappedIds) = withContext(projectionDispatcher) {
                            val owners = rows.asSequence()
                                .filter { it.key.profile == route.profile && it.key.provider == provider }
                                .mapNotNull { row -> row.key.conversationId.let { id -> row.canonicalMeta.runtimeId?.let { id to it } } }
                                .toMap()
                            val conversations = rows.map { it.toConversation() }
                            Triple(owners, conversations, conversations.mapTo(HashSet()) { it.id })
                        }
                        if (!isCurrentRoute(route) || catalogAttempt !== attempt) return@onSuccess
                        localCatalogRows.keys.removeAll(mappedIds)
                        val liveFocused = focus?.takeIf { isCurrentFocus(it) }?.let { owner ->
                            currentConversation.value?.takeIf {
                                it.id == owner.key.conversationId && !isDraft(it.id) &&
                                    it.id !in mappedIds && it.id !in localCatalogRows
                            }
                        }
                        val retainedLocals = buildList {
                            if (liveFocused != null) add(liveFocused)
                            addAll(localCatalogRows.values.toList().asReversed())
                        }
                        val retainedOwners = retainedLocals.mapNotNull { row ->
                            sessionCatalogOwners[row.id]?.let { row.id to it }
                        }.toMap()
                        sessionCatalogOwners = mappedOwners + retainedOwners
                        _conversations.value = retainedLocals + mappedConversations
                        confirmedCatalogRoute = route
                        _historyCatalogChanges.value++
                    }
                }
        }
    }

    override fun selectModel(modelId: String) {
        currentConversation.value?.takeIf { it.toProviderId() == provider }?.let { selectModel(it.id, modelId) }
    }

    override fun selectModel(conversationId: String, modelId: String) {
        val chat = currentConversation.value?.takeIf {
            it.id == conversationId && it.toProviderId() == provider && !it.readOnly
        } ?: return
        if (modelId.isBlank()) return
        if (policy.modelMutationStrategy == ModelMutationStrategy.ACP_OPTION) {
            val options = lastSnapshot.value?.takeIf { it.key == activeKey && it.key.conversationId == chat.id }
                ?.acpSessionOptions().orEmpty()
            options.firstOrNull { it.control.semantic == AgentControlCategory.MODEL }
                ?.let { selectOption(chat.id, it.control.id, modelId) }
            return
        }
        if (isDraft(chat.id)) {
            val owner = draftControlOwner(chat.id)
            val choice = DraftControlChoice(modelId, JsonPrimitive(modelId), modelId, modelControl = true, modelScoped = false)
            val retained = _draftControlSelection.value?.takeIf { it.owner == owner }?.choices.orEmpty()
                .filterValues { !it.modelControl && (!it.modelScoped || it.modelId == modelId) }
            // Cloud-only drafts may deliberately have no local catalog owner; retain their existing
            // local selection behavior without writing a default for an unrelated account.
            _draftControlSelection.value = owner?.let { DraftControlSelection(it, retained + ("model" to choice)) }
            _selectedModelId.value = modelId
            store.currentConversation.updateFocusedConversation(chat.id) { it.copy(modelId = modelId) }
            if (owner != null) persistDraftControlDefault(owner, "model", choice)
            return
        }
        activeKey?.takeIf { it.conversationId == chat.id }?.let { retirePromotedControl(it, null) }
        if (policy.modelMutationStrategy == ModelMutationStrategy.CLAUDE_CONFIGURE) {
            val owner = claudeInteractionOwner(chat.id) ?: return
            configureClaude(owner, chat.id, buildJsonObject { put("model", modelId) }) { result ->
                if (claudeInteractionOwner(chat.id) === owner) {
                    result.onFailure { store.conversationError.value = it.message }
                }
            }
            return
        }
        val owner = focus?.takeIf { it.key.conversationId == chat.id && isCurrentFocus(it) } ?: return
        val key = owner.key
        val useDshOwner = policy.modelMutationStrategy == ModelMutationStrategy.DSH_OWNER
        fun dshOwner() = lastSnapshot.value?.takeIf { it.key == key }?.dshControlOwner()
        val nativeDshOwner = if (useDshOwner) dshOwner() else null
        val patch = if (useDshOwner) dshModelMutation(modelId, nativeDshOwner) ?: return
            else buildJsonObject { put("model", modelId) }
        fun stillCurrent() = isCurrentFocus(owner) && (!useDshOwner || nativeDshOwner == dshOwner())
        scope.launch {
            if (!stillCurrent()) return@launch
            client.setConfig(key, patch, headersForSession(key), mayDispatch = ::stillCurrent,
                persistDefault = !chat.isCloud && com.agclio.data.preferences.ChatDisplayPrefs.quickControlPersistence.value ==
                    com.agclio.data.preferences.QuickControlPersistenceMode.PERSIST_DEFAULTS).onSuccess {
                if (stillCurrent() && !useDshOwner) _selectedModelId.value = modelId
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (stillCurrent()) store.conversationError.value = err.message ?: "Failed to update model"
            }
        }
    }

    override fun startNewChat() {
        startNewDraft()
    }

    fun startNewDraft(
        workspace: String = "",
        acpProvider: String? = null,
        modelId: String? = null,
    ) {
        releaseAbandonedAcpPreview()
        detach()
        draftPanelPromotion = null
        if (policy.resetSelectedModelOnNewDraft || provider == ProviderId.CODEX || !modelId.isNullOrBlank()) _selectedModelId.value = modelId.orEmpty()
        val id = "${provider.wire}-new-${UUID.randomUUID()}"
        draftId = id
        _draftControlSelection.value = null
        val initialDirectory = workspace.ifBlank {
            // Null runtime is a remote route (including direct remote DSH), not an Android path.
            val localRuntime = selectedRuntimeIntent()
            attachmentContext?.let { app ->
                localRuntime?.let { RuntimeEnvironments.defaultUserWorkDirectory(app) }
            }.orEmpty()
        }
        store.currentConversation.value = newSessionDraft(id, provider, kind, initialDirectory,
            _selectedModelId.value, acpProvider)
        if (!modelId.isNullOrBlank() && provider != ProviderId.ACP) {
            draftControlOwner(id)?.let { owner ->
                _draftControlSelection.value = DraftControlSelection(owner, mapOf(
                    "model" to DraftControlChoice(modelId, JsonPrimitive(modelId), modelId, modelControl = true, modelScoped = false)
                ))
            }
        }
        clearProjection()
        _isLoadingConversation.value = false
        store.conversationError.value = null
    }

    fun isDraft(id: String): Boolean = id == draftId

    fun selectDraftWorkspace(id: String, workspace: String): Boolean {
        if (!isDraft(id) || currentConversation.value?.id != id) return false
        if (currentConversation.value?.workspaceUri != workspace) releaseAbandonedAcpPreview()
        if (provider == ProviderId.AGY) agyCloudDraftOwner = null
        store.currentConversation.updateFocusedConversation(id) {
            val local = it.withDraftWorkspace(workspace)
            if ((policy.clearCloudProjectOnLocalWorkspaceSelect || provider == ProviderId.AGY) && it.isCloud)
                local.copy(cloudProjectId = null) else local
        }
        return true
    }

    override fun selectConversation(id: String) {
        if (currentConversation.value?.id != id) releaseAbandonedAcpPreview()
        val cloudResumeHint = provider == ProviderId.AGY &&
            (currentConversation.value?.takeIf { it.id == id }?.isCloud == true ||
                conversations.value.any { it.id == id && it.isCloud })
        val route = currentRoute()
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        val owner = selectFocus(key, route)
        _isLoadingConversation.value = true
        store.conversationError.value = null
        store.currentConversation.value = conversations.value
            .takeIf { catalogRoute?.let(::isCurrentRoute) == true }?.firstOrNull { it.id == id }
            ?: unresolvedSessionConversation(id, provider, kind)

        if (!policy.attachStreamAfterResume) attachStream(owner)
        scope.launch {
            if (!isCurrentFocus(owner)) return@launch
            val local = !AuthPreferences.isRemoteEndpoint()
            val readCached = local && policy.readCachedSnapshotLocally
            val windowedHistory = canWindowFocusedHistory(owner)
            runCatching {
                if (readCached) {
                    client.snapshot(key, extraHeaders = headersForSession(key), historyWindow = windowedHistory).getOrThrow()
                } else {
                    val headers = sessionCommandHeaders(key.conversationId, start = !local)
                    if (!isCurrentFocus(owner)) return@launch
                    (if (policy.resumeEnsuresConnected) resumeAcp(owner, headers)
                    else client.resumeSession(key, params = buildJsonObject {
                        if (cloudResumeHint) put("cloud", true)
                    }, extraHeaders = headers, historyWindow = windowedHistory)).getOrThrow()
                }
            }.recoverCatching { failure ->
                if (failure is CancellationException) throw failure
                if (!local || readCached) throw failure
                client.snapshot(key, extraHeaders = headersForSession(key), historyWindow = windowedHistory).getOrThrow()
            }
                .onSuccess { snap ->
                    if (isCurrentFocus(owner) && snap.key == owner.key) {
                        applyFocusedSnapshot(owner, snap) {
                            stream?.snapshot?.value?.takeIf { it.key == owner.key }?.bridgeEpoch
                                ?.let { it != snap.bridgeEpoch } != true
                        }
                        if (!isCurrentFocus(owner)) return@onSuccess
                        if (policy.refreshCapabilitiesAfterResumeOrCreate) refreshCapabilities()
                        if (policy.attachStreamAfterResume) attachStream(owner)
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentFocus(owner)) store.conversationError.value = err.message
                }
            if (isCurrentFocus(owner)) _isLoadingConversation.value = false
        }
    }

    // The existing native owner and filesystem identity are prerequisites.
    // Direct/remote hosts without a durable host identity cannot silently replay
    // after a process restart; normal online sends and durable draft recovery remain.
    private fun outboxBinding(requireTransport:Boolean=true): NativeOutboxBinding? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        val app=attachmentContext ?: return null
        val owner=focus ?: return null
        if(requireTransport && !isCurrentFocus(owner))return null
        val route=currentRoute()
        if(owner.route.profile!=route.profile || owner.route.scope!=route.scope || route.scope.startsWith("dsh-direct:"))return null
        val snap=lastSnapshot.value?.takeIf { it.key==owner.key } ?: return null
        val runtime=snap.canonicalMeta.runtimeId?.takeIf(String::isNotBlank) ?: return null
        val home=com.agclio.data.local.RustPublicServices.memoryScope(runtime)
        if(!home.startsWith("session:local:") || !Regex(":true:[0-9]+:[0-9]+$").containsMatchIn(home))return null
        val hostPath=runCatching { app.filesDir.canonicalPath }.getOrNull() ?: return null
        val digest=outboxDigest(listOf(hostPath,home,owner.key.profile,owner.key.provider.wire,owner.key.conversationId))
        return NativeOutboxBinding(owner.key,runtime,digest) {
            focus===owner && (!requireTransport || isCurrentFocus(owner)) && !AuthPreferences.isRemoteEndpoint() &&
                currentRoute().let{it.profile==owner.route.profile && it.scope==owner.route.scope} &&
                com.agclio.data.local.RustPublicServices.memoryScope(runtime)==home &&
                lastSnapshot.value?.let { it.key==owner.key && it.canonicalMeta.runtimeId==runtime }==true
        }
    }
    private val offlineControllerDelegate = lazy {
        attachmentContext?.let { NativeOutboxController(it.applicationContext,client,scope,{outboxBinding(true)},{outboxBinding(false)},prepareChatHost) }
    }
    private val offlineController by offlineControllerDelegate
    private data class OutboxPresenceOwner(val focus: Focus, val runtime: String?, val epoch: Long)
    private val outboxPresence = NativeOutboxPresenceProbe<OutboxPresenceOwner>(scope,
        scan = {
            withContext(Dispatchers.IO) {
                runCatching {
                    attachmentContext?.let { context ->
                        TurnOutbox.hasRows(java.io.File(context.noBackupFilesDir, "native-turn-outbox/v1"))
                    } == true
                }.getOrDefault(false)
            }
        },
        onPresent = { owner ->
            if (isCurrentFocus(owner.focus) && lastSnapshot.value?.let { snap ->
                    snap.key == owner.focus.key && snap.canonicalMeta.runtimeId == owner.runtime && snap.bridgeEpoch == owner.epoch
                } == true) {
                offlineController?.refreshAndDrain()
            }
        }
    )
    private fun refreshSnapshotOutbox(snap: SessionSnapshot) {
        if (offlineControllerDelegate.isInitialized()) {
            outboxPresence.clear()
            offlineController?.refreshAndDrain()
        } else if (attachmentContext != null) {
            val owner = focus?.takeIf { it.key == snap.key && isCurrentFocus(it) } ?: return
            outboxPresence.request(OutboxPresenceOwner(owner, snap.canonicalMeta.runtimeId, snap.bridgeEpoch))
        }
    }
    private val emptyOutbox=MutableStateFlow<List<OfflineOutboxEntry>>(emptyList())
    val offlineOutbox: StateFlow<List<OfflineOutboxEntry>>
        get()=offlineController?.rows ?: emptyOutbox.asStateFlow()
    private val emptyOutboxError=MutableStateFlow<String?>(null)
    val offlineOutboxError: StateFlow<String?> get()=offlineController?.storageError ?: emptyOutboxError.asStateFlow()
    // Presentation-only observation, with live admission retained at actual send.
    fun observeOfflineQueueAvailable(key: SessionKey): Flow<Boolean> = observeNativeOutboxAvailable(
        lastSnapshot, com.agclio.data.local.LocalServerManager.rustHostStatus, key,
        verify = { outboxBinding(false)?.let { it.key == key && !isDraft(key.conversationId) && it.isCurrent() } == true },
    )

    fun canQueueOffline(conversationId:String):Boolean = outboxBinding(false)?.let {
        it.key.conversationId==conversationId && !isDraft(conversationId) && it.isCurrent()
    }==true
    suspend fun acknowledgeOfflineEditorTransfer(id:String):Boolean = offlineController?.acknowledgeTransfer(id) ?: false
    fun refreshOfflineOutbox() { offlineController?.refreshAndDrain() }
    suspend fun retryOfflineIntent(id:String):Boolean = offlineController?.retry(id) ?: false
    suspend fun cancelOfflineIntent(id:String):Boolean = offlineController?.cancel(id) ?: false

    private val voiceRoutes=ConcurrentHashMap<String,Route>()
    fun allocateVoiceTurn():String {val id=UUID.randomUUID().toString();voiceRoutes.entries.removeIf{!isCurrentRoute(it.value)};voiceRoutes[id]=currentRoute();return id}
    suspend fun readVoiceTurn(transactionId:String,afterRevision:Long?):Result<VoiceTurnStatus>{
        val route=voiceRoutes[transactionId]?:return Result.failure(IllegalStateException("Voice transaction closed"))
        return client.voiceTurn(route.profile,transactionId,afterRevision){isCurrentRoute(route)}
    }
    suspend fun finishVoiceTurn(transactionId:String,cancel:Boolean):Result<Unit>{
        val route=voiceRoutes[transactionId]?:return Result.success(Unit)
        if(!cancel)voiceRoutes.remove(transactionId,route)
        if(!isCurrentRoute(route))return Result.failure(IllegalStateException("Original voice route changed"))
        return client.finishVoiceTurn(route.profile,transactionId,cancel){isCurrentRoute(route)}
    }

    override fun sendMessageWithReceipt(
        content: String,
        onNotSent: (String) -> Unit,
        onAccepted: (String) -> Unit,
    ): Boolean = sendMessageWithAttachments(
        content = content,
        attachments = emptyList(),
        onNotSent = onNotSent,
        onAccepted = onAccepted,
    )

    fun sendMessageWithAttachments(
        content: String,
        attachments: List<ChatAttachment>,
        conversationId: String? = null,
        deliveryMode: String? = null,
        onNotSent: (String) -> Unit = {},
        onAccepted: (String) -> Unit = {},
        voiceTxnId:String?=null,
        onVoiceBound:(String)->Unit={},
        submissionTxnId: String? = null,
        onNativeDispatch: () -> Boolean = { true },
        onNativeBound: (String) -> Unit = {},
        onNativeAccepted: () -> Unit = {},
        onNativeUnsettled: () -> Unit = {},
        onUnconfirmed: (String) -> Unit = {},
        nativeSlashName: String? = null,
        memoryExtraction: JsonObject? = null,
        memoryRecall: JsonObject? = null,
        queueOffline: Boolean = false,
        onQueued: (String) -> Boolean = { false },
        queueDisplayText:String = "",
        globalContext: JsonObject? = null,
        expectedTurnId: String? = null,
    ): Boolean {
        val text = if (nativeSlashName == null) content.trim() else content
        if (text.isEmpty() && attachments.isEmpty()) return false
        val route = currentRoute()
        if(voiceTxnId!=null&&voiceRoutes[voiceTxnId]?.let{!isCurrentRoute(it)||it.profile!=route.profile||it.scope!=route.scope}!=false)return false
        val profile = route.profile
        val originalFocus = focus
        val focused = currentConversation.value?.takeIf { it.toProviderId() == provider }
        policy.rejectCloudSendMessage?.let { cloudError ->
            val target = if (conversationId.isNullOrBlank() || focused?.id == conversationId) focused
                else _conversations.value.takeIf { catalogRoute?.let(::isCurrentRoute) == true }
                    ?.firstOrNull { it.id == conversationId }
            // The server has a cloud workspace catalog, not a cloud turn route.
            if (target?.isCloud == true) {
                onNotSent(cloudError)
                return false
            }
        }
        val currentKey = activeKey?.takeIf { it.profile == profile && it.conversationId == focused?.id }
        if (!queueOffline && conversationId.isNullOrBlank() && currentKey == null &&
            focused?.id?.let(::isDraft) != true) {
            onNotSent("当前会话尚未就绪，请重新选择或新建对话后再发送。")
            return false
        }
        val claudeDraft = focused?.takeIf {
            policy.supportsDraftOptionsMap && currentKey == null && isDraft(it.id) &&
                (conversationId.isNullOrBlank() || it.id == conversationId)
        }
        val claudeModel = _selectedModelId.value
        val firstTurnOwner = draftControlOwner(focused?.id)
        val firstTurnModel = claudeModel.ifBlank { focused?.modelId.orEmpty() }
        val firstTurnSelection = _draftControlSelection.value?.takeIf {
            it.owner == firstTurnOwner && (conversationId.isNullOrBlank() || conversationId == firstTurnOwner?.conversationId)
        }
        val firstTurnValues = firstTurnSelection?.forModel(firstTurnModel).orEmpty()
        val claudeOptions = if (policy.useDraftOptionsForTurnParams) {
            val target = if (conversationId.isNullOrBlank() || focused?.id == conversationId) focused
                else _conversations.value.takeIf { catalogRoute?.let(::isCurrentRoute) == true }
                    ?.firstOrNull { it.id == conversationId }
            claudeTurnParams(target, claudeModel.takeIf { target != null && target === focused },
                _claudeDraftOptions.value.takeIf { claudeDraft != null }.orEmpty())
        } else JsonObject(emptyMap())
        if(queueOffline){
            val first = draftPanelPromotion?.takeIf { it.nativeKey == currentKey }?.firstTurn
            if (first?.receipt?.requiresOnlineResolution(submissionTxnId) == true) {
                onNotSent("Resolve the first native turn before queuing an offline message.")
                return false
            }
            // Only real native sessions can use automatic deferred dispatch. A
            // draft must first obtain its authoritative native conversation ID.
            val binding=outboxBinding(false)?.takeIf{
                (conversationId.isNullOrBlank() || conversationId==it.key.conversationId) &&
                    focused?.id==it.key.conversationId && !isDraft(it.key.conversationId)
            }
            val controller=offlineController
            if(binding==null || controller==null || voiceTxnId!=null || nativeSlashName!=null) {
                onNotSent("Offline queue requires an owned native conversation")
                return false
            }
            val intent=submissionTxnId ?: run {
                onNotSent("离线发送缺少提交标识，请重试。")
                return false
            }
            val composer=buildJsonObject {
                put("firstTurn",false)
                globalContext?.let { put("globalContext", it) }
                if(policy.attachComposerWorkspaceFields){
                    focused?.workspaceUri?.takeIf(String::isNotBlank)?.let{put("workspaceUri",it)}
                    focused?.cloudProjectId?.takeIf(String::isNotBlank)?.let{put("projectId",it)}
                }
            }
            val options=if(policy.useDraftOptionsForTurnParams)claudeOptions
                else turnConfigParams(_selectedModelId.value)
            val params=JsonObject(options+("agclioComposer" to composer)+
                (memoryExtraction?.let{mapOf("agclioMemoryExtraction" to it)}.orEmpty()))
            scope.launch {
                try {
                    controller.enqueue(binding,intent,text,attachments,params,deliveryMode,queueDisplayText)
                } catch(cancelled:CancellationException){throw cancelled}
                catch(failure:Exception){
                    onNotSent(failure.message ?: "Offline message could not be stored")
                    return@launch
                }
                // Once the journal owns this intent, never report it as unsent
                // because draft-transfer acknowledgement or wake failed. Recover
                // the editor transfer from the visible local row next time.
                try {
                    if(onQueued(intent)) controller.acknowledgeTransfer(intent)
                } catch(cancelled:CancellationException){throw cancelled}
                catch(_:Exception){ /* durable pending row is retained */ }
                controller.refreshAndDrain()
            }
            return true
        }
        val pendingDraft = focused?.id?.takeIf { isDraft(it) && (conversationId.isNullOrBlank() || conversationId == it) }
        val cloudOwner = if (pendingDraft != null) draftAgyCloudOwner(focused) else null
        if (pendingDraft != null && focused?.isCloud == true && provider == ProviderId.AGY && cloudOwner == null) {
            onNotSent("The cloud project selection has no native owner. Please select the cloud project again.")
            return false
        }
        val creationRuntime = if(pendingDraft!=null)cloudOwner?.runtimeId ?: selectedRuntimeIntent() else null
        if (pendingDraft != null && !draftSends.add(pendingDraft)) {
            onNotSent("首条消息正在发送中，请稍候。")
            return false
        }
        val nativeAccepted = java.util.concurrent.atomic.AtomicBoolean(false)
        val clientTxnId = voiceTxnId ?: submissionTxnId ?: java.util.UUID.randomUUID().toString()
        val echoId = localDelivery.owner(submissionTxnId, focused)?.message?.renderClientId
            // Codex echoes this exact editor intent even when no optimistic row is displayed.
            ?: submissionTxnId?.takeIf { provider == ProviderId.CODEX }
        var stagedResourceTxn: String? = null
        suspend fun releasePendingCopies() {
            val txn = stagedResourceTxn ?: return
            stagedResourceTxn = null
            attachmentContext?.let { app -> withContext(NonCancellable + Dispatchers.IO) {
                // Abort only this temporary hold, not the accepted native ownership or physical file.
                runCatching { com.agclio.data.files.AttachedFiles.releaseOutboxCopies(app, txn) }
            } }
        }
        suspend fun confirmNative() {
            if (nativeAccepted.compareAndSet(false, true)) {
                localDelivery.finish(submissionTxnId, MessageDeliveryFeedback.Accepted)
                handoffLocalStartup(submissionTxnId)
                if (provider == ProviderId.AGY) lastSnapshot.value?.let { localDelivery.reconcileAgy(it, currentConversation.value) }
                if (provider == ProviderId.ACP) lastSnapshot.value?.let { localDelivery.reconcileAgyAcp(it, currentConversation.value) }
                releasePendingCopies()
                onNativeAccepted()
            }
        }
        suspend fun reportNotSent(message: String) {
            localDelivery.finish(submissionTxnId, MessageDeliveryFeedback.NotSent())
            releasePendingCopies()
            onNotSent(message)
        }
        fun reportUnconfirmed(message: String) {
            localDelivery.finish(submissionTxnId, MessageDeliveryFeedback.Unconfirmed)
            onUnconfirmed(message)
        }
        val sending = scope.launch {
            fun sameFocus() = focus === originalFocus && currentConversation.value.let { current ->
                current?.id == focused?.id && current?.workspaceUri == focused?.workspaceUri &&
                    current?.workingDirectory == focused?.workingDirectory &&
                    current?.cloudProjectId == focused?.cloudProjectId &&
                    current?.acpProvider == focused?.acpProvider
            }
            if (!isCurrentRoute(route)) {
                reportNotSent("The active storage profile changed")
                return@launch
            }
            val headers = try {
                prepareChatHost?.invoke()
                if (!isCurrentRoute(route) || (pendingDraft != null && !sameFocus())) {
                    reportNotSent("The active conversation changed before sending")
                    return@launch
                }
                sessionCommandHeaders(conversationId?.takeIf { it.isNotBlank() && claudeDraft == null }
                    ?: currentKey?.conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportNotSent(failure.message ?: "Local service could not start")
                return@launch
            }
            if (!isCurrentRoute(route) || (conversationId.isNullOrBlank() && !sameFocus()) || (pendingDraft != null && !sameFocus())) {
                reportNotSent("The active conversation changed before sending")
                return@launch
            }
            val explicitKey = conversationId?.takeIf {
                it.isNotBlank() && claudeDraft == null && (!policy.ignoreDraftIdAsExplicitKey || !isDraft(it))
            }?.let {
                SessionKey(profile = profile, provider = provider, conversationId = it)
            }
            val sessionAttachments = withContext(Dispatchers.IO) {
                val native = attachmentContext?.let { com.agclio.data.files.AttachedFiles.nativeMediaForSend(it, attachments) }
                    ?: attachments
                native.map { it.toSessionAttachment() }
            }
            val physicalKeys = attachmentContext?.let { app -> withContext(Dispatchers.IO) {
                com.agclio.data.files.AttachedFiles.prepareHostResourceKeys(app, attachments, AuthPreferences.isRemoteEndpoint())
            } }.orEmpty()
            // The direct send uses the existing temporary resource index, not the offline delivery journal.
            // An uncertain native receipt retains this exact lease and the scoped editor intent for inspection.
            if (submissionTxnId != null && attachments.isNotEmpty()) {
                val app = attachmentContext
                if (app == null) {
                    reportNotSent("Pending attachment storage unavailable")
                    return@launch
                }
                val txn = "composer-$submissionTxnId"
                stagedResourceTxn = txn
                try {
                    withContext(Dispatchers.IO) {
                        com.agclio.data.files.AttachedFiles.stageCopies(app,
                            com.agclio.data.files.AttachedFiles.ResourceOwner("composer:${route.scope}", profile, provider.wire, focused?.id.orEmpty()),
                            txn, attachments)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportNotSent(failure.message ?: "Pending attachments could not be retained")
                    return@launch
                }
            }
            if (!isCurrentRoute(route) || (conversationId.isNullOrBlank() && !sameFocus()) || (pendingDraft != null && !sameFocus())) {
                reportNotSent("The active conversation changed before sending")
                return@launch
            }
            if (!onNativeDispatch()) {
                reportNotSent("Pending input could not be saved")
                return@launch
            }
            fun JsonObject.withHostResources(): JsonObject = if (physicalKeys.isEmpty()) this else JsonObject(this +
                ("hostResourceKeys" to kotlinx.serialization.json.JsonArray(physicalKeys.map { JsonPrimitive(it) })))
            suspend fun releasePhysicalHolds() {
                attachmentContext?.let { app -> withContext(NonCancellable + Dispatchers.IO) {
                    com.agclio.data.files.AttachedFiles.acceptedHostCopies(app, attachments)
                } }
            }
            val existing = explicitKey ?: currentKey
            val historyOwner = focus?.takeIf { existing == it.key && isCurrentFocus(it) }
            if (historyOwner != null && !restoreFocusedHistory(historyOwner)) {
                reportNotSent("Could not restore the complete conversation before sending")
                return@launch
            }
            fun JsonObject.withComposer(firstTurn: Boolean = existing == null): JsonObject {
                val composer = buildJsonObject {
                    put("firstTurn", firstTurn)
                    globalContext?.let { put("globalContext", it) }
                    nativeSlashName?.let { put("nativeName", it) }
                    memoryRecall?.takeIf { voiceTxnId == null && nativeSlashName == null }?.let { put("memoryRecall", it) }
                    if (policy.attachComposerWorkspaceFields) {
                        focused?.workspaceUri?.takeIf(String::isNotBlank)?.let { put("workspaceUri", it) }
                        focused?.cloudProjectId?.takeIf(String::isNotBlank)?.let { put("projectId", it) }
                    }
                }
                return JsonObject(this + ("agclioComposer" to composer) +
                    (memoryExtraction?.takeIf { voiceTxnId == null && nativeSlashName == null }
                        ?.let { mapOf("agclioMemoryExtraction" to it) }.orEmpty()))
            }
            if (existing != null && focus?.key == existing) reconnectFocus()?.let(::attachStream)
            val key = existing ?: run {
                val requestedCwd = draftCwd(focused)
                val providerId = focused?.acpProvider?.takeIf(String::isNotBlank)
                if (creationRuntime != (draftAgyCloudOwner(focused)?.runtimeId ?: selectedRuntimeIntent()) ||
                    cloudOwner != draftAgyCloudOwner(focused) || !isCurrentRoute(route) || !sameFocus()) {
                    reportNotSent("The active execution environment changed")
                    return@launch
                }
                if (firstTurnSelection != null && !firstTurnSelection.owner.matchesFirstSend(draftControlOwner(focused?.id))) {
                    reportNotSent("The account or execution environment changed. Review the selected chat controls.")
                    return@launch
                }
                // Freeze the known physical alias before native creation. The
                // returned cwd may use the guest mount spelling of the same
                // directory; don't do filesystem mapping during Compose reads.
                val guestPrivateCwd = requestedCwd?.startsWith("/@agclio-guest/") == true
                val runtimeCwd = if (!AuthPreferences.isRemoteEndpoint() &&
                    requestedCwd != null && creationRuntime != null &&
                    (guestPrivateCwd || firstTurnValues.isNotEmpty())) {
                    attachmentContext?.let { app -> withContext(Dispatchers.IO) {
                        fun mapped() = RuntimeEnvironments.byId(app, creationRuntime)?.let { runtime ->
                            RuntimeEnvironments.projectPathForRuntime(app, runtime, requestedCwd)
                        }
                        // Optional presentation equivalence is not a new
                        // preflight for an otherwise valid native submission.
                        if (guestPrivateCwd) mapped() else runCatching { mapped() }.getOrNull()
                    } }
                } else null
                // Explorer guest-private identities embed the original distro/HOME.
                // Only the already-bound native creation runtime can resolve them.
                val resolvedCwd = if (guestPrivateCwd) runtimeCwd ?: requestedCwd else requestedCwd
                if (creationRuntime != (draftAgyCloudOwner(focused)?.runtimeId ?: selectedRuntimeIntent()) ||
                    cloudOwner != draftAgyCloudOwner(focused) || !isCurrentRoute(route) || !sameFocus()) {
                    reportNotSent("The active execution environment changed")
                    return@launch
                }
                val draftParams = draftCreateParams(provider, firstTurnModel,
                    resolvedCwd, providerId, focused, cloudOwner)
                    .withDraftNativeControls(firstTurnValues)
                    .let { params ->
                        if (policy.attachAcpDraftReceiptOnCreate && focused != null && isDraft(focused.id) &&
                            !creationRuntime.isNullOrBlank() && resolvedCwd?.startsWith("/") == true)
                            params.withAcpDraftReceipt(focused.id, preview = false)
                        else params
                    }
                val createParams = if (claudeDraft == null) draftParams else JsonObject(
                    draftParams + ("conversationId" to JsonPrimitive(claudeDraft.id.removePrefix("claude-new-"))),
                )
                val created = client.createSession(
                    profile = profile,
                    provider = provider,
                    params = createParams,
                    extraHeaders = headers.filterKeys { !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true) || route.scope.startsWith("dsh-direct:") },
                    runtimeId = creationRuntime,
                ).getOrElse { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route)) {
                        val message = err.message ?: "Failed to create session"
                        reportNotSent(message)
                    }
                    return@launch
                }
                if (cloudOwner != null && (created.canonicalCloudProjectId() != focused?.cloudProjectId ||
                    created.canonicalMeta.providerPresentation?.cloudAccount != cloudOwner.account)) {
                    reportNotSent("Native Cloud did not confirm the selected project and account; no message was sent.")
                    return@launch
                }
                val handoff = if (created.key.profile == route.profile && created.key.provider == provider &&
                    (claudeDraft == null || created.key.conversationId == claudeDraft.id.removePrefix("claude-new-"))) {
                    onNativeBound(created.key.conversationId)
                    localDelivery.bind(submissionTxnId, focused, created.key.conversationId)?.let { id ->
                        focused?.let { FirstPromptHandoff(it.id, created.key.conversationId, id) }
                    }
                } else null
                if (!isCurrentRoute(route)) {
                    reportNotSent("连接已切换，消息未发送。")
                    return@launch
                }
                if (!sameFocus()) {
                    reportNotSent("The active conversation changed before sending")
                    return@launch
                }
                if (created.key.profile != route.profile || created.key.provider != provider) {
                    reportNotSent("会话归属已变化，消息未发送。")
                    return@launch
                }
                if (claudeDraft != null) {
                    if (created.key.conversationId != claudeDraft.id.removePrefix("claude-new-")) {
                        reportNotSent("Claude returned a different native conversation")
                        return@launch
                    }
                    _claudeDraftOptions.value = emptyMap()
                }
                draftId = null
                agyCloudDraftOwner = null
                acpPreview = null
                draftPanelPromotion = firstTurnOwner?.let { owner ->
                    val frozen = firstTurnSelection?.takeIf { firstTurnValues.isNotEmpty() }
                        ?.let { FrozenFirstTurn(it, firstTurnModel, firstTurnValues, FirstNativeDraftReceipt(clientTxnId),
                            created.configOptions.associate { option -> option.id to option.value },
                            created.bridgeEpoch, created.nativeTerminalReceipt()) }
                    DraftPanelPromotion(owner, created.key, runtimeCwd, frozen)
                }
                val owner = selectFocus(created.key, route)
                if(voiceTxnId!=null)onVoiceBound(created.key.conversationId)
                val promotedConversation = promoteSessionDraft(created, provider, kind, focused,
                    firstTurnModel, text, attachments.firstOrNull()?.name).copy(firstPromptHandoff = handoff)
                store.currentConversation.value = promotedConversation
                upsertCatalogConversation(promotedConversation, route, created.canonicalMeta.runtimeId ?: creationRuntime)
                attachStream(owner)
                applySnapshot(created)
                if (policy.refreshCapabilitiesAfterResumeOrCreate) refreshCapabilities()
                created.key
            }

            if(voiceTxnId!=null)onVoiceBound(key.conversationId)
            val promoted = draftPanelPromotion?.takeIf { it.nativeKey == key }
            val frozen = promoted?.firstTurn
            fun ownsFrozenControls(): Boolean = promoted != null && isDraftControlPromotion(promoted.owner, key.conversationId)
            val retry = if (existing != null && frozen != null) {
                val activeNativeTurnConfirmed = provider == ProviderId.CODEX &&
                    currentKey == key && focus?.let { it.key == key && isCurrentFocus(it) } == true &&
                    lastSnapshot.value?.let { snapshot ->
                        snapshot.key == key && snapshot.bridgeEpoch == frozen.initialEpoch &&
                            (snapshot.runState.phase == RunPhase.RUNNING || snapshot.runState.phase == RunPhase.WAITING_APPROVAL) &&
                            !snapshot.runState.activeTurnId.isNullOrBlank()
                    } == true
                when (frozen.receipt.claim(clientTxnId, ownsFrozenControls(), activeNativeTurnConfirmed)) {
                    FirstNativeDraftReceipt.Claim.RETRY -> frozen
                    FirstNativeDraftReceipt.Claim.NEXT_TURN -> null
                    FirstNativeDraftReceipt.Claim.SCOPE_CHANGED -> {
                        reportNotSent("The draft control scope changed. Review the selected chat controls.")
                        return@launch
                    }
                    FirstNativeDraftReceipt.Claim.IN_FLIGHT -> {
                        reportNotSent("The first native turn is still being submitted.")
                        return@launch
                    }
                    FirstNativeDraftReceipt.Claim.UNCONFIRMED -> {
                        reportUnconfirmed("The first native submission is unconfirmed. Check the conversation before trying again.")
                        return@launch
                    }
                }
            } else null
            val attempt = retry ?: frozen.takeIf { existing == null }
            val sendingFirstTurn = existing == null || retry != null
            val turnModel = retry?.model ?: if (existing == null) firstTurnModel else _selectedModelId.value
            val controlsToSend = retry?.values ?: firstTurnValues.takeIf { existing == null }.orEmpty()
            localDelivery.markNativeSend(submissionTxnId, key, lastSnapshot.value)
            val result = try {
                client.sendTurn(
                    key = key,
                    input = JsonPrimitive(text),
                    attachments = sessionAttachments,
                    params = (if (policy.useDraftOptionsForTurnParams) claudeOptions
                        else turnConfigParams(turnModel))
                        .withDraftNativeControls(controlsToSend).withNativeDeliveryId(provider, echoId,
                            rustOwnedClientTxnId = clientTxnId.takeUnless { AuthPreferences.isRemoteEndpoint() || policy.isDirectRoute(route.scope) })
                        .withHostResources().withComposer(sendingFirstTurn)
                        .let { params -> if (expectedTurnId == null || provider !in setOf(ProviderId.CODEX, ProviderId.ACP) || deliveryMode != "steer") params
                            else JsonObject(params + ("expectedTurnId" to JsonPrimitive(expectedTurnId))) }
                        .let { params -> if (voiceTxnId == null) params else JsonObject(params + ("agclioVoiceTxn" to JsonPrimitive(voiceTxnId))) },
                    clientTxnId = clientTxnId,
                    deliveryMode = deliveryMode,
                    extraHeaders = if(policy.isDirectRoute(route.scope))headers else headers.filterKeys { !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true) },
                    mayDispatch = { isCurrentRoute(route) && (attempt == null || ownsFrozenControls()) &&
                        (!policy.requireFocusedSessionOnImplicitSend || explicitKey != null || focus?.let { it.key == key && isCurrentFocus(it) } == true) },
                )
            } catch (failure: Exception) {
                // Cancellation/transport failure is not evidence of non-dispatch.
                attempt?.receipt?.settle(clientTxnId, accepted = false, definitivelyUnsent = false)
                throw failure
            }
            val notAccepted = (result.exceptionOrNull() as? SessionCommandFailure)?.notAccepted == true
            attempt?.receipt?.settle(clientTxnId, accepted = result.isSuccess, definitivelyUnsent = notAccepted)
            result.onSuccess {
                val completedSelection = retry?.selection ?: firstTurnSelection.takeIf { existing == null }
                if (completedSelection != null && promoted?.firstTurn == null &&
                    _draftControlSelection.value == completedSelection) {
                    _draftControlSelection.value = null
                }
                confirmNative()
                releasePhysicalHolds()
                if (isCurrentRoute(route)) {
                    onAccepted(key.conversationId)
                    if (existing == null) refreshSessions()
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentRoute(route)) return@onFailure
                val msg = err.message ?: "Failed to send message"
                if (focus?.let { it === originalFocus && it.key == key } == true) store.conversationError.value = msg
                if (notAccepted) {
                    retirePromotedControl(key, null)
                    reportNotSent(msg)
                } else reportUnconfirmed(msg)
            }
        }
        sending.invokeOnCompletion {
            if (pendingDraft != null) draftSends.remove(pendingDraft)
            if (!nativeAccepted.get()) {
                localDelivery.finish(submissionTxnId, MessageDeliveryFeedback.Unconfirmed, ifPending = true)
                onNativeUnsettled()
            }
        }
        return true
    }

    override fun stopStreaming() {
        val owner = focus?.takeIf(::isCurrentFocus) ?: return
        scope.launch {
            client.cancelTurn(owner.key, extraHeaders = headersForSession(owner.key), mayDispatch = { isCurrentFocus(owner) })
        }
    }

    override fun stopStreaming(conversation: Conversation) {
        val route = currentRoute()
        val key = SessionKey(
            profile = route.profile,
            provider = conversation.toProviderId(),
            conversationId = conversation.id,
        )
        scope.launch {
            client.cancelTurn(key, extraHeaders = headersForSession(key), mayDispatch = { isCurrentRoute(route) })
        }
    }

    /** Bind a history-row command to its catalog or focused route, not the later focus. */
    fun prepareHistoryStop(conversation: Conversation, beforeDispatch: () -> Boolean): (() -> Unit)? {
        if (conversation.toProviderId() != provider || conversation.id.isBlank()) return null
        val route = catalogRoute?.takeIf {
            isCurrentRoute(it) && conversations.value.any { row -> row === conversation }
        } ?: focus?.takeIf {
            isCurrentFocus(it) && it.key.conversationId == conversation.id &&
                currentConversation.value === conversation
        }?.route ?: return null
        val key = SessionKey(route.profile, provider, conversation.id)
        return {
            if (isCurrentRoute(route)) {
                scope.launch {
                    if (isCurrentRoute(route) && beforeDispatch()) {
                        client.cancelTurn(key, headersForSession(key), mayDispatch = { isCurrentRoute(route) })
                    }
                }
            }
        }
    }

    fun respondCurrentApproval(
        conversationId: String,
        approval: ApprovalItem,
        result: JsonElement? = null,
        error: JsonElement? = null,
        onAccepted: () -> Unit = {},
        onFailure: (String) -> Unit = {},
    ): Boolean {
        val owner = focus?.takeIf { it.key.conversationId == conversationId } ?: return false
        val observed = lastSnapshot.value?.takeIf { it.key == owner.key } ?: return false
        fun responseScopeCurrent(): Boolean = isCurrentFocus(owner) &&
            lastSnapshot.value?.sameInteractionScope(observed) == true
        fun stillCurrent(): Boolean = responseScopeCurrent() && ownsPendingApproval(conversationId, approval)
        if (!stillCurrent()) return false
        scope.launch {
            if (!stillCurrent()) return@launch
            client.respondApproval(
                key = owner.key,
                requestId = approval.requestId,
                result = result,
                error = error,
                extraHeaders = headersForSession(owner.key),
                mayDispatch = ::stillCurrent,
            ).onSuccess { if (responseScopeCurrent()) onAccepted() }.onFailure { err ->
                if (err is CancellationException) throw err
                if (responseScopeCurrent()) onFailure(err.message ?: "Failed to respond to approval")
            }
        }
        return true
    }

    fun respondUnifiedRequest(
        conversationId: String,
        approval: ApprovalItem,
        result: JsonElement? = null,
        error: JsonElement? = null,
        onAccepted: () -> Unit = {},
        onFailure: (String) -> Unit = { store.conversationError.value = it },
    ): Boolean = respondCurrentApproval(
        conversationId = conversationId,
        approval = approval,
        result = result,
        error = error,
        onAccepted = onAccepted,
        onFailure = onFailure,
    )

    fun claudeInteractionOwner(conversationId: String?): Any? =
        if (policy.supportsDraftOptionsMap && conversationId != null) focusedSessionToken(conversationId, requireCurrentConversation = true) else null

    fun ownsPendingApproval(conversationId: String, approval: ApprovalItem): Boolean {
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) } ?: return false
        val snapshot = lastSnapshot.value?.takeIf { it.key == owner.key } ?: return false
        return if (approval.nonBlockingInteraction) {
            _pendingRequests.value.any { it === approval } && snapshot.nativeInteractionRequests().any { it == approval }
        } else {
            snapshot.pendingApprovals.any { it === approval }
        }
    }

    fun configureClaude(ownerToken: Any, conversationId: String?, patch: JsonObject,
        onResult: (Result<JsonElement>) -> Unit) =
        configureFocusedClaudeNative(ownerToken, conversationId, patch, onResult)

    fun updateConfig(patch: JsonElement) {
        val owner = focus?.takeIf(::isCurrentFocus) ?: return
        val key = owner.key
        val headers = headersForSession(key)
        scope.launch {
            if (!isCurrentFocus(owner)) return@launch
            client.setConfig(key, patch, headers, mayDispatch = { isCurrentFocus(owner) }).onFailure { error ->
                if (error is CancellationException) throw error
                if (isCurrentFocus(owner)) store.conversationError.value = error.message
            }
        }
    }

    override fun detach() {
        outboxPresence.clear()
        focus = null
        draftId = null
        agyCloudDraftOwner = null
        if (policy.supportsDraftOptionsMap) _claudeDraftOptions.value = emptyMap()
        // The store is shared by other providers; never clear their transcript on detach.
        if(offlineControllerDelegate.isInitialized())offlineController?.clearView()
        lastSnapshot.value = null
        _runState.value = AgentRunSnapshot.IDLE
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _acpControls.value = null
        _pendingApprovals.value = emptyList()
        PendingApprovalNotificationBridge.publish(provider.wire, emptyList())
        _pendingRequests.value = emptyList()
        closeStream()
    }

    override fun deleteConversation(id: String) = deleteNativeConversation(id)
    override fun forkConversation(id: String) = forkNativeConversation(id)

    fun deleteConversationWithReceipt(id: String, onDeleted: () -> Unit, onFailure: (String) -> Unit) =
        deleteNativeConversation(id, onDeleted, onFailure)

    fun forkConversationWithSelection(id: String, maySelect: () -> Boolean, beforeSelect: () -> Unit,
        afterSelect: (String) -> Unit, onFailure: (String) -> Unit) =
        forkNativeConversation(id, maySelect = maySelect, beforeSelect = beforeSelect, afterSelect = afterSelect, onFailure = onFailure)

    fun forkCodexConversationThroughTurn(id: String, lastTurnId: String,
        maySelect: () -> Boolean = { true }, beforeSelect: () -> Unit = {},
        afterSelect: (String) -> Unit = {}, onFailure: ((String) -> Unit)? = null) = forkNativeConversation(
        id, kotlinx.serialization.json.buildJsonObject { put("lastTurnId", kotlinx.serialization.json.JsonPrimitive(lastTurnId)) },
        maySelect, beforeSelect, afterSelect, onFailure,
    )
    override fun renameConversation(id: String, title: String) = renameNativeConversation(id, title)
    override fun setArchived(id: String, archived: Boolean) = archiveNativeConversation(id, archived)

    /** ACP advertises this native command; dispatch plain text to its existing Rust prompt route. */
    fun compactAdvertisedAcpContext(
        conversationId: String,
        nativeSessionId: String,
        acpProviderId: String,
        onAccepted: () -> Unit,
        onFailure: (confirmedNotSent: Boolean) -> Unit,
    ): Boolean {
        if (!policy.useAcpSessionOptions || nativeSessionId.isBlank() || acpProviderId.isBlank()) return false
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) } ?: return false
        fun sameOwner(): Boolean = isCurrentFocus(owner) && currentConversation.value?.let { row ->
            row.id == conversationId && row.sessionId == nativeSessionId && row.acpProvider == acpProviderId &&
                !row.readOnly
        } == true
        fun canDispatch(): Boolean = sameOwner() && controls(conversationId).offersAcpContextCompact(conversationId)
        if (!canDispatch()) return false
        scope.launch {
            client.sendTurn(
                key = owner.key,
                input = JsonPrimitive("/compact"),
                clientTxnId = UUID.randomUUID().toString(),
                extraHeaders = headersForSession(owner.key),
                mayDispatch = ::canDispatch,
            ).onSuccess { receipt ->
                if (sameOwner()) {
                    if ((receipt as? JsonObject)?.get("written") == JsonPrimitive(true)) onAccepted()
                    else onFailure(false)
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (sameOwner()) onFailure((error as? SessionCommandFailure)?.notAccepted == true)
            }
        }
        return true
    }

    fun compactConversation(id: String, params: JsonElement = JsonObject(emptyMap()), onFailure: (String) -> Unit = {}): Boolean =
        compactNativeConversation(id, params, onFailure)


    suspend fun revertCurrentOpenCode(
        id: String, params: JsonElement, runtimeId: String? = null, generation: String? = null,
        mayDispatch: () -> Boolean = { true },
    ): Result<JsonElement> = revertFocusedOpenCodeNative(id, params, runtimeId, generation, mayDispatch)

    suspend fun readOpenCodeMessages(id: String): Result<List<ChatMessage>> =
        readNativeOpenCodeHistory(id)

    suspend fun readClaudeMessages(conversationId: String): List<ChatMessage> =
        readNativeClaudeHistory(conversationId)

    /** Read the provider's owned snapshot, never the shared UI message buffer. */
    suspend fun readSessionMessages(conversationId: String): List<ChatMessage> {
        val route = currentRoute()
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = conversationId)
        lastSnapshot.value?.takeIf { it.historyWindow == null && it.key == key && activeKey == key && isCurrentRoute(route) }
            ?.projectChatMessages()?.takeIf { it.isNotEmpty() }?.let { return it }
        val headers = runCatching { sessionCommandHeaders(conversationId, start = false) }.getOrDefault(emptyMap())
        if (!isCurrentRoute(route)) return emptyList()
        return client.snapshot(key, extraHeaders = headers).getOrNull()
            ?.takeIf { it.key == key && isCurrentRoute(route) }
            ?.projectChatMessages().orEmpty()
    }

    suspend fun providerAction(action: String, params: JsonElement = JsonObject(emptyMap()), runtimeId: String? = null, headers: Map<String, String> = emptyMap(), mayDispatch: () -> Boolean = { true }): Result<JsonElement> {
        val route = currentRoute()
        val key = SessionKey(route.profile, provider, "provider-defaults")
        fun current() = isCurrentRoute(route) && mayDispatch()
        return client.nativeAction(key, action, params, headers, mayDispatch = ::current, runtimeId = runtimeId, prepareHostTransport = false)
            .mapCatching { check(current()) { "Provider scope changed" }; it }
            .onFailure { if (it is CancellationException) throw it }
    }

    suspend fun requestSideQuestion(conversationId: String, question: String): Result<JsonElement> {
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) }
            ?: return Result.failure(IllegalStateException("Session focus changed"))
        return client.nativeAction(owner.key, "side_question", buildJsonObject { put("question", question) },
            headersForSession(owner.key), mayDispatch = { isCurrentFocus(owner) },
            runtimeId = sessionRuntimeId(conversationId), prepareHostTransport = false)
            .mapCatching { check(isCurrentFocus(owner)) { "Side answer owner changed" }; it }
            .onFailure { if (it is CancellationException) throw it }
    }

    suspend fun configureSession(conversationId: String, patch: JsonElement): Result<JsonElement> {
        val owner = focus?.takeIf { it.key.conversationId == conversationId && isCurrentFocus(it) }
            ?: return Result.failure(IllegalStateException("Session focus changed"))
        return client.setConfig(owner.key, patch, headersForSession(owner.key), mayDispatch = { isCurrentFocus(owner) })
            .mapCatching { check(isCurrentFocus(owner)) { "Session focus changed" }; it }
            .onFailure { if (it is CancellationException) throw it }
    }

    fun selectDraftWorkingDirectory(id: String, cwd: String): Boolean {
        val chat = currentConversation.value?.takeIf { it.id == id && it.toProviderId() == provider && !it.readOnly }
            ?: return false
        if (!isDraft(id) || (provider == ProviderId.AGY && chat.isCloud)) return false
        if (chat.workingDirectory != cwd) releaseAbandonedAcpPreview()
        store.currentConversation.updateFocusedConversation(id) { it.copy(workingDirectory = cwd) }
        return true
    }

    fun dispatchNativeAction(id: String, action: String, params: JsonElement = JsonObject(emptyMap())) =
        dispatchNativeConversationAction(id, action, params)

    fun dispatchCurrentAgyAction(id: String, action: String, params: JsonElement, onResult: (JsonElement) -> Unit = {}): Boolean =
        dispatchFocusedAgyNativeAction(id, action, params, onResult)

    override fun retryConnections() {
        val owner = reconnectFocus() ?: return
        closeStream()
        attachStream(owner)
    }

    override fun onAppForegrounded() {
        refreshSessions()
        val owner = reconnectFocus() ?: return
        val existing = stream
        if (existing == null || !existing.connected.value || streamRoute?.let(::isCurrentRoute) != true) {
            attachStream(owner)
            return
        }
        scope.launch {
            val alive = existing.verifyLiveness(timeoutMs = 4_500L)
            if (!alive && stream === existing && isCurrentFocus(owner)) {
                existing.reconnectForResync()
            }
        }
    }

    /** Invalidates cached host/catalog observations when the underlying local host restarts. */
    fun invalidateHostObservations() {
        // Keep metadata only for same-storage history selection. A process
        // replacement immediately revokes every old catalog command binding.
        catalogRoute = null
        localCatalogRows.clear()
        sessionCatalogOwners = emptyMap()
        confirmedCatalogRoute = null
        _historyCatalogChanges.value++
        controlCatalogObservation = null
        catalogRefreshSignature = null
    }

    // --- AgentChatControlBackend ---

    override fun controls(conversationId: String): AgentChatControls? {
        val owner = focus?.takeIf { isCurrentFocus(it) && it.key.conversationId == conversationId } ?: return null
        val snap = lastSnapshot.value?.takeIf { it.key == owner.key } ?: return null
        val connection = when {
            stream?.connected?.value == true -> AgentConnection.READY
            _isLoadingConversation.value -> AgentConnection.CONNECTING
            else -> AgentConnection.DISCONNECTED
        }
        return snapshotWithCatalog(snap).projectChatControls(connection, _availableModels.value, _selectedModelId.value, currentCapabilities())
    }

    override fun connect(conversationId: String) {
        selectConversation(conversationId)
    }

    override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean =
        sendMessageWithAttachments(content = content, attachments = attachments, conversationId = conversationId)

    override fun controlBinding(conversationId: String, option: AgentControl): AgentControlBinding? {
        val owner = focus?.takeIf { isCurrentFocus(it) && it.key.conversationId == conversationId } ?: return null
        val projected = controls(conversationId) ?: return null
        if (projected.options.none { it.id == option.id && it.scope == option.scope }) return null
        val conversation = currentConversation.value?.takeIf { it.id == conversationId } ?: return null
        return AgentControlBinding(owner, option.scope, conversationId, conversation.sessionId,
            conversation.workspaceUri, projected.modelId)
    }

    private fun selectUnifiedControl(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        val owner = request.binding.owner as? Focus
        fun offered(): AgentControl? = owner?.let {
            controls(it.key.conversationId)?.options?.firstOrNull { o -> o.id == request.optionId }
        }
        val option = offered()
        fun nativeChoice():JsonElement?=owner?.let{bound->lastSnapshot.value?.takeIf{it.key==bound.key}?.let(::snapshotWithCatalog)
            ?.configOptions?.firstOrNull{it.id==request.optionId}?.nativeComposerChoiceValue(request.choiceId)}
        val rawValue=nativeChoice()
        val dshReasoning = policy.guardReasoningEffortWithObservedModel && request.optionId == "reasoningEffort"
        fun observedDshModel():String?=owner?.let{bound->lastSnapshot.value?.takeIf{it.key==bound.key}?.let{dshNativeSelectedModel(it.canonicalMeta.providerPresentation?.dshControls)}}
        val expectedDshModel=observedDshModel().takeIf{dshReasoning}
        fun current(): Boolean = owner != null && isCurrentFocus(owner) && option != null && rawValue!=null &&
            (!dshReasoning||(expectedDshModel!=null&&expectedDshModel==observedDshModel())) &&
            option.type != AgentControlType.READ_ONLY && controlBinding(owner.key.conversationId, option) == request.binding &&
            offered()?.choices?.any { it.id == request.choiceId } == true && nativeChoice()==rawValue
        if (owner == null || rawValue==null || !current()) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        scope.launch {
            if (!current()) {
                onComplete(AgentControlWriteState.Rejected())
                return@launch
            }
            retirePromotedControl(owner.key, request.optionId)
            val patch=buildJsonObject{
                put("configId",request.optionId);put("value",rawValue)
                expectedDshModel?.let{put("expectedModel",it)}
            }
            val persistAsDefault = com.agclio.data.preferences.ChatDisplayPrefs.quickControlPersistence.value ==
                com.agclio.data.preferences.QuickControlPersistenceMode.PERSIST_DEFAULTS
            client.setConfig(key=owner.key,patch=patch,extraHeaders=headersForSession(owner.key),mayDispatch=::current,persistDefault=persistAsDefault).fold(
                onSuccess = { result ->
                    if(isCurrentFocus(owner))lastSnapshot.value?.takeIf{it.key==owner.key}?.let{refreshBoundControlCatalog(it,force=true)}
                    onComplete(if(!isCurrentFocus(owner))AgentControlWriteState.Rejected() else if(((result as? JsonObject)?.get("deferred") as? JsonPrimitive)?.booleanOrNull==true)AgentControlWriteState.PreparedForNextTurn else AgentControlWriteState.AwaitingNative)
                },
                onFailure = {
                    if (it is CancellationException) throw it
                    onComplete(AgentControlWriteState.Rejected(if (current()) it.message else null))
                },
            )
        }
    }

    override fun selectOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        if (!policy.useAcpSessionOptions) {
            selectUnifiedControl(request, onComplete)
            return
        }
        val owner = request.binding.owner as? Focus
        fun offered(): AcpSessionOption? = owner?.let {
            lastSnapshot.value?.takeIf { snap -> snap.key == it.key }?.acpSessionOptions()
                ?.firstOrNull { native -> native.control.id == request.optionId }
        }
        val option = offered()
        val patch = option?.patch(request.choiceId)
        fun stillCurrent(): Boolean = owner != null && isCurrentFocus(owner) && option != null &&
            option.control.type != AgentControlType.READ_ONLY &&
            controlBinding(owner.key.conversationId, option.control) == request.binding &&
            offered()?.patch(request.choiceId) == patch
        if (owner == null || patch == null || !stillCurrent()) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        scope.launch {
            if (!stillCurrent()) {
                onComplete(AgentControlWriteState.Rejected())
                return@launch
            }
            retirePromotedControl(owner.key, request.optionId)
            client.setConfig(key = owner.key, patch = patch, extraHeaders = headersForSession(owner.key),mayDispatch=::stillCurrent)
                .fold(
                    onSuccess = { result -> onComplete(if(!isCurrentFocus(owner))AgentControlWriteState.Rejected() else if(((result as? JsonObject)?.get("deferred") as? JsonPrimitive)?.booleanOrNull==true)AgentControlWriteState.PreparedForNextTurn else AgentControlWriteState.AwaitingNative) },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        onComplete(AgentControlWriteState.Rejected(if (stillCurrent()) error.message else null))
                    },
                )
        }
    }

    override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
        val option = controls(conversationId)?.options?.firstOrNull { it.id == optionId }
        val binding = option?.let { controlBinding(conversationId, it) }
        if (option != null && binding != null) {
            selectOption(AgentControlRequest(binding, optionId, choiceId, option.semantic)) { result ->
                if (result is AgentControlWriteState.Rejected && !result.reason.isNullOrBlank() &&
                    activeKey?.conversationId == conversationId) store.conversationError.value = result.reason
            }
            return
        }

    }

    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) {
        if (policy.useAcpPermissionReply) {
            val approval = lastSnapshot.value?.takeIf { it.key == activeKey && it.key.conversationId == conversationId }
                ?.pendingApprovals?.firstOrNull { it.requestId == requestId && it.kind == "acp_permission" }
                ?: return
            val permission = approval.toAcpPermission() ?: return
            if (choiceId != null && permission.choices.none { it.id == choiceId }) return
            val result = choiceId?.let { buildJsonObject { put("optionId", it) } }
            respondCurrentApproval(conversationId, approval, result, onFailure = { store.conversationError.value = it })
            return
        }
        val result = choiceId?.let {
            buildJsonObject {
                put("choiceId", it)
                put("decision", it)
            }
        }
        val error = if (choiceId == null) {
            buildJsonObject { put("cancelled", true) }
        } else null
        val pending = _pendingRequests.value.singleOrNull {
            it.requestId == requestId && ownsPendingApproval(conversationId, it)
        } ?: return
        respondCurrentApproval(conversationId, pending, result, error, onFailure = { store.conversationError.value = it })
    }

    private fun publishPendingApprovalsToNotification(snapshot: SessionSnapshot) {
        val conversationId = snapshot.key.conversationId
        val owner = SessionRunOwner(snapshot.key, currentRunHost())
        val entries = snapshot.pendingApprovals.mapNotNull { approval ->
            if (approval.nonBlockingInteraction || approval.requestId.isBlank()) return@mapNotNull null
            val allowId = approval.options.firstOrNull { opt ->
                opt.kind?.contains("allow_once", ignoreCase = true) == true ||
                    opt.id.contains("allow_once", ignoreCase = true)
            }?.id ?: approval.options.firstOrNull { opt ->
                opt.kind?.contains("allow", ignoreCase = true) == true ||
                    opt.id.contains("allow", ignoreCase = true) ||
                    opt.id.equals("approve", ignoreCase = true)
            }?.id ?: if (!policy.useAcpPermissionReply) "allow_once" else null
            val rejectId = approval.options.firstOrNull { opt ->
                opt.kind?.contains("reject_once", ignoreCase = true) == true ||
                    opt.id.contains("reject_once", ignoreCase = true)
            }?.id ?: approval.options.firstOrNull { opt ->
                opt.kind?.contains("reject", ignoreCase = true) == true ||
                    opt.kind?.contains("deny", ignoreCase = true) == true ||
                    opt.id.contains("reject", ignoreCase = true) ||
                    opt.id.contains("deny", ignoreCase = true)
            }?.id
            if (allowId == null) return@mapNotNull null
            PendingApprovalNotificationBridge.PendingApprovalEntry(
                conversationId = conversationId,
                requestId = approval.requestId,
                alertIdentity = owner.alertReceiptKey("attention", snapshot.approvalAlertIdentity(approval)),
                title = approval.title,
                preview = approval.preview,
                allowChoiceId = allowId,
                rejectChoiceId = rejectId,
                resolve = resolve@{ decision ->
                    if (owner.host != currentRunHost() || !ownsPendingApproval(conversationId, approval)) return@resolve false
                    val chosen = when (decision) {
                        PendingApprovalNotificationBridge.Decision.ALLOW_ONCE -> allowId
                        PendingApprovalNotificationBridge.Decision.REJECT -> rejectId
                    }
                    answerApproval(conversationId, approval.requestId, chosen)
                    true
                },
            )
        }
        PendingApprovalNotificationBridge.publish(provider.wire, entries)
    }

    // --- AgentMessageDeliveryBackend ---

    private val localDelivery = NativeSendDelivery(::isCurrentRoute)

    fun stageLocalDelivery(
        conversation: Conversation,
        transaction: String,
        text: String,
        files: List<ChatAttachment>,
        isSupplement: Boolean = false,
    ) {
        if (conversation === currentConversation.value && !conversation.readOnly && conversation.toProviderId() == provider) {
            val agyOwner = if (provider == ProviderId.AGY && isSupplement)
                lastSnapshot.value?.takeIf { focus?.let(::isCurrentFocus) == true && it.key == activeKey &&
                    it.key.conversationId == conversation.id }?.agySupplementOwner() else null
            localDelivery.stage(currentRoute(), conversation, transaction, text, files, isSupplement = isSupplement, agyOwner = agyOwner)
        }
    }

    fun restoreUnconfirmedLocalDelivery(conversation: Conversation, transaction: String, text: String, files: List<ChatAttachment>) {
        if (conversation !== currentConversation.value || conversation.readOnly || conversation.isCloud ||
            conversation.toProviderId() != provider || text.trimStart().startsWith("/")) return
        if (localDelivery.owner(transaction, conversation) == null) {
            localDelivery.stage(currentRoute(), conversation, transaction, text, files)
        }
        localDelivery.finish(transaction, MessageDeliveryFeedback.Unconfirmed, ifPending = true)
    }

    fun rejectLocalDelivery(transaction: String) =
        localDelivery.finish(transaction, MessageDeliveryFeedback.NotSent())

    fun observeLocalDeliveryEcho(transaction: String) {
        localDelivery.finish(transaction, MessageDeliveryFeedback.Echoed)
        handoffLocalStartup(transaction)
    }

    private fun handoffLocalStartup(transaction: String?) {
        // An accepted/echoed receipt may arrive a frame before the native run stream.
        // Never treat this render grace as a native running/terminal state.
        if (transaction != null && localDelivery.rows.value[transaction]?.startup == true) scope.launch {
            delay(1_200L)
            localDelivery.clearStartup(transaction)
        }
    }

    fun localStartupMessage(conversationId: String): Flow<ChatMessage?> =
        combine(localDelivery.rows, currentConversation) { rows, conversation ->
            localDelivery.startupMessage(rows, conversation, conversationId)
        }.distinctUntilChanged()

    override fun localDeliveryMessages(conversationId: String): Flow<List<ChatMessage>> =
        combine(localDelivery.rows, currentConversation) { rows, conversation ->
            localDelivery.messages(rows, conversation, conversationId)
        }.distinctUntilChanged()

    // No provider advertises a verified exact native retry through this projection.
    override fun retryMessageDelivery(conversationId: String, messageId: String) = Unit

    fun close() {
        detach()
        scope.cancel()
    }

    private fun reconnectFocus(): Focus? {
        val owner = focus ?: return null
        if (isCurrentFocus(owner)) return owner
        val route = currentRoute()
        // A new local Host can replay the same profile's persisted session.
        // A changed account/endpoint/profile must be selected explicitly instead.
        if (route.profile != owner.route.profile || route.scope != owner.route.scope ||
            owner.route.generation == null || route.generation == null) return null
        return selectFocus(owner.key, route)
    }

    private fun closeStream() {
        streamAttempt = null
        streamRoute = null
        collectorJob?.cancel()
        collectorJob = null
        stream?.close()
        stream = null
        focusedRunLive.value = false
        refreshAcpControls()
    }

    internal fun attachStream(owner: Focus) {
        val existing = stream
        // A → B → A must not reuse a subscription that can still deliver the
        // first A's late frames. Reuse only while the selected key is unchanged.
        if (existing != null && streamAttempt?.owner === owner && streamRoute?.let(::isCurrentRoute) == true &&
            existing.activeKey == owner.key && existing.connected.value) return

        closeStream()
        val attempt = StreamAttempt(owner).also { streamAttempt = it }
        collectorJob = scope.launch {
            var reconnectAttempt = 0
            var forceFullSnapshot = false
            var firstSubscription = true
            while (isCurrentFocus(owner) && streamAttempt === attempt && isCurrentRoute(owner.route)) {
                val lastKnown = lastSnapshot.value?.takeIf { it.key == owner.key && !forceFullSnapshot }
                val headers = try {
                    if (policy.isDirectRoute(owner.route.scope)) sessionCommandHeaders(owner.key.conversationId, start = false) else emptyMap()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (isCurrentFocus(owner) && streamAttempt === attempt) store.conversationError.value = error.message
                    delay(computeFullJitterBackoffMs(reconnectAttempt++))
                    continue
                }
                val next = try {
                    client.openStream(
                        initialKey = owner.key,
                        initialSnapshot = lastKnown,
                        extraHeaders = headers,
                        historyWindow = firstSubscription && !forceFullSnapshot && canWindowFocusedHistory(owner),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val activeOwner = isCurrentFocus(owner) && streamAttempt === attempt
                    if (activeOwner) store.conversationError.value = error.message
                    val nonRetryable = error is SessionCommandFailure && (error.isAuthRequired || error.isUnsupportedProtocolVersion)
                    if (nonRetryable) {
                        if (activeOwner) {
                            // A transport failure is not a native turn completion.
                            _isLoadingConversation.value = false
                        }
                        if (error is SessionCommandFailure && error.isAuthRequired) {
                            scope.launch { RustBridgeControlStore.refreshAuthStatuses() }
                        }
                        return@launch
                    }
                    delay(computeFullJitterBackoffMs(reconnectAttempt++))
                    continue
                }
                if (!isCurrentFocus(owner) || streamAttempt !== attempt || !isCurrentRoute(owner.route)) {
                    next.close()
                    return@launch
                }
                firstSubscription = false
                stream = next
                streamRoute = owner.route

                val disconnect = try {
                    coroutineScope {
                        val resyncJob = launch {
                            next.resyncRequests.conflate().collect { resyncKey ->
                                if (!isCurrentFocus(owner) || streamAttempt !== attempt || stream !== next || resyncKey != owner.key) {
                                    return@collect
                                }
                                // A fresh socket owns full synchronization; no HTTP
                                // snapshot races with the still-running stream.
                                next.reconnectForResync()
                            }
                        }
                        val healthyJob = launch {
                            next.healthyFrames.collect { count ->
                                if (count > 0L) reconnectAttempt = 0
                            }
                        }
                        val runTransportJob = launch {
                            next.observationLive.collect { live ->
                                if (isCurrentFocus(owner) && streamAttempt === attempt && stream === next) {
                                    val becameLive = live && !focusedRunLive.value
                                    focusedRunLive.value = live
                                    // The first synchronized native publication is a separate
                                    // readiness edge from socket connect; retry a cached/missing
                                    // catalog then, never for ordinary streamed tokens.
                                    if (becameLive && catalogRefreshJob?.isActive != true &&
                                        controlCatalogObservation?.catalog?.source != "native") {
                                        lastSnapshot.value?.takeIf { it.key == owner.key && !it.ownsAcpSessionControls() }
                                            ?.let { refreshBoundControlCatalog(it, force = true) }
                                    }
                                }
                            }
                        }
                        val controlJob = launch {
                            next.connected.collect { connected ->
                                if(isCurrentFocus(owner)&&streamAttempt===attempt&&stream===next){
                                    refreshAcpControls()
                                    if(connected)lastSnapshot.value?.takeIf{it.key==owner.key&&!it.ownsAcpSessionControls()}?.let { snap ->
                                        val signature=catalogSignature(snap,owner)
                                        val retry=catalogRefreshSignature==signature && catalogRefreshJob?.isActive!=true
                                        refreshBoundControlCatalog(snap,force=retry)
                                    }
                                }
                            }
                        }

                        val terminal = next.collectUntilDisconnect { snap ->
                            if (snap.key == owner.key && isCurrentFocus(owner) &&
                                streamAttempt === attempt && stream === next) {
                                applyFocusedSnapshot(owner, snap) {
                                    streamAttempt === attempt && stream === next
                                }
                            }
                        }
                        resyncJob.cancel()
                        healthyJob.cancel()
                        controlJob.cancel()
                        runTransportJob.cancel()
                        terminal
                    }
                } finally {
                    next.close()
                    if (stream === next) {
                        stream = null
                        streamRoute = null
                        focusedRunLive.value = false
                    }
                }

                if (!isCurrentRoute(owner.route)) {
                    if (isCurrentFocus(owner) && streamAttempt === attempt) {
                        _isStreaming.value = false
                        _runState.value = AgentRunSnapshot.IDLE
                        _isLoadingConversation.value = false
                    }
                    return@launch
                }
                if (!isCurrentFocus(owner) || streamAttempt !== attempt) return@launch
                forceFullSnapshot = disconnect.requiresFullSnapshot || (forceFullSnapshot && next.snapshot.value == null)
                if (!disconnect.retryable) {
                    disconnect.message?.let { store.conversationError.value = it }
                    // Retain the last native receipt until the owner reports another phase.
                    _isLoadingConversation.value = false
                    if (disconnect.code in setOf(401, 403, 4401, 4403)) {
                        scope.launch { RustBridgeControlStore.refreshAuthStatuses() }
                    }
                    return@launch
                }
                delay(computeFullJitterBackoffMs(reconnectAttempt++))
            }
            if (isCurrentFocus(owner) && streamAttempt === attempt && !isCurrentRoute(owner.route)) {
                _isStreaming.value = false
                _runState.value = AgentRunSnapshot.IDLE
                _isLoadingConversation.value = false
            }
        }
    }

    private var transcriptProjection = SessionTranscriptProjection()

    private data class PreparedTranscript(
        val projection: SessionTranscriptProjection,
        val rows: List<ChatMessage>,
    )

    private fun requiresTranscriptProjection(previous: SessionSnapshot?, snap: SessionSnapshot): Boolean {
        if (previous == null || !previous.sameInteractionScope(snap)) return true
        // The native turn and cloud presentation are part of the transcript's rendering scope.
        return previous.messages !== snap.messages ||
            (provider == ProviderId.CODEX && previous.runState.activeTurnId != snap.runState.activeTurnId) ||
            previous.hasAgyCloudPresentation() != snap.hasAgyCloudPresentation() ||
            (policy.reprojectTranscriptOnApprovalChange && previous.pendingApprovals !== snap.pendingApprovals)
    }

    /** Reuse the existing focused collector; only pure rendering DTO work leaves the
     * owning coroutine. Commit the result if its exact native owner and base still
     * hold. No second transcript subscription or queued snapshot store. */
    internal suspend fun applyFocusedSnapshot(
        owner: Focus,
        incoming: SessionSnapshot,
        eligible: () -> Boolean = { true },
    ) {
        while (isCurrentFocus(owner) && eligible() && incoming.key == owner.key) {
            if (incoming.historyWindow != null && !canWindowFocusedHistory(owner)) {
                // An editor/queue intent may have appeared while the window
                // was in flight. Do not feed it to receipt reconciliation.
                val active = stream?.takeIf { streamAttempt?.owner === owner && it.activeKey == owner.key }
                val restored = if (active?.restoreFullHistory() == true) active.snapshot.value else null
                val result = if (restored != null && restored.historyWindow == null) Result.success(restored)
                    else client.snapshot(owner.key, extraHeaders = headersForSession(owner.key))
                result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                result.getOrNull()?.takeIf { it.key == owner.key && it.historyWindow == null }?.let {
                    applyFocusedSnapshot(owner, it, eligible)
                }
                return
            }
            val previous = lastSnapshot.value
            if (previous?.key == incoming.key && previous.bridgeEpoch == incoming.bridgeEpoch &&
                (previous.revision > incoming.revision ||
                    (previous.historyWindow == null && incoming.historyWindow != null) ||
                    (previous.revision == incoming.revision && (previous.historyWindow?.beforeCount ?: 0) < (incoming.historyWindow?.beforeCount ?: 0)))) return
            val sameScope = previous?.sameInteractionScope(incoming) == true
            val snap = incoming.withInteractionIdentities(_pendingApprovals.value, sameScope)
            val prepared = if (requiresTranscriptProjection(previous, snap)) {
                val fork = transcriptProjection.fork()
                if (!sameScope) fork.clear()
                PreparedTranscript(fork, withContext(projectionDispatcher) { fork.project(snap) })
            } else null
            if (!isCurrentFocus(owner) || !eligible()) return
            val latest = lastSnapshot.value
            if (latest !== previous) {
                // HTTP resume and the focused socket can both complete. Never publish
                // an old epoch, nor replace a newer revision after worker suspension.
                if (latest?.key != incoming.key || latest.bridgeEpoch != incoming.bridgeEpoch) return
                continue
            }
            publishSnapshot(snap, previous, prepared)
            return
        }
    }

    internal fun applySnapshot(incoming: SessionSnapshot) {
        val previous = lastSnapshot.value
        val sameSessionEpoch = previous?.key == incoming.key && previous.bridgeEpoch == incoming.bridgeEpoch
        if (sameSessionEpoch && previous.revision > incoming.revision) return
        val sameApprovalScope = previous?.sameInteractionScope(incoming) == true
        // Fresh session creation is synchronous: its receipt precedes the first send.
        val snap = incoming.withInteractionIdentities(_pendingApprovals.value, sameApprovalScope)
        publishSnapshot(snap, previous)
    }

    private fun publishSnapshot(
        snap: SessionSnapshot,
        previous: SessionSnapshot?,
        prepared: PreparedTranscript? = null,
    ) {
        val sameSessionEpoch = previous?.key == snap.key && previous.bridgeEpoch == snap.bridgeEpoch
        val sameApprovalScope = previous?.sameInteractionScope(snap) == true
        val isFreshScope = previous == null || !sameApprovalScope
        lastSnapshot.value = snap
        if (snap.historyWindow == null && provider == ProviderId.AGY) localDelivery.reconcileAgy(snap, currentConversation.value)
        if (snap.historyWindow == null && provider == ProviderId.ACP) localDelivery.reconcileAgyAcp(snap, currentConversation.value)
        observePromotedControls(snap)
        val turnSettledToIdle = previous?.runState?.phase != snap.runState.phase && snap.runState.phase == RunPhase.IDLE
        if(previous?.key!=snap.key || previous.canonicalMeta.runtimeId!=snap.canonicalMeta.runtimeId || previous.bridgeEpoch!=snap.bridgeEpoch || turnSettledToIdle) {
            // No storage scan/launch per token update. Rehydrate only when a
            // native binding becomes available or genuinely changes.
            refreshSnapshotOutbox(snap)
        }

        val approvalsChanged = isFreshScope || previous.pendingApprovals !== snap.pendingApprovals
        val compactingChanged = isFreshScope ||
            previous.canonicalMeta.compacting != snap.canonicalMeta.compacting
        if (requiresTranscriptProjection(previous, snap)) {
            if (prepared != null) {
                transcriptProjection = prepared.projection
                store.messages.value = prepared.rows
            } else {
                if (isFreshScope) transcriptProjection.clear()
                store.messages.value = transcriptProjection.project(snap)
            }
        }
        if (isFreshScope || previous.runState !== snap.runState ||
            approvalsChanged || compactingChanged ||
            previous.canonicalMeta.runProjection != snap.canonicalMeta.runProjection ||
            previous.canonicalMeta.terminalReceipt != snap.canonicalMeta.terminalReceipt ||
            previous.agyHasBackgroundActivity() != snap.agyHasBackgroundActivity()) {
            val run = snap.toAgentRunSnapshot()
            _runState.value = run
            _isStreaming.value = run.phase.isActive
            if (snap.runState.error != null) {
                store.conversationError.value = snap.runState.error
            } else if (previous?.runState?.error != null && store.conversationError.value == previous.runState.error) {
                store.conversationError.value = null
            }
        }
        localDelivery.observeStartup(snap, currentConversation.value)
        if (isFreshScope || previous.contextState !== snap.contextState || compactingChanged) {
            _contextState.value = snap.toContextWindowState()
        }
        val nativeExtChanged = isFreshScope || previous.nativeExt !== snap.nativeExt
        val configChanged = isFreshScope || previous.configOptions !== snap.configOptions
        val nativeAcpControls = snap.ownsAcpSessionControls()
        val acpControlAuthorityChanged = nativeAcpControls != (previous?.ownsAcpSessionControls() == true)
        val canonicalMetaChanged = isFreshScope || previous.canonicalMeta !== snap.canonicalMeta
        if (isFreshScope || previous.usage !== snap.usage || !previous.sameNativeUsageInputs(snap)) {
            _sessionUsage.value = snap.toSessionUsageSummary(
                fallbackModelId = _selectedModelId.value.ifBlank { store.currentConversation.value?.modelId.orEmpty() },
            )
        }
        if (approvalsChanged) {
            if (!sameApprovalScope) _pendingApprovals.value = emptyList()
            _pendingApprovals.value = snap.pendingApprovals
            publishPendingApprovalsToNotification(snap)
        }
        if (approvalsChanged || previous?.sameNativeInteractionInputs(snap) != true) {
            val prior = if (sameApprovalScope) _pendingRequests.value else emptyList()
            if (!sameApprovalScope) _pendingRequests.value = emptyList()
            _pendingRequests.value = snap.projectInteractionRequests(prior)
        }
        if (configChanged || acpControlAuthorityChanged) {
            _configOptions.value = snapshotWithCatalog(snap).configOptions
        }
        // Unresolved cold ACP history has only an "acp" placeholder.
        // A same-route native session receipt restores its exact provider,
        // while a native AGY receipt can never opt into ACP.
        if (provider == ProviderId.ACP &&
            (canonicalMetaChanged || store.currentConversation.value?.acpProvider == "acp") &&
            focus?.takeIf(::isCurrentFocus)?.key == snap.key) {
            store.currentConversation.updateFocusedConversation(snap.key.conversationId) {
                it.withConfirmedAcpIdentity(snap.key, snap.canonicalMeta.providerPresentation)
            }
        }
        // The same immutable control inputs on a token update do not require
        // rebuilding catalog signatures. Reuse the existing scheduled signature,
        // and compute the changed signature only once for refresh and publication.
        val catalogChanged = if (nativeAcpControls) {
            // No second directory read, catalog signature or overlay for this
            // modern ACP session: Rust's endpoint only rereads this same snapshot.
            if (catalogRefreshSignature != null || controlCatalogObservation != null ||
                controlCatalogAttempt != null || catalogRefreshJob != null) clearBoundControlCatalog()
            previous?.ownsAcpSessionControls() != true ||
                (nativeExtChanged && previous?.sameAcpNegotiatedOptionInputs(snap) != true)
        } else {
            val catalogInputsChanged = previous == null || !previous.sameCatalogSignatureInputs(snap)
            val catalogOwner = focus
            if (catalogOwner != null &&
                (catalogInputsChanged || catalogRefreshSignature?.authority?.owner != catalogOwner)) {
                val signature = catalogSignature(snap, catalogOwner)
                val changed = catalogInputsChanged &&
                    (previous == null || catalogSignature(previous, catalogOwner) != signature)
                refreshBoundControlCatalog(snap, prepared = signature)
                changed
            } else false
        }
        if (canonicalMetaChanged) {
            _chatChrome.value = snap.canonicalMeta.chatChrome
            if (policy.syncCloudSnapshotFromNativeExt) store.currentConversation.updateFocusedConversation(snap.key.conversationId) {
                it.withAgyCloudSnapshot(snap.canonicalMeta.providerPresentation)
            }
            _planModeActive.value = snap.canonicalMeta.planMode
            snap.acpSessionTitle()?.let { updatedTitle ->
                val current = store.currentConversation.value
                if (current != null && current.id == snap.key.conversationId && current.title != updatedTitle) {
                    store.currentConversation.value = current.copy(title = updatedTitle)
                }
                // A confirmed native title delta also updates the same history row in place.
                // Initial/reopened snapshots cannot replace a newer inventory title.
                if (sameSessionEpoch && previous?.acpSessionTitle() != updatedTitle &&
                    focus?.takeIf(::isCurrentFocus)?.key == snap.key && catalogRoute?.let(::isCurrentRoute) == true
                ) {
                    val id = snap.key.conversationId
                    localCatalogRows[id]?.let { localCatalogRows[id] = it.copy(title = updatedTitle) }
                    _conversations.value = _conversations.value.map {
                        if (it.id == id && it.title != updatedTitle) it.copy(title = updatedTitle) else it
                    }
                }
            }
        }
        if (configChanged || canonicalMetaChanged || nativeExtChanged) {
            extractModels(snap)
        }
        val controlsChanged=isFreshScope||previous?.configOptions!=snap.configOptions||previous?.canonicalMeta!=snap.canonicalMeta||
            previous?.runState!=snap.runState||previous?.contextState!=snap.contextState||previous?.pendingApprovals!=snap.pendingApprovals||
            previous?.slashCommands!=snap.slashCommands||catalogChanged
        if(controlsChanged)refreshAcpControls()
    }
    private fun clearProjection() {
        outboxPresence.clear()
        if(offlineControllerDelegate.isInitialized())offlineController?.clearView()
        clearBoundControlCatalog()
        lastSnapshot.value = null
        transcriptProjection.clear()
        store.messages.value = emptyList()
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _isLoadingConversation.value = false
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _pendingApprovals.value = emptyList()
        PendingApprovalNotificationBridge.publish(provider.wire, emptyList())
        _pendingRequests.value = emptyList()
        _configOptions.value = emptyList()
        _planModeActive.value = false
        _chatChrome.value = null
        _acpControls.value = null
        if (policy.clearModelsOnProjectionReset) {
            _availableModels.value = emptyList()
            _selectedModelId.value = ""
        }
    }
    private fun refreshAcpControls() {
        _acpControls.value = activeKey?.conversationId?.let(::controls)
    }
    private fun extractModels(snap: SessionSnapshot) {
        if (policy.useNativeExtSelectedModel) dshNativeSelectedModel(snap.canonicalMeta.providerPresentation?.dshControls)?.let { _selectedModelId.value = it }
        val (models, selectedModelId) = snapshotWithCatalog(snap).projectChatModels()
        models?.let { _availableModels.value = it }
        // Preserve an explicitly queued model for the next send; control rows still show native observations.
        (snap.pendingCodexModel() ?: selectedModelId)?.let { _selectedModelId.value = it }
    }
}
