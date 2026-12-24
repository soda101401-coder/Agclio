package ai.antigem.data.session

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentMessageDeliveryBackend
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.local.RustAcpRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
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
    private val preparePaseoSession: (suspend (String?) -> String?)? = null,
    private val prepareClaudeSession: (suspend (SessionKey, JsonObject, Boolean, String?) -> Unit)? = null,
    private val prepareDshSession: (suspend (String?) -> String?)? = null,
    private val dshDraftOptions: ((String?) -> JsonObject)? = null,
    private val acpLaunch: (suspend (String, String, String?, String?) -> RustAcpRuntime.Bound?)? = null,
    private val prepareOpenCodeSession: (suspend (String?, String?, Boolean) -> Map<String, String>)? = null,
    private val openCodeDraftOptions: (() -> JsonObject)? = null,
    private val prepareChatHost: (suspend () -> Unit)? = null,
    private val prepareAgySession: (suspend (String?) -> String?)? = null,
    private val attachmentContext: android.content.Context? = null,
) : AgentChatBackend, AgentChatControlBackend, AgentMessageDeliveryBackend {

    internal val scope = CoroutineScope(
        (parentScope?.coroutineContext ?: Dispatchers.IO) + SupervisorJob(parentScope?.coroutineContext?.get(Job))
    )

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
    private data class ControlCatalogObservation(val route:Route,val key:SessionKey?,val authority:CatalogAuthority,val catalog:ProviderControlCatalogResponse)
    private var controlCatalogObservation: ControlCatalogObservation? = null
    @Volatile private var controlCatalogAttempt: Any? = null
    private data class CatalogAuthority(val owner:Focus,val epoch:Long,val runtime:String?,val cwd:String?,val nativeOwners:List<JsonElement?>,val model:JsonElement?)
    private fun catalogAuthority(snap:SessionSnapshot,owner:Focus):CatalogAuthority{
        val ext=snap.nativeExt as? JsonObject
        val model=(if(provider==ProviderId.DSH)dshNativeSelectedModel(snap.nativeExt)?.let(::JsonPrimitive) else null)
            ?:snap.configOptions.firstOrNull{it.id=="model"||it.category=="model"}?.value?:ext?.get("modelId")
        return CatalogAuthority(owner,snap.bridgeEpoch,snap.canonicalMeta.runtimeId,snap.canonicalMeta.cwd,
            listOf("codexOwner","claudeOwner","agyHub","openCodeOwner","opencodeOwner","dshOwner","executionId","paseoProvider","provider").map{ext?.get(it)},model)
    }
    private data class CatalogSignature(val authority:CatalogAuthority,val options:List<ConfigOption>,val nativeSelection:List<JsonElement?>)
    private var catalogRefreshSignature: CatalogSignature? = null
    private var catalogRefreshJob: Job? = null
    private fun catalogSignature(snap:SessionSnapshot,owner:Focus):CatalogSignature {
        val ext=snap.nativeExt as? JsonObject
        fun field(key:String)=ext?.get(key)
        fun nested(key:String,member:String)=(field(key) as? JsonObject)?.get(member)
        return CatalogSignature(catalogAuthority(snap,owner),snap.configOptions,
            listOf(field("modelSelection"),nested("permissions","currentValue"),field("agentPreset"),field("agentPresetSelectable"),nested("plan","active")))
    }
    private fun refreshBoundControlCatalog(snap: SessionSnapshot, force:Boolean=false) {
        val owner=focus?.takeIf{isCurrentFocus(it)&&it.key==snap.key}?:return
        if(isDraft(snap.key.conversationId))return
        val signature=catalogSignature(snap,owner)
        if(!force&&catalogRefreshSignature==signature)return
        if(controlCatalogObservation?.authority!=signature.authority){
            controlCatalogObservation=null
            _providerControls.value=null
        }
        catalogRefreshJob?.cancel()
        catalogRefreshSignature=signature
        catalogRefreshJob=scope.launch {
            for(attempt in 0..2){
                if(!isCurrentFocus(owner)||catalogRefreshSignature!=signature)return@launch
                val reply=readProviderControls(snap.key.conversationId)
                if(!isCurrentFocus(owner)||catalogRefreshSignature!=signature)return@launch
                if(reply.getOrNull()?.source=="native")return@launch
                if(attempt<2)delay(1_000L*(attempt+1))
            }
        }
    }
    private val _providerControls = MutableStateFlow<ProviderControlCatalogResponse?>(null)
    val providerControls: StateFlow<ProviderControlCatalogResponse?> = _providerControls.asStateFlow()

    /** Caller may supply the actual host-selected runtime; UI never selects another session's native owner. */
    suspend fun readProviderControls(
        conversationId: String? = null,
        runtimeId: String? = null,
        headers: Map<String, String> = emptyMap(),
        cwd: String? = null,
    ): Result<ProviderControlCatalogResponse> = runCatching {
        val route = currentRoute()
        val id = conversationId?.takeUnless(::isDraft)
        val key = id?.let { SessionKey(route.profile, provider, it) }
        val routedHeaders = headers.ifEmpty { if (key == null) extraHeadersProvider() else headersForSession(key) }
        val focusBefore = focus
        val authorityBefore=focusBefore?.let{owner->lastSnapshot.value?.takeIf{it.key==key}?.let{catalogAuthority(it,owner)}}
        val attempt = Any()
        val publish = key != null && activeKey == key
        if (publish) controlCatalogAttempt = attempt
        val selectedRuntime = key?.conversationId?.let(::sessionRuntimeId) ?: runtimeId
        val reply = client.providerControls(route.profile, provider, id, selectedRuntime, routedHeaders, cwd).getOrThrow()
        check(isCurrentRoute(route) && (!publish || focusBefore === focus && activeKey == key && controlCatalogAttempt === attempt)) { "Provider control scope changed" }
        if(publish){
            val authorityNow=focusBefore?.let{owner->lastSnapshot.value?.takeIf{it.key==key}?.let{catalogAuthority(it,owner)}}
            check(authorityBefore==authorityNow&&reply.snapshotEpoch?.let{epoch->authorityNow?.epoch==epoch}!=false){"Provider catalog model or native owner changed"}
            if(reply.source=="native"&&authorityNow!=null)controlCatalogObservation=ControlCatalogObservation(route,key,authorityNow,reply)
        }
        if (publish || (key == null && activeKey == null && focusBefore === focus)) _providerControls.value = reply
        if (publish) lastSnapshot.value?.takeIf { key == it.key && activeKey == it.key }?.let { snap ->
            _configOptions.value = snapshotWithCatalog(snap).configOptions
            extractModels(snap)
            refreshAcpControls()
        }
        reply
    }.onFailure { if (it is CancellationException) throw it }

    private fun snapshotWithCatalog(snap: SessionSnapshot): SessionSnapshot {
        val observation = controlCatalogObservation ?: return snap
        val owner=focus?:return snap
        if(!isCurrentRoute(observation.route)||observation.key!=snap.key||observation.authority!=catalogAuthority(snap,owner))return snap
        val native = snap.configOptions.associateBy { it.id }
        val response=observation.catalog
        val baseline=response.snapshotValues
        val newer=response.snapshotEpoch==snap.bridgeEpoch&&response.snapshotRevision?.let{snap.revision>it}==true&&baseline!=null
        val options=response.catalog.configOptions.map { candidate ->
            val actual=native[candidate.id]
            if(newer&&actual!=null&&baseline?.get(actual.id)!=actual.value)candidate.copy(value=actual.value) else candidate
        }+snap.configOptions.filter{actual->response.catalog.configOptions.none{it.id==actual.id}}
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
    private val _plans = MutableStateFlow<List<SessionPlan>>(emptyList())
    val plans: StateFlow<List<SessionPlan>> = _plans.asStateFlow()
    private val _nativeExt = MutableStateFlow<JsonElement>(JsonNull)
    val nativeExt: StateFlow<JsonElement> = _nativeExt.asStateFlow()
    private val _lastSettledTurnId = MutableStateFlow<String?>(null)
    val lastSettledTurnId: StateFlow<String?> = _lastSettledTurnId.asStateFlow()

    private var stream: SessionStream? = null
    private var collectorJob: Job? = null
    internal class Route(val profile: String, val scope: String, @Volatile var generation: String?)
    internal class Focus(val key: SessionKey, val route: Route)

    internal var focus: Focus? = null
    private var streamRoute: Route? = null
    private var streamAttempt: Any? = null
    private var catalogRoute: Route? = null
    private var catalogAttempt: Any? = null
    private var sessionCatalogOwners = emptyMap<String, String>()
    internal val activeKey: SessionKey? get() = focus?.takeIf(::isCurrentFocus)?.key

    internal fun currentRoute(): Route {
        val (scope, generation) = connectionIdentity()
        return Route(profileProvider(), scope, generation)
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
    private val acpRestore = acpLaunch?.let { RustAcpSessionRestore(client, it) }

    private suspend fun resumeAcp(owner: Focus, headers: Map<String, String>): Result<SessionSnapshot> =
        acpRestore?.resume(owner.key, headers, { owner.route.generation }) { isCurrentFocus(owner) }
            ?: client.resumeSession(owner.key, extraHeaders = headers)

    // Runtime hints come from the authoritative Rust projection, never another
    // focused conversation or a locally-selected environment for an existing key.
    internal suspend fun sessionCommandHeaders(conversationId: String? = null, start: Boolean = true): Map<String, String> {
        val route = currentRoute()
        val headers = extraHeadersProvider()
        if (provider == ProviderId.ACP) return headers
        val id = conversationId?.takeUnless(::isDraft)
        val directDsh = provider == ProviderId.DSH && route.scope.startsWith("dsh-direct:")
        var owner = id?.let(::sessionRuntimeId)
        if (id != null && owner == null && start && !directDsh && !AuthPreferences.isRemoteEndpoint() &&
            (prepareOpenCodeSession != null || preparePaseoSession != null || prepareDshSession != null || prepareAgySession != null)) {
            val key = SessionKey(route.profile, provider, id)
            owner = client.snapshot(key, extraHeaders = headers).onFailure {
                if (it is CancellationException) throw it
            }.getOrNull()?.takeIf { it.key == key && isCurrentRoute(route) }?.canonicalMeta?.runtimeId
        }
        check(isCurrentRoute(route)) { "运行环境或存储配置已切换" }
        val scopedHeaders = if (id == null || directDsh) headers else headers.filterKeys { !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true) }
        val boundHeaders = if (owner == null) scopedHeaders else scopedHeaders + (AgclioSessionClient.INSTANCE_ID_HEADER to owner)
        if (directDsh) {
            // The separate remote transport requires its existing authenticated
            // route. Its credentials never travel to a different selected bridge.
            val ready = if (start) prepareDshSession?.invoke(owner) else null
            check(isCurrentRoute(route)) { "DSH 远程连接已切换" }
            return if (ready == null) boundHeaders else boundHeaders + (AgclioSessionClient.INSTANCE_ID_HEADER to ready)
        }
        if (!start) {
            // OpenCode catalog enumeration may inspect the selected running
            // daemon; keyed commands use the Rust stored runtime instead.
            if (id == null) return headers + (prepareOpenCodeSession?.invoke(null, null, false) ?: emptyMap())
            return boundHeaders
        }
        // A history key without native ownership must be resolved by Rust; do
        // not silently start the user's newly selected host for that old session.
        if (id != null && owner == null) return boundHeaders
        prepareOpenCodeSession?.let { prepare ->
            val prepared = prepare(id, owner, true)
            check(isCurrentRoute(route)) { "OpenCode 运行环境已切换" }
            return boundHeaders + prepared
        }
        val ready = preparePaseoSession?.invoke(owner) ?: prepareDshSession?.invoke(owner) ?: prepareAgySession?.invoke(owner)
        check(isCurrentRoute(route)) { "运行环境或存储配置已切换" }
        check(owner == null || ready == null || owner == ready) { "会话所属运行环境已切换" }
        val result = if (ready == null) boundHeaders else boundHeaders.filterKeys {
            !it.equals(AgclioSessionClient.INSTANCE_ID_HEADER, ignoreCase = true)
        } + (AgclioSessionClient.INSTANCE_ID_HEADER to ready)
        return result
    }

    internal fun selectFocus(key: SessionKey, route: Route): Focus {
        if (focus?.key != key || focus?.route?.let(::isCurrentRoute) != true) clearProjection()
        return Focus(key, route).also { focus = it }
    }
    internal var draftId: String? = null
    private val draftSends = ConcurrentHashMap.newKeySet<String>()
    private val _claudeDraftOptions = MutableStateFlow<Map<String, String>>(emptyMap())
    val claudeDraftOptions: StateFlow<Map<String, String>> = _claudeDraftOptions.asStateFlow()

    fun setClaudeDraftOption(draft: String, name: String, value: String?) {
        if (provider != ProviderId.CLAUDE || !isDraft(draft) || currentConversation.value?.id != draft) return
        val current = _claudeDraftOptions.value
        _claudeDraftOptions.value = if (value == null) current - name else current + (name to value)
    }
    private val lastSnapshot = MutableStateFlow<SessionSnapshot?>(null)
    val queuedMessages: StateFlow<List<ai.antigem.domain.model.QueuedMessage>> = lastSnapshot.map { snapshot ->
        val owner=focus
        snapshot?.takeIf{owner!=null&&isCurrentFocus(owner)&&it.key==owner.key&&it.key==activeKey}?.canonicalMeta?.queuedItems.orEmpty().map(SessionQueueEntry::asQueuedMessage)
    }.stateIn(scope,SharingStarted.Eagerly,emptyList())

    fun observeFocusedSnapshot(conversationId: String): Flow<SessionSnapshot?> = lastSnapshot.map { snapshot ->
        snapshot?.takeIf { it.key == activeKey && it.key.conversationId == conversationId }
    }

    /** Catalog or focus evidence on this exact Rust connection/profile, not a provider guess. */
    fun ownsKnownSession(conversationId: String): Boolean =
        conversationId.isNotBlank() && (activeKey?.conversationId == conversationId ||
            (conversations.value.any { it.id == conversationId } && catalogRoute?.let(::isCurrentRoute) == true))

    fun dshFocusToken(id: String? = null): Any? = focus?.takeIf { provider == ProviderId.DSH && isCurrentFocus(it) && (id == null || it.key.conversationId == id) }

    fun reportDshFailure(message: String) {
        if (provider == ProviderId.DSH) store.conversationError.value = message
    }

    internal fun headersForSession(key: SessionKey): Map<String, String> {
        val headers = extraHeadersProvider()
        val route = currentRoute()
        if (provider == ProviderId.ACP || provider == ProviderId.DSH && route.scope.startsWith("dsh-direct:")) return headers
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

    fun openCodeRuntimeId(conversationId: String): String? =
        if (provider == ProviderId.OPENCODE) sessionRuntimeId(conversationId) else null

    fun agyHubRuntimeId(conversationId: String): String? =
        if (provider == ProviderId.AGY) sessionRuntimeId(conversationId) else null

    private fun capabilityRoute(): CapabilityRoute = currentRoute().let { route ->
        val owner = focus?.takeIf { provider == ProviderId.ACP && isCurrentFocus(it) }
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
    fun refreshSessions() {
        val route = currentRoute()
        if (currentCapabilities() == null) {
            refreshCapabilities()
        }
        val attempt = Any().also { catalogAttempt = it }
        if (catalogRoute?.let(::isCurrentRoute) != true) _conversations.value = emptyList()
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            val headers = if (prepareOpenCodeSession != null) {
                try {
                    sessionCommandHeaders(start = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@launch
                }
            } else extraHeadersProvider()
            if (!isCurrentRoute(route)) return@launch
            client.listSessions(profile = route.profile, provider = provider, extraHeaders = headers)
                .onSuccess { rows ->
                    if (isCurrentRoute(route) && catalogAttempt === attempt) {
                        catalogRoute = route
                        sessionCatalogOwners = rows.asSequence()
                            .filter { it.key.profile == route.profile && it.key.provider == provider }
                            .mapNotNull { row -> row.canonicalMeta.runtimeId?.let { row.key.conversationId to it } }
                            .toMap()
                        _conversations.value = rows.map { it.toConversation() }
                    }
                }
        }
    }

    override fun selectModel(modelId: String) {
        if (provider == ProviderId.CLAUDE) {
            currentConversation.value?.id?.let { selectModel(it, modelId) }
            return
        }
        if (provider == ProviderId.ACP) {
            activeKey?.let { selectModel(it.conversationId, modelId) }
            return
        }
        if (provider != ProviderId.DSH || draftId != null) _selectedModelId.value = modelId
        val key = activeKey ?: return
        scope.launch {
            client.setConfig(
                key = key,
                patch = buildJsonObject { put("model", modelId) },
                extraHeaders = headersForSession(key),
            )
        }
    }

    override fun selectModel(conversationId: String, modelId: String) {
        if (provider == ProviderId.CLAUDE) {
            if (currentConversation.value?.id != conversationId) return
            if (isDraft(conversationId)) {
                _selectedModelId.value = modelId
                return
            }
            val owner = claudeInteractionOwner(conversationId) ?: return
            configureClaude(owner, conversationId, buildJsonObject { put("model", modelId) }) { result ->
                if (claudeInteractionOwner(conversationId) === owner) {
                    result.onFailure { store.conversationError.value = it.message }
                }
            }
            return
        }
        if (provider == ProviderId.ACP) {
            val options = lastSnapshot.value?.takeIf { it.key == activeKey && it.key.conversationId == conversationId }
                ?.acpSessionOptions().orEmpty()
            options.firstOrNull { it.control.semantic == ai.antigem.data.agent.AgentControlCategory.MODEL }
                ?.let { selectOption(conversationId, it.control.id, modelId) }
            return
        }
        if (provider == ProviderId.DSH && draftId == conversationId) return selectModel(modelId)
        if (provider != ProviderId.DSH) _selectedModelId.value = modelId
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = conversationId)
        scope.launch {
            client.setConfig(
                key = key,
                patch = buildJsonObject { put("model", modelId) },
                extraHeaders = headersForSession(key),
            )
        }
    }

    override fun startNewChat() {
        startNewDraft()
    }

    fun startNewDraft(
        workspace: String = "",
        acpProvider: String? = null,
        paseoProvider: String? = null,
        modelId: String? = null,
        paseoWorkspaceId: String? = null,
    ) {
        detach()
        if (provider == ProviderId.DSH || provider == ProviderId.CLAUDE || !modelId.isNullOrBlank()) _selectedModelId.value = modelId.orEmpty()
        val id = "${provider.wire}-new-${UUID.randomUUID()}"
        draftId = id
        store.currentConversation.value = newSessionDraft(id, provider, kind, workspace,
            _selectedModelId.value, acpProvider, paseoProvider, paseoWorkspaceId)
        clearProjection()
        _isLoadingConversation.value = false
        store.conversationError.value = null
    }

    fun isDraft(id: String): Boolean = id == draftId

    fun selectDraftWorkspace(id: String, workspace: String): Boolean {
        if (!isDraft(id) || currentConversation.value?.id != id) return false
        store.currentConversation.updateFocusedConversation(id) { it.withDraftWorkspace(workspace) }
        return true
    }

    override fun selectConversation(id: String) {
        val route = currentRoute()
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        val owner = selectFocus(key, route)
        _isLoadingConversation.value = true
        store.conversationError.value = null
        store.currentConversation.value = conversations.value
            .takeIf { catalogRoute?.let(::isCurrentRoute) == true }?.firstOrNull { it.id == id }
            ?: unresolvedSessionConversation(id, provider, kind)

        if (provider != ProviderId.DSH) attachStream(owner)
        scope.launch {
            if (!isCurrentFocus(owner)) return@launch
            val local = !AuthPreferences.isRemoteEndpoint()
            val readCached = local && provider == ProviderId.ACP
            runCatching {
                if (readCached) {
                    client.snapshot(key, extraHeaders = headersForSession(key)).getOrThrow()
                } else {
                    val headers = sessionCommandHeaders(key.conversationId, start = !local)
                    if (!isCurrentFocus(owner)) return@launch
                    (if (provider == ProviderId.ACP) resumeAcp(owner, headers)
                    else client.resumeSession(key, extraHeaders = headers)).getOrThrow()
                }
            }.recoverCatching { failure ->
                if (failure is CancellationException) throw failure
                if (!local || readCached) throw failure
                client.snapshot(key, extraHeaders = headersForSession(key)).getOrThrow()
            }
                .onSuccess { snap ->
                    if (isCurrentFocus(owner) && snap.key == owner.key) {
                        if (stream?.snapshot?.value?.takeIf { it.key == owner.key }?.bridgeEpoch?.let { it != snap.bridgeEpoch } != true) applySnapshot(snap)
                        if (provider == ProviderId.ACP) refreshCapabilities()
                        if (provider == ProviderId.DSH) attachStream(owner)
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentFocus(owner)) store.conversationError.value = err.message
                }
            if (isCurrentFocus(owner)) _isLoadingConversation.value = false
        }
    }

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
        paseoTurnBehavior: String? = null,
        deliveryMode: String? = null,
        onNotSent: (String) -> Unit = {},
        onAccepted: (String) -> Unit = {},
        voiceTxnId:String?=null,
        onVoiceBound:(String)->Unit={},
    ): Boolean {
        val text = content.trim()
        if (text.isEmpty() && attachments.isEmpty()) return false
        val route = currentRoute()
        if(voiceTxnId!=null&&voiceRoutes[voiceTxnId]?.let{!isCurrentRoute(it)||it.profile!=route.profile||it.scope!=route.scope}!=false)return false
        val profile = route.profile
        val originalFocus = focus
        val focused = currentConversation.value?.takeIf { it.toProviderId() == provider }
        val currentKey = activeKey?.takeIf { it.profile == profile && it.conversationId == focused?.id }
        if (conversationId.isNullOrBlank() && currentKey == null &&
            focused?.id?.let(::isDraft) != true) return false
        val openCodeDraft = if (focused?.id?.let(::isDraft) == true) openCodeDraftOptions?.invoke() else null
        val claudeDraft = focused?.takeIf {
            provider == ProviderId.CLAUDE && currentKey == null && isDraft(it.id) &&
                (conversationId.isNullOrBlank() || it.id == conversationId)
        }
        val claudeModel = _selectedModelId.value
        val claudeOptions = if (provider == ProviderId.CLAUDE) {
            val target = if (conversationId.isNullOrBlank() || focused?.id == conversationId) focused
                else _conversations.value.takeIf { catalogRoute?.let(::isCurrentRoute) == true }
                    ?.firstOrNull { it.id == conversationId }
            claudeTurnParams(target, claudeModel.takeIf { target != null && target === focused },
                _claudeDraftOptions.value.takeIf { claudeDraft != null }.orEmpty())
        } else JsonObject(emptyMap())
        val pendingDraft = focused?.id?.takeIf { isDraft(it) && (conversationId.isNullOrBlank() || conversationId == it) }
        if (pendingDraft != null && !draftSends.add(pendingDraft)) return false
        val sending = scope.launch {
            fun sameFocus() = focus === originalFocus && currentConversation.value.let { current ->
                current?.id == focused?.id && current?.workspaceUri == focused?.workspaceUri &&
                    current?.workingDirectory == focused?.workingDirectory
            }
            suspend fun prepareClaude(key: SessionKey, existing: Boolean, requireFocus: Boolean): Boolean {
                val prepare = prepareClaudeSession ?: return true
                return try {
                    val runtimeId = sessionRuntimeId(key.conversationId) ?: if (existing && !AuthPreferences.isRemoteEndpoint()) {
                        client.snapshot(key).onFailure { if (it is CancellationException) throw it }
                            .getOrNull()?.takeIf { it.key == key && isCurrentRoute(route) }?.canonicalMeta?.runtimeId
                    } else null
                    if (!isCurrentRoute(route) || (requireFocus && !sameFocus())) {
                        onNotSent("The active Claude conversation changed before sending")
                        return false
                    }
                    prepare(key, claudeOptions, existing, runtimeId)
                    if (isCurrentRoute(route) && (!requireFocus || sameFocus())) true else {
                        onNotSent("The active Claude conversation changed before sending")
                        false
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val message = failure.message ?: "Claude local service could not start"
                    if (isCurrentRoute(route) && sameFocus()) store.conversationError.value = message
                    onNotSent(message)
                    false
                }
            }
            if (!isCurrentRoute(route)) {
                onNotSent("The active storage profile changed")
                return@launch
            }
            val headers = try {
                prepareChatHost?.invoke()
                if (!isCurrentRoute(route) || (pendingDraft != null && !sameFocus())) {
                    onNotSent("The active conversation changed before sending")
                    return@launch
                }
                sessionCommandHeaders(conversationId?.takeIf { it.isNotBlank() && claudeDraft == null }
                    ?: currentKey?.conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onNotSent(failure.message ?: "Local service could not start")
                return@launch
            }
            if (!isCurrentRoute(route) || (conversationId.isNullOrBlank() && !sameFocus()) || (pendingDraft != null && !sameFocus())) {
                onNotSent("The active conversation changed before sending")
                return@launch
            }
            val explicitKey = conversationId?.takeIf {
                it.isNotBlank() && claudeDraft == null && (provider != ProviderId.ACP || !isDraft(it))
            }?.let {
                SessionKey(profile = profile, provider = provider, conversationId = it)
            }
            val sessionAttachments = attachments.map { it.toSessionAttachment() }
            val physicalKeys = attachmentContext?.let { app -> withContext(Dispatchers.IO) {
                ai.antigem.data.files.AttachedFiles.prepareHostResourceKeys(app, attachments, AuthPreferences.isRemoteEndpoint())
            } }.orEmpty()
            fun JsonObject.withHostResources(): JsonObject = if (physicalKeys.isEmpty()) this else JsonObject(this +
                ("hostResourceKeys" to kotlinx.serialization.json.JsonArray(physicalKeys.map { JsonPrimitive(it) })))
            suspend fun releasePhysicalHolds() {
                attachmentContext?.let { app -> withContext(NonCancellable + Dispatchers.IO) {
                    ai.antigem.data.files.AttachedFiles.acceptedHostCopies(app, attachments)
                } }
            }
            val existing = explicitKey ?: currentKey
            val expandedText = if (text.isNotEmpty() && !text.contains("<antigem-expansion ")) {
                ai.antigem.data.remote.PromptExpansion.expandViaRust(
                    rawText = text,
                    profile = profile,
                    provider = provider.wire,
                    conversationId = existing?.conversationId ?: focused?.id,
                    isFirstTurn = existing == null,
                )?.expandedText?.takeIf { it.isNotBlank() } ?: text
            } else text
            if (existing != null && focus?.key == existing) reconnectFocus()?.let(::attachStream)
            val initialTurnDispatched = provider == ProviderId.PASEO && existing == null
            if (provider == ProviderId.ACP && existing != null) {
                val owner = focus?.takeIf { it.key == existing && isCurrentFocus(it) }
                if (owner != null) {
                    resumeAcp(owner, headers).getOrElse { failure ->
                        if (failure is CancellationException) throw failure
                        if (isCurrentRoute(route)) onNotSent(failure.message ?: "ACP session could not resume")
                        return@launch
                    }
                    if (!isCurrentFocus(owner)) {
                        onNotSent("The selected ACP session changed")
                        return@launch
                    }
                }
            }
            val key = existing ?: run {
                val resolvedCwd = (focused?.workingDirectory ?: focused?.workspaceUri?.removePrefix("file://"))
                    ?.takeIf { it.isNotBlank() }
                val providerId = focused?.acpProvider?.takeIf(String::isNotBlank)
                val bound = if (provider == ProviderId.ACP && providerId != null) {
                    try {
                        acpLaunch?.invoke(profile, providerId, resolvedCwd, null)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (isCurrentRoute(route)) onNotSent(error.message ?: "Could not start ACP")
                        return@launch
                    }
                } else null
                suspend fun releaseUnclaimedAcp() {
                    if (bound != null) withContext(NonCancellable) { runCatching { bound.release() } }
                }
                if (bound != null && (!isCurrentRoute(route) || focus !== originalFocus ||
                        currentConversation.value?.id != focused?.id || route.generation != bound.hostGeneration)
                ) {
                    releaseUnclaimedAcp()
                    onNotSent("The active ACP launch route changed")
                    return@launch
                }
                val draftParams = draftCreateParams(provider, if (claudeDraft != null) claudeModel else _selectedModelId.value,
                    openCodeDraft, resolvedCwd, providerId, bound, focused, expandedText, sessionAttachments)
                    .withDshDraft(dshDraftOptions?.invoke(focused?.id))
                val createParams = if (claudeDraft == null) draftParams else JsonObject(
                    draftParams + ("conversationId" to JsonPrimitive(claudeDraft.id.removePrefix("claude-new-"))),
                )
                val created = client.createSession(
                    profile = profile,
                    provider = provider,
                    params = if (initialTurnDispatched) createParams.withHostResources().let{params->if(voiceTxnId==null)params else JsonObject(params+("agclioVoiceTxn" to JsonPrimitive(voiceTxnId)))} else createParams,
                    extraHeaders = headers,
                ).getOrElse { err ->
                    releaseUnclaimedAcp()
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route)) onNotSent(err.message ?: "Failed to create session")
                    return@launch
                }
                if (initialTurnDispatched && created.key.profile == route.profile && created.key.provider == provider) releasePhysicalHolds()
                if (!isCurrentRoute(route)) return@launch
                if (currentConversation.value?.id != focused?.id || focus !== originalFocus) {
                    if (!initialTurnDispatched) onNotSent("The active conversation changed before sending")
                    else onAccepted(created.key.conversationId)
                    return@launch
                }
                if (created.key.profile != route.profile || created.key.provider != provider) return@launch
                if (claudeDraft != null) {
                    if (created.key.conversationId != claudeDraft.id.removePrefix("claude-new-")) {
                        onNotSent("Claude returned a different native conversation")
                        return@launch
                    }
                    if (!prepareClaude(created.key, existing = false, requireFocus = true)) return@launch
                    _claudeDraftOptions.value = emptyMap()
                }
                draftId = null
                val owner = selectFocus(created.key, route)
                if(voiceTxnId!=null)onVoiceBound(created.key.conversationId)
                store.currentConversation.value = promoteSessionDraft(created, provider, kind, focused,
                    if (claudeDraft != null) claudeModel else _selectedModelId.value, text, attachments.firstOrNull()?.name)
                attachStream(owner)
                applySnapshot(created)
                if (provider == ProviderId.ACP) refreshCapabilities()
                created.key
            }

            if (initialTurnDispatched) {
                onAccepted(key.conversationId)
                return@launch
            }

            if (provider == ProviderId.CLAUDE && existing != null &&
                !prepareClaude(key, existing = true, requireFocus = explicitKey == null)
            ) return@launch

            if(voiceTxnId!=null)onVoiceBound(key.conversationId)
            client.sendTurn(
                key = key,
                input = JsonPrimitive(expandedText),
                attachments = sessionAttachments,
                params = (if (provider == ProviderId.CLAUDE) claudeOptions
                    else turnConfigParams(provider, _selectedModelId.value, paseoTurnBehavior, deliveryMode)).withHostResources()
                    .let{params->if(voiceTxnId==null)params else JsonObject(params+("agclioVoiceTxn" to JsonPrimitive(voiceTxnId)))},
                clientTxnId = voiceTxnId ?: java.util.UUID.randomUUID().toString(),
                deliveryMode = deliveryMode,
                extraHeaders = headers,
            ).onSuccess {
                releasePhysicalHolds()
                if (isCurrentRoute(route)) onAccepted(key.conversationId)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentRoute(route)) return@onFailure
                val msg = err.message ?: "Failed to send message"
                if (focus?.let { it === originalFocus && it.key == key } == true) store.conversationError.value = msg
                if ((err as? SessionCommandFailure)?.notAccepted == true) onNotSent(msg)
            }
        }
        if (pendingDraft != null) sending.invokeOnCompletion { draftSends.remove(pendingDraft) }
        return true
    }

    suspend fun createPaseoSession(parentId: String, params: JsonObject): Result<SessionSnapshot> {
        val parent = currentConversation.value
        val owner = focus?.takeIf {
            parent?.id == parentId && parent.toProviderId() == ProviderId.PASEO &&
                it.key.provider == ProviderId.PASEO && it.key.conversationId == parentId && isCurrentFocus(it)
        } ?: return Result.failure(SessionCommandFailure("The active Paseo parent changed", "notDispatched"))
        val request = JsonObject(params + ("callerAgentId" to JsonPrimitive(owner.key.conversationId)))
        return client.createSession(owner.key.profile, owner.key.provider, request, extraHeadersProvider())
            .mapCatching { created ->
                check(created.key.profile == owner.key.profile && created.key.provider == owner.key.provider) {
                    "Paseo returned a child outside its parent routing scope"
                }
                created
            }
    }

    override fun stopStreaming() {
        val key = activeKey ?: return
        scope.launch {
            client.cancelTurn(key, extraHeaders = headersForSession(key))
        }
    }

    override fun stopStreaming(conversation: Conversation) {
        val key = SessionKey(
            profile = profileProvider(),
            provider = conversation.toProviderId(),
            conversationId = conversation.id,
        )
        scope.launch {
            client.cancelTurn(key, extraHeaders = headersForSession(key))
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

    fun cancelToolCall(toolCallId: String) {
        if (provider != ProviderId.ACP || toolCallId.isBlank()) return
        val key = activeKey ?: return
        scope.launch {
            val headers = runCatching { sessionCommandHeaders(key.conversationId) }.getOrDefault(headersForSession(key))
            client.nativeAction(
                key = key,
                action = "tool_call/cancel",
                params = buildJsonObject { put("toolCallId", toolCallId) },
                extraHeaders = headers,
            )
        }
    }

    fun cancelTerminal(terminalId: String) {
        if (provider != ProviderId.ACP || terminalId.isBlank()) return
        val key = activeKey ?: return
        scope.launch {
            val headers = runCatching { sessionCommandHeaders(key.conversationId) }.getOrDefault(headersForSession(key))
            client.nativeAction(
                key = key,
                action = "terminal/cancel",
                params = buildJsonObject { put("terminalId", terminalId) },
                extraHeaders = headers,
            )
        }
    }

    fun respondCurrentApproval(
        conversationId: String,
        approval: ApprovalItem,
        result: JsonElement? = null,
        error: JsonElement? = null,
        onAccepted: () -> Unit = {},
        onFailure: (String) -> Unit = {},
    ): Boolean = respondApproval(
        requestId = approval.requestId,
        result = result,
        error = error,
        expectedConversationId = conversationId,
        onFailure = onFailure,
        expectedApproval = approval,
        onAccepted = onAccepted,
    )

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

    fun respondApproval(requestId: String, result: JsonElement? = null, error: JsonElement? = null,
        expectedConversationId: String? = null, onFailure: (String) -> Unit = {},
    ): Boolean = respondApproval(requestId, result, error, expectedConversationId, onFailure, null)

    private fun respondApproval(
        requestId: String,
        result: JsonElement?,
        error: JsonElement?,
        expectedConversationId: String?,
        onFailure: (String) -> Unit,
        expectedApproval: ApprovalItem?,
        onAccepted: () -> Unit = {},
    ): Boolean {
        val owner = focus ?: return false
        val epoch = expectedApproval?.let { lastSnapshot.value?.takeIf { it.key == owner.key }?.bridgeEpoch }
        fun responseScopeCurrent(): Boolean = isCurrentFocus(owner) &&
            (epoch == null || lastSnapshot.value?.takeIf { it.key == owner.key }?.bridgeEpoch == epoch)
        fun stillCurrent(): Boolean = responseScopeCurrent() &&
            (expectedConversationId == null || owner.key.conversationId == expectedConversationId) &&
            (expectedApproval == null || ownsPendingApproval(owner.key.conversationId, expectedApproval))
        if (!stillCurrent()) return false
        scope.launch {
            if (!stillCurrent()) return@launch
            client.respondApproval(
                key = owner.key,
                requestId = requestId,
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

    fun claudeInteractionOwner(conversationId: String?): Any? =
        focus?.takeIf { provider == ProviderId.CLAUDE && it.key.conversationId == conversationId &&
            currentConversation.value?.id == conversationId && isCurrentFocus(it) }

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
        focus = null
        draftId = null
        if (provider == ProviderId.CLAUDE) _claudeDraftOptions.value = emptyMap()
        lastSnapshot.value = null
        _pendingApprovals.value = emptyList()
        _pendingRequests.value = emptyList()
        closeStream()
    }

    override fun deleteConversation(id: String) = deleteNativeConversation(id)
    override fun forkConversation(id: String) = forkNativeConversation(id)
    override fun renameConversation(id: String, title: String) = renameNativeConversation(id, title)
    override fun setArchived(id: String, archived: Boolean) = archiveNativeConversation(id, archived)

    fun compactConversation(id: String, params: JsonElement = JsonObject(emptyMap()), onFailure: (String) -> Unit = {}): Boolean =
        compactNativeConversation(id, params, onFailure)

    fun revertConversation(id: String, params: JsonElement = JsonObject(emptyMap())) = revertNativeConversation(id, params)

    suspend fun revertCurrentOpenCode(id: String, params: JsonElement): Result<JsonElement> =
        revertFocusedOpenCodeNative(id, params)

    suspend fun readOpenCodeMessages(id: String): Result<List<ChatMessage>> =
        readNativeOpenCodeHistory(id)

    suspend fun readClaudeMessages(conversationId: String): List<ChatMessage> =
        readNativeClaudeHistory(conversationId)

    /** Read the provider's owned snapshot, never the shared UI message buffer. */
    suspend fun readSessionMessages(conversationId: String): List<ChatMessage> {
        val route = currentRoute()
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = conversationId)
        lastSnapshot.value?.takeIf { it.key == key && activeKey == key && isCurrentRoute(route) }
            ?.projectChatMessages()?.takeIf { it.isNotEmpty() }?.let { return it }
        val headers = runCatching { sessionCommandHeaders(conversationId, start = false) }.getOrDefault(emptyMap())
        if (!isCurrentRoute(route)) return emptyList()
        return client.snapshot(key, extraHeaders = headers).getOrNull()
            ?.takeIf { it.key == key && isCurrentRoute(route) }
            ?.messages?.map { it.toChatMessage(conversationId) }.orEmpty()
    }

    suspend fun providerAction(action: String, params: JsonElement = JsonObject(emptyMap()), runtimeId: String? = null, headers: Map<String, String> = emptyMap()): Result<JsonElement> {
        val route = currentRoute()
        val key = SessionKey(route.profile, provider, "provider-defaults")
        return client.nativeAction(key, action, params, headers, mayDispatch = { isCurrentRoute(route) }, runtimeId = runtimeId, prepareHostTransport = false)
            .mapCatching { check(isCurrentRoute(route)) { "Provider scope changed" }; it }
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
        if (!isDraft(id) || currentConversation.value?.id != id) return false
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
        if (stream?.connected?.value != true || streamRoute?.let(::isCurrentRoute) != true) attachStream(owner)
    }

    // --- AgentChatControlBackend ---

    override fun controls(conversationId: String): AgentChatControls? {
        val snap = lastSnapshot.value?.takeIf { it.key == activeKey && it.key.conversationId == conversationId } ?: return null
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
        val projected = controls(conversationId)?.takeIf { it.connection == AgentConnection.READY } ?: return null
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
        val dshReasoning=provider==ProviderId.DSH&&request.optionId=="reasoningEffort"
        fun observedDshModel():String?=owner?.let{bound->lastSnapshot.value?.takeIf{it.key==bound.key}?.let{dshNativeSelectedModel(it.nativeExt)}}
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
            val patch=buildJsonObject{
                put("configId",request.optionId);put("value",rawValue)
                expectedDshModel?.let{put("expectedModel",it)}
            }
            client.setConfig(key=owner.key,patch=patch,extraHeaders=headersForSession(owner.key),mayDispatch=::current).fold(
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
        if (provider != ProviderId.ACP) {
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
        if (provider == ProviderId.ACP || provider == ProviderId.PASEO || option != null) return
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = conversationId)
        scope.launch {
            client.setConfig(
                key = key,
                patch = buildJsonObject { put(optionId, choiceId) },
                extraHeaders = headersForSession(key),
            )
        }
    }

    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) {
        if (provider == ProviderId.ACP) {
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
        val pending = _pendingRequests.value.firstOrNull {
            it.requestId == requestId && ownsPendingApproval(conversationId, it)
        }
        if (pending != null) {
            respondCurrentApproval(
                conversationId = conversationId,
                approval = pending,
                result = result,
                error = error,
                onFailure = { store.conversationError.value = it },
            )
            return
        }
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = conversationId)
        scope.launch {
            client.respondApproval(
                key = key,
                requestId = requestId,
                result = result,
                error = error,
                extraHeaders = headersForSession(key),
            ).onFailure { err ->
                if (err is CancellationException) throw err
                if (activeKey?.conversationId == conversationId) {
                    store.conversationError.value = err.message ?: "Failed to respond to approval"
                }
            }
        }
    }

    // --- AgentMessageDeliveryBackend ---

    override fun localDeliveryMessages(conversationId: String): Flow<List<ChatMessage>> = flowOf(emptyList())

    override fun retryMessageDelivery(conversationId: String, messageId: String) {
        val text = store.messages.value.firstOrNull {
            it.conversationId == conversationId && it.id == messageId
        }?.content ?: return
        sendMessageWithAttachments(content = text, attachments = emptyList(), conversationId = conversationId)
    }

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
        refreshAcpControls()
    }

    internal fun attachStream(owner: Focus) {
        val existing = stream
        // A → B → A must not reuse a subscription that can still deliver the
        // first A's late frames. Reuse only while the selected key is unchanged.
        if (existing != null && streamRoute?.let(::isCurrentRoute) == true &&
            existing.activeKey == owner.key && existing.connected.value) return

        closeStream()
        val attempt = Any().also { streamAttempt = it }
        collectorJob = scope.launch {
            var reconnectAttempt = 0
            while (isCurrentFocus(owner) && streamAttempt === attempt && isCurrentRoute(owner.route)) {
                val lastKnown = lastSnapshot.value?.takeIf { it.key == owner.key }
                val headers = try {
                    if (provider == ProviderId.DSH && owner.route.scope.startsWith("dsh-direct:")) sessionCommandHeaders(owner.key.conversationId, start = false) else emptyMap()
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
                        sinceRevision = lastKnown?.revision?.takeIf { it > 0L },
                        sinceEpoch = lastKnown?.bridgeEpoch?.takeIf { it > 0L },
                        extraHeaders = headers,
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (isCurrentFocus(owner) && streamAttempt === attempt) store.conversationError.value = error.message
                    val nonRetryable = error is SessionCommandFailure && (error.isAuthRequired || error.isUnsupportedProtocolVersion)
                    if (nonRetryable) return@launch
                    delay(computeFullJitterBackoffMs(reconnectAttempt++))
                    continue
                }
                if (!isCurrentFocus(owner) || streamAttempt !== attempt || !isCurrentRoute(owner.route)) {
                    next.close()
                    return@launch
                }
                stream = next
                streamRoute = owner.route

                val disconnect = try {
                    coroutineScope {
                        val snapJob = launch {
                            next.snapshot
                                .filterNotNull()
                                .coalesceSessionSnapshots()
                                .collect { snap ->
                                    val current = focus
                                    if (current != null && snap.key == current.key && isCurrentRoute(owner.route) &&
                                        isCurrentFocus(current) && streamAttempt === attempt && stream === next) {
                                        applySnapshot(snap)
                                    }
                                }
                        }
                        val resyncJob = launch {
                            next.resyncRequests.conflate().collect { resyncKey ->
                                if (!isCurrentFocus(owner) || streamAttempt !== attempt || stream !== next || resyncKey != owner.key) {
                                    return@collect
                                }
                                client.snapshot(resyncKey, extraHeaders = headers).onSuccess { fresh ->
                                    if (isCurrentFocus(owner) && streamAttempt === attempt && stream === next) {
                                        next.seedSnapshot(fresh)
                                        applySnapshot(fresh)
                                    }
                                }
                                delay(500L)
                            }
                        }
                        val healthyJob = launch {
                            next.healthyFrames.collect { count ->
                                if (count > 0L) reconnectAttempt = 0
                            }
                        }
                        val controlJob = launch {
                            next.connected.collect { connected ->
                                if(isCurrentFocus(owner)&&streamAttempt===attempt&&stream===next){
                                    refreshAcpControls()
                                    if(connected)lastSnapshot.value?.takeIf{it.key==owner.key}?.let { snap ->
                                        val signature=catalogSignature(snap,owner)
                                        val retry=catalogRefreshSignature==signature && catalogRefreshJob?.isActive!=true
                                        refreshBoundControlCatalog(snap,force=retry)
                                    }
                                }
                            }
                        }

                        val terminal = next.disconnect.filterNotNull().first()
                        snapJob.cancel()
                        resyncJob.cancel()
                        healthyJob.cancel()
                        controlJob.cancel()
                        terminal
                    }
                } finally {
                    next.close()
                    if (stream === next) {
                        stream = null
                        streamRoute = null
                    }
                }

                if (!isCurrentFocus(owner) || streamAttempt !== attempt || !isCurrentRoute(owner.route)) return@launch
                if (!disconnect.retryable) {
                    disconnect.message?.let { store.conversationError.value = it }
                    return@launch
                }
                delay(computeFullJitterBackoffMs(reconnectAttempt++))
            }
        }
    }

    internal fun applySnapshot(incoming: SessionSnapshot) {
        val previous = lastSnapshot.value
        val sameApprovalScope = previous?.key == incoming.key && previous.bridgeEpoch == incoming.bridgeEpoch
        if (sameApprovalScope && previous.revision > incoming.revision) return
        val isFreshScope = previous == null || !sameApprovalScope

        // Equal StateFlow values retain their published DTOs; reply admission tests identity.
        val published = _pendingApprovals.value
        val snap = if (sameApprovalScope && published !== incoming.pendingApprovals && published == incoming.pendingApprovals) {
            incoming.copy(pendingApprovals = published)
        } else {
            incoming
        }
        lastSnapshot.value = snap

        if (isFreshScope || previous.messages !== snap.messages) {
            store.messages.value = snap.projectChatMessages()
        }
        if (isFreshScope || previous.runState !== snap.runState) {
            val run = snap.toAgentRunSnapshot()
            _runState.value = run
            _isStreaming.value = run.phase.isActive
            if (snap.runState.error != null) {
                store.conversationError.value = snap.runState.error
            } else if (previous?.runState?.error != null) {
                store.conversationError.value = null
            }
        }
        if (isFreshScope || previous.contextState !== snap.contextState) {
            _contextState.value = snap.toContextWindowState()
        }
        val nativeExtChanged = isFreshScope || previous.nativeExt !== snap.nativeExt
        val configChanged = isFreshScope || previous.configOptions !== snap.configOptions
        val canonicalMetaChanged = isFreshScope || previous.canonicalMeta !== snap.canonicalMeta
        if (isFreshScope || previous.usage !== snap.usage || nativeExtChanged) {
            _sessionUsage.value = snap.toSessionUsageSummary(
                fallbackModelId = _selectedModelId.value.ifBlank { store.currentConversation.value?.modelId.orEmpty() },
            )
        }
        if (isFreshScope || previous.pendingApprovals !== snap.pendingApprovals) {
            if (!sameApprovalScope) _pendingApprovals.value = emptyList()
            _pendingApprovals.value = snap.pendingApprovals
        }
        if (isFreshScope || previous.pendingApprovals !== snap.pendingApprovals || nativeExtChanged) {
            val prior = if (sameApprovalScope) _pendingRequests.value else emptyList()
            if (!sameApprovalScope) _pendingRequests.value = emptyList()
            _pendingRequests.value = snap.projectInteractionRequests(prior)
        }
        if (configChanged) {
            _configOptions.value = snapshotWithCatalog(snap).configOptions
        }
        refreshBoundControlCatalog(snap)
        if (isFreshScope || previous.plans !== snap.plans) {
            _plans.value = snap.plans
        }
        if (nativeExtChanged) {
            _nativeExt.value = snap.nativeExt
            _lastSettledTurnId.value = snap.paseoLastSettledTurnId()
        }
        if (canonicalMetaChanged || nativeExtChanged) {
            snap.acpSessionTitle()?.let { updatedTitle ->
                val current = store.currentConversation.value
                if (current != null && current.id == snap.key.conversationId && current.title != updatedTitle) {
                    store.currentConversation.value = current.copy(title = updatedTitle)
                }
            }
        }
        if (configChanged || canonicalMetaChanged || nativeExtChanged) {
            extractModels(snap)
        }
        val controlsChanged=isFreshScope||previous?.configOptions!=snap.configOptions||previous?.canonicalMeta!=snap.canonicalMeta||
            previous?.runState!=snap.runState||previous?.contextState!=snap.contextState||previous?.pendingApprovals!=snap.pendingApprovals||
            previous?.slashCommands!=snap.slashCommands||focus?.let{owner->previous?.let{catalogSignature(it,owner)}!=catalogSignature(snap,owner)}==true
        if(controlsChanged)refreshAcpControls()
    }
    private fun clearProjection() {
        controlCatalogAttempt = null
        catalogRefreshJob?.cancel()
        catalogRefreshJob = null
        catalogRefreshSignature = null
        controlCatalogObservation = null
        _providerControls.value = null
        lastSnapshot.value = null
        store.messages.value = emptyList()
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _pendingApprovals.value = emptyList()
        _pendingRequests.value = emptyList()
        _configOptions.value = emptyList()
        _plans.value = emptyList()
        _nativeExt.value = JsonNull
        _lastSettledTurnId.value = null
        _acpControls.value = null
        if (provider == ProviderId.ACP || provider == ProviderId.PASEO) {
            _availableModels.value = emptyList()
            _selectedModelId.value = ""
        }
    }
    private fun refreshAcpControls() {
        _acpControls.value = activeKey?.conversationId?.let(::controls)
    }
    private fun extractModels(snap: SessionSnapshot) {
        if (provider == ProviderId.DSH) dshNativeSelectedModel(snap.nativeExt)?.let { _selectedModelId.value = it }
        val (models, selectedModelId) = snapshotWithCatalog(snap).projectChatModels()
        models?.let { _availableModels.value = it }
        selectedModelId?.let { _selectedModelId.value = it }
    }
}
