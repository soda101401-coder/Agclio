package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.data.agent.LiveBackgroundTurn
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentIdentity
import ai.antigem.data.local.RustAcpRuntime
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.session.runAgyNativeAuthStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.sync.Mutex
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * Thin UI/lifecycle facade replacing deleted legacy `AcpChatBackend`.
 * Delegates provider registry/discovery to [AgclioV2ServicesClient] (under `/api/v2/acp/`)
 * and session execution to [RustAgentChatBackend] (`ProviderId.ACP`).
 */
class AcpSessionFacade private constructor(
    val app: Application,
    private val v2Services: AgclioV2ServicesClient = AgclioV2ServicesClient.forSharedBridge(),
) : AgentChatControlBackend {

    companion object {
        @Volatile private var instance: AcpSessionFacade? = null

        fun get(app: Application): AcpSessionFacade =
            instance ?: synchronized(this) {
                instance ?: AcpSessionFacade(app).also { instance = it }
            }
    }

    @Volatile
    private var rustBackendProvider: () -> RustAgentChatBackend? = { null }
    private val _rustBackend = MutableStateFlow<RustAgentChatBackend?>(null)

    fun bindRustBackend(provider: () -> RustAgentChatBackend?) {
        rustBackendProvider = provider
        _rustBackend.value = provider()?.takeIf { it.provider == ProviderId.ACP }
    }

    private fun rust(): RustAgentChatBackend? =
        rustBackendProvider()?.takeIf { it.provider == ProviderId.ACP }?.also { current ->
            if (_rustBackend.value !== current) _rustBackend.value = current
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun runningSessionCounts(): Flow<Map<String, Int>> {
        rust()
        return _rustBackend
            .flatMapLatest { backend -> backend?.conversations ?: flowOf(emptyList()) }
            .map { list ->
                list.asSequence()
                    .filter { conv ->
                        !conv.acpProvider.isNullOrBlank() &&
                            (conv.runPhase.isActive || conv.awaitingApproval || conv.runStatus == "CASCADE_RUN_STATUS_RUNNING")
                    }
                    .groupingBy { it.acpProvider!! }
                    .eachCount()
            }
            .distinctUntilChanged()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _agyAcpAccount = MutableStateFlow<AgyAcpAccount?>(null)
    val agyAcpAccount: StateFlow<AgyAcpAccount?> = _agyAcpAccount.asStateFlow()

    private val _agyLoginUrl = MutableStateFlow<String?>(null)
    val agyLoginUrl: StateFlow<String?> = _agyLoginUrl.asStateFlow()

    private val _backgroundReadinessChanges = MutableStateFlow(0L)
    val backgroundReadinessChanges: StateFlow<Long> = _backgroundReadinessChanges.asStateFlow()

    val draftModels = AcpDraftModels()

    private var catalogCache: List<AcpCatalogEntry>? = null

    // ---- Registry & discovery (delegated to Rust /api/v2/acp) ----

    fun cachedCatalog(): List<AcpCatalogEntry>? = catalogCache ?: AcpRegistry.loadCachedCatalog(app)

    suspend fun fetchCatalog(forceRefresh: Boolean = false): AcpCatalogResult {
        if (!forceRefresh) {
            cachedCatalog()?.let { return AcpCatalogResult(it, registryAvailable = true) }
        }
        if (!RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) {
            return AcpCatalogResult(cachedCatalog().orEmpty(), registryAvailable = false)
        }
        return v2Services.getAcpRegistry().fold(
            onSuccess = { resp ->
                val mapped = resp.providers.map { dto ->
                    AcpCatalogEntry(
                        id = dto.registryId ?: dto.id,
                        name = dto.name,
                        version = dto.version.orEmpty(),
                        description = "",
                        iconUrl = dto.iconUrl,
                    )
                }
                catalogCache = mapped
                AcpCatalogResult(mapped, registryAvailable = true)
            },
            onFailure = {
                AcpCatalogResult(cachedCatalog().orEmpty(), registryAvailable = false)
            },
        )
    }

    suspend fun scanLocalProviders(
        @Suppress("UNUSED_PARAMETER") entries: List<AcpCatalogEntry> = emptyList(),
    ): List<AcpProvider> = AcpPreferences.get(app).refreshRegistry(discover = true)

    fun saveRegistryProvider(provider: AcpProvider, onSaved: () -> Unit = {}) {
        val preferences = AcpPreferences.get(app)
        val selection = preferences.captureRegistrySelection()
        scope.launch {
            try {
                preferences.save(provider, selection)
                withContext(Dispatchers.Main) { onSaved() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ai.antigem.ui.components.AppToastHelper.showToast(failure.message ?: "ACP 注册表更新失败", ai.antigem.ui.components.ChatToastType.ERROR)
            }
        }
    }

    suspend fun prepareNativeLaunch(
        profile: String,
        providerId: String,
        workspace: String?,
        retainedRuntimeId: String? = null,
    ): RustAcpRuntime.Bound? =
        prepareAcpNativeLaunch(app, v2Services, profile, providerId, workspace, retainedRuntimeId)

    // ---- AgentChatControlBackend overrides ----

    override fun controls(conversationId: String): AgentChatControls? = rust()?.controls(conversationId)
    override fun controlBinding(conversationId: String, option: AgentControl): AgentControlBinding? =
        rust()?.controlBinding(conversationId, option)
    override fun connect(conversationId: String) = Unit
    override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean =
        rust()?.sendPrompt(conversationId, content, attachments) ?: false
    override fun quotas(conversationId: String): Flow<AgentQuotaStatus?> = flowOf(null)
    override fun refreshQuotas(conversationId: String) = Unit
    override fun selectModel(conversationId: String, modelId: String) { rust()?.selectModel(conversationId, modelId) }
    override fun selectOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        val backend = rust()
        if (backend == null) onComplete(AgentControlWriteState.Rejected()) else backend.selectOption(request, onComplete)
    }
    override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
        rust()?.selectOption(conversationId, optionId, choiceId)
    }
    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) {
        rust()?.answerApproval(conversationId, requestId, choiceId)
    }

    // ---- Session lifecycle & messaging ----

    fun cancel(@Suppress("UNUSED_PARAMETER") conversationId: String) { rust()?.stopStreaming() }
    fun ensureConnected(conversationId: String) {
        val backend = rust() ?: return
        if (!backend.isDraft(conversationId) && backend.currentConversation.value?.id != conversationId) {
            backend.connect(conversationId)
        }
    }

    fun reconnectByUser(conversationId: String) {
        rust()?.takeIf { !it.isDraft(conversationId) }?.connect(conversationId)
    }

    fun disconnectProvider(providerId: String) {
        val backend = rust() ?: return
        backend.conversations.value.filter { it.acpProvider == providerId }
            .forEach { backend.dispatchNativeAction(it.id, "close_session") }
    }



    data class TerminalLoginLaunch(
        val command: String,
        val displayCommand: String,
        val environment: Map<String, String>,
    )

    /**
     * Builds the executable PTY command and profile-scoped guest environment so credentials
     * written in the login terminal land in the exact profile directory that native ACP reads.
     */
    suspend fun buildTerminalLoginLaunch(
        provider: AcpProvider,
        runtime: RuntimeEnvironment,
    ): TerminalLoginLaunch = withContext(Dispatchers.IO) {
        val plan = AcpLoginSpec.resolveTerminalLoginPlan(provider)
        val owner = RuntimeEnvironments.current(app).identity
        check(!AuthPreferences.isRemoteEndpoint() && runtime.isInstalled && runtime.identity == owner) { "CLI login environment changed" }
        val profile = if (AuthPreferences.isRemoteEndpoint()) AgentPersistentStorage.DEFAULT_PROFILE
            else AgentPersistentStorage.activeProfile(app)
        val environment = (if(plan.automatic)provider.environment else emptyMap()) +
            AgentPersistentStorage.guestAgentEnvironment(app, runtime, profile)
        val managed = if(!plan.automatic) null else when (plan.executable.substringAfterLast('/').lowercase()) {
            "agy" -> RuntimeEnvironments.resolveManagedCli(runtime, "agy")
            "opencode" -> RuntimeEnvironments.resolveManagedCli(runtime, "opencode")
            else -> null
        }
        val resolved = if(!plan.automatic) null else managed ?: runCatching {
            runtime.resolveExecutable(plan.executable, runtime.homePath, environment)
        }.getOrNull()
        val ptyCommand = if (!plan.automatic) "exec sh -i" else if (!resolved.isNullOrBlank()) {
            RuntimeEnvironments.nativeCliPtyCommand(runtime, resolved, plan.args)
        } else {
            AcpLoginSpec.shellQuoteCommand(plan.argv)
        }
        check(!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(app).identity==owner && AgentPersistentStorage.activeProfile(app)==profile) {"CLI login environment changed"}
        TerminalLoginLaunch(
            command = ptyCommand,
            displayCommand = plan.displayCommand,
            environment = environment,
        )
    }

    /** Refresh auth status without interrupting other native sessions. */
    fun onTerminalLoginFinished() {
        scope.launch {
            runCatching { RustBridgeControlStore.refreshAuthStatuses(if(AuthPreferences.isRemoteEndpoint())AgentPersistentStorage.DEFAULT_PROFILE else AgentPersistentStorage.activeProfile(app)) }
        }
    }


    private fun agyProfile():String=if(AuthPreferences.isRemoteEndpoint())AgentPersistentStorage.DEFAULT_PROFILE else AgentPersistentStorage.activeProfile(app)

    private fun agyAccount(status:ProviderAuthStatus?,runtimeId:String):AgyAcpAccount {
        val signedIn=status?.phase==AuthPhase.SIGNED_IN
        return AgyAcpAccount(runtimeId=runtimeId,state=when(status?.phase){
            AuthPhase.SIGNED_IN->"authenticated"
            AuthPhase.SIGNED_OUT,AuthPhase.EXPIRED->"unauthenticated"
            else->"unknown"
        },email=status?.email?:status?.accountLabel,offersGoogleLogin=!signedIn&&!AuthPreferences.isRemoteEndpoint(),canLogout=signedIn,
            version=null,verifiedSession=signedIn,verificationError=status?.error)
    }

    suspend fun probeAgyAccount(targetRuntimeId: String? = null, atRest: Boolean = false): AgyAcpAccount {
        val selected = RuntimeEnvironments.current(app)
        val remote = AuthPreferences.isRemoteEndpoint()
        val profile = agyProfile()
        val runtimeId = targetRuntimeId ?: selected.id
        val route = RustPublicServices.sharedBridgeScope()
        val generation = LocalServerManager.rustHostConnection().generation
        fun current() = remote == AuthPreferences.isRemoteEndpoint() && profile == agyProfile() &&
            route == RustPublicServices.sharedBridgeScope() &&
            (remote || (RuntimeEnvironments.current(app).identity == selected.identity &&
                runtimeId == selected.id && LocalServerManager.rustHostConnection().generation == generation))

        val probeRuntime = runtimeId.takeUnless { remote }
        val status = if ((remote || generation != null) && current() &&
            RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)
        ) {
            val observed = when {
                atRest -> v2Services.getAuthStatus(ProviderId.AGY, profile = profile, runtimeId = probeRuntime)
                remote || LocalServerManager.currentAgyHubRpcBinding(runtimeId) != null ->
                    v2Services.probeProviderAuth(ProviderId.AGY, profile = profile, runtimeId = probeRuntime, mayDispatch = ::current)
                else -> null
            }
            observed?.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            observed?.getOrNull()?.takeIf { status ->
                status.provider == ProviderId.AGY && status.profile == profile.removePrefix("shared:") &&
                    (probeRuntime == null || status.runtimeId == probeRuntime)
            }
        } else null
        check(current()) { "AGY account scope changed" }
        return agyAccount(status, status?.runtimeId ?: runtimeId).also { _agyAcpAccount.value = it }
    }

    fun prepareAgyTerminalLogin(): String = UUID.randomUUID().toString()
    fun finishAgyTerminalLogin(@Suppress("UNUSED_PARAMETER") id: String) {
        _agyAcpAccount.value = null
    }

    private val agyAuthPresentation=Mutex()

    private suspend fun performAgyAuth(action:String):AgyAcpAccount {
        check(agyAuthPresentation.tryLock()){ "AGY authentication already active" }
        try {
            val selected=RuntimeEnvironments.current(app);val remote=AuthPreferences.isRemoteEndpoint();val profile=agyProfile()
            fun selectedStillCurrent()=remote==AuthPreferences.isRemoteEndpoint()&&profile==agyProfile()&&
                (remote||RuntimeEnvironments.current(app).identity==selected.identity)
            if(!remote&&LocalServerManager.ownsAgyHub()&&LocalServerManager.currentAgyHubRpcBinding(selected.id)==null){
                LocalServerManager.prepareLocalChatHost(app)
                check(selectedStillCurrent()){ "AGY authentication scope changed" }
                LocalServerManager.prepareAgyChat(app,selected.id)
            }
            val route=RustPublicServices.sharedBridgeScope();val hostGeneration=LocalServerManager.rustHostConnection().generation
            fun current()=selectedStillCurrent()&&route==RustPublicServices.sharedBridgeScope()&&(remote||LocalServerManager.rustHostConnection().generation==hostGeneration)
            check(current()){ "AGY authentication scope changed" }
            val pinned=AgclioV2ServicesClient.forPinnedSharedBridge()
            _agyLoginUrl.value=null
            val receipt=pinned.runAgyNativeAuthStream(action,profile,selected.id.takeUnless{remote},::current){url->
                if(current())_agyLoginUrl.value=url
            }
            _agyLoginUrl.value=null
            val observed=pinned.probeProviderAuth(ProviderId.AGY,profile=profile,runtimeId=receipt.runtimeId,mayDispatch=::current).getOrThrow()
            val generation=((observed.nativeExt as? JsonObject)?.get("generation") as? JsonPrimitive)?.longOrNull
            check(current()&&observed.runtimeId==receipt.runtimeId&&observed.profile==profile&&generation==receipt.generation){"AGY authentication owner changed"}
            val confirmed=agyAccount(observed,receipt.runtimeId)
            _agyAcpAccount.value=confirmed
            RustBridgeControlStore.refreshAuthStatuses(profile)
            if(action=="logout"){check(confirmed.state=="unauthenticated"){"AGY native logout was not confirmed"};return confirmed}
            val native=receipt.native.optJSONObject("authResult")
            val reason=listOf(native?.optString("uiMessage"),native?.optJSONObject("ineligible")?.optString("reason"),native?.optJSONObject("generalError")?.optString("reason"),native?.optJSONObject("tosViolation")?.optString("message")).firstOrNull{!it.isNullOrBlank()}
            return if(confirmed.state!="authenticated"&&!reason.isNullOrBlank())confirmed.copy(verificationError=reason).also{_agyAcpAccount.value=it}else confirmed
        }finally{_agyLoginUrl.value=null;agyAuthPresentation.unlock()}
    }

    suspend fun signInAgy(@Suppress("UNUSED_PARAMETER") methodId:String="oauth-personal"):AgyAcpAccount=performAgyAuth("login")
    suspend fun signOutAgy():AgyAcpAccount=performAgyAuth("logout")

}
