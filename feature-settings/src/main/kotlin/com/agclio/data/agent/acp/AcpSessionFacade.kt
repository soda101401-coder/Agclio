package com.agclio.data.agent.acp

import com.agclio.data.agent.AgentChatControlBackend
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlBinding
import com.agclio.data.agent.AgentControlRequest
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.agent.AgentQuotaStatus
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.runAgyNativeAuthStream
import kotlinx.coroutines.sync.Mutex
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.domain.model.ChatAttachment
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    @OptIn(ExperimentalCoroutinesApi::class)
    private val nativeNotices = scope.launch {
        _rustBackend.collectLatest { backend ->
            if (backend == null) return@collectLatest
            backend.currentConversation.map { it?.id }.distinctUntilChanged().collectLatest { id ->
                if (id == null) return@collectLatest
                var epoch: Long? = null
                var previous: Triple<String, String?, String?>? = null
                backend.observeFocusedSnapshot(id).collect { snapshot ->
                    if (snapshot == null) {
                        epoch = null
                        previous = null
                        return@collect
                    }
                    val presentation = snapshot.canonicalMeta.providerPresentation
                    val notice = presentation
                        ?.takeIf { it.sessionNoticeIsToast }
                        ?.sessionNotice
                        ?.let { Triple(it, presentation.sessionNoticeSeverity, presentation.sessionNoticeDetail) }
                    val sameEpoch = epoch == snapshot.bridgeEpoch
                    val fresh = sameEpoch && previous != notice
                    epoch = snapshot.bridgeEpoch
                    previous = notice
                    val (title, severity, detail) = notice ?: return@collect
                    if (!fresh) return@collect
                    AppToastHelper.showNotice(
                        message = title,
                        type = if (severity == "error") ChatToastType.ERROR else ChatToastType.INFO,
                        detail = detail,
                    )
                }
            }
        }
    }

    private val _agyAcpAccount = MutableStateFlow<AgyAcpAccount?>(null)
    val agyAcpAccount: StateFlow<AgyAcpAccount?> = _agyAcpAccount.asStateFlow()

    private val _agyLoginUrl = MutableStateFlow<String?>(null)
    val agyLoginUrl: StateFlow<String?> = _agyLoginUrl.asStateFlow()

    private val _backgroundReadinessChanges = MutableStateFlow(0L)
    val backgroundReadinessChanges: StateFlow<Long> = _backgroundReadinessChanges.asStateFlow()


    // The official install catalog is not the Rust registry of installed/configured providers.
    fun catalogSnapshot(): List<AcpCatalogEntry>? = AcpRegistry.catalogSnapshot()

    suspend fun loadCachedCatalog(): List<AcpCatalogEntry>? = withContext(Dispatchers.IO) {
        AcpRegistry.loadCachedCatalog(app)
    }

    suspend fun fetchCatalog(forceRefresh: Boolean = false): AcpCatalogResult = withContext(Dispatchers.IO) {
        try {
            AcpCatalogResult(AcpRegistry.fetchCatalog(app, forceRefresh), registryAvailable = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AcpCatalogResult(AcpRegistry.loadCachedCatalog(app).orEmpty(), registryAvailable = false)
        }
    }

    suspend fun scanLocalProviders(selection: AcpPreferences.RegistrySelection): List<AcpProvider> =
        AcpPreferences.get(app).refreshRegistry(discover = true, selection = selection)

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
                com.agclio.ui.components.AppToastHelper.showToast(failure.message ?: "ACP 注册表更新失败", com.agclio.ui.components.ChatToastType.ERROR)
            }
        }
    }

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
        overrideArgs: List<String>? = null,
    ): TerminalLoginLaunch = withContext(Dispatchers.IO) {
        val plan = AcpLoginSpec.resolveTerminalLoginPlan(provider)
        val hasProtocolArgs = !overrideArgs.isNullOrEmpty()
        val automatic = plan.automatic || hasProtocolArgs
        val effectiveArgs = if (hasProtocolArgs) overrideArgs!! else plan.args
        val owner = RuntimeEnvironments.current(app).identity
        check(!AuthPreferences.isRemoteEndpoint() && runtime.isInstalled && runtime.identity == owner) { "CLI login environment changed" }
        val profile = if (AuthPreferences.isRemoteEndpoint()) AgentPersistentStorage.DEFAULT_PROFILE
            else AgentPersistentStorage.activeProfile(app)
        val environment = (if(automatic)provider.environment else emptyMap()) +
            AgentPersistentStorage.guestAgentEnvironment(app, runtime, profile) +
            if (automatic && provider.id == "opencode") mapOf("OPENCODE_CONFIG" to
                AgentPersistentStorage.guestOpenCodeConfigFile(app, runtime, profile)) else emptyMap()
        val managed = plan.executable.takeIf { automatic && '/' !in it }
            ?.let { RuntimeEnvironments.resolveManagedCli(runtime, it) }
        // Resolution is not execution. Manual entry needs the installed CLI's
        // actual path too, even if no native login command was declared.
        val resolved = managed ?: runCatching {
            runtime.resolveExecutable(plan.executable, runtime.homePath, environment)
        }.getOrNull()
        val effectiveArgv = listOf(plan.executable) + effectiveArgs
        val ptyCommand = if (!automatic) AcpLoginSpec.manualTerminalCommand(resolved) else if (!resolved.isNullOrBlank()) {
            RuntimeEnvironments.nativeCliPtyCommand(runtime, resolved, effectiveArgs)
        } else {
            AcpLoginSpec.shellQuoteCommand(effectiveArgv)
        }
        check(!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(app).identity==owner && AgentPersistentStorage.activeProfile(app)==profile) {"CLI login environment changed"}
        TerminalLoginLaunch(
            command = ptyCommand,
            displayCommand = if (hasProtocolArgs) effectiveArgv.joinToString(" ") else plan.displayCommand,
            environment = environment,
        )
    }

    /** Recycle any stale pre-login ACP execution for [providerId] and refresh auth status. */
    fun onTerminalLoginFinished(providerId: String? = null) {
        scope.launch {
            if (!providerId.isNullOrBlank()) {
                runCatching { recycleNativeSignIn(providerId) }
            }
            runCatching { RustBridgeControlStore.refreshAuthStatuses(if(AuthPreferences.isRemoteEndpoint())AgentPersistentStorage.DEFAULT_PROFILE else AgentPersistentStorage.activeProfile(app)) }
        }
    }


    private fun agyProfile():String=if(AuthPreferences.isRemoteEndpoint())AgentPersistentStorage.DEFAULT_PROFILE else AgentPersistentStorage.activeProfile(app)

    suspend fun probeAgyAccount(targetRuntimeId: String? = null, atRest: Boolean = false): AgyAcpAccount {
        val selected = RuntimeEnvironments.current(app)
        val remote = AuthPreferences.isRemoteEndpoint()
        val profile = agyProfile()
        val runtimeId = targetRuntimeId ?: selected.id
        val route = RustPublicServices.sharedBridgeScope()
        val generation = LocalServerManager.rustHostConnection().generation
        val owner = AgyAcpAccountOwner(profile, runtimeId, RustBridgeControlStore.authProjectionScope(), remote)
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
                else -> v2Services.probeProviderAuth(ProviderId.AGY, profile = profile, runtimeId = probeRuntime, mayDispatch = ::current)
            }
            observed?.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            observed?.getOrNull()?.takeIf { status ->
                status.provider == ProviderId.AGY && status.profile == profile.removePrefix("shared:") &&
                    (probeRuntime == null || status.runtimeId == probeRuntime)
            }
        } else null
        check(current()) { "AGY account scope changed" }
        return (status?.let { projectAgyAcpAccount(owner, it) }
            ?: visibleAgyAcpAccount(owner, _agyAcpAccount.value, null)
            ?: projectAgyAcpAccount(owner, null)).also { _agyAcpAccount.value = it }
    }

    private val agyAuthPresentation=Mutex()

    private suspend fun performAgyAuth(action:String):AgyAcpAccount {
        check(agyAuthPresentation.tryLock()){ "AGY authentication already active" }
        try {
            val selected=RuntimeEnvironments.current(app);val remote=AuthPreferences.isRemoteEndpoint();val profile=agyProfile()
            fun selectedStillCurrent()=remote==AuthPreferences.isRemoteEndpoint()&&profile==agyProfile()&&
                (remote||RuntimeEnvironments.current(app).identity==selected.identity)
            if(!remote){
                LocalServerManager.prepareLocalChatHost(app)
                check(selectedStillCurrent()){ "AGY authentication scope changed" }
                if(LocalServerManager.ownsAgyHub()&&LocalServerManager.currentAgyHubRpcBinding(selected.id)==null){
                    LocalServerManager.prepareAgyChat(app,selected.id)
                }
            }
            val route=RustPublicServices.sharedBridgeScope();val hostGeneration=LocalServerManager.rustHostConnection().generation
            val owner=AgyAcpAccountOwner(profile,selected.id,RustBridgeControlStore.authProjectionScope(),remote)
            fun current()=selectedStillCurrent()&&route==RustPublicServices.sharedBridgeScope()&&(remote||LocalServerManager.rustHostConnection().generation==hostGeneration)
            check(current()){ "AGY authentication scope changed" }
            val pinned=AgclioV2ServicesClient.forPinnedSharedBridge()
            _agyLoginUrl.value=null
            val receipt=pinned.runAgyNativeAuthStream(action,profile,selected.id.takeUnless{remote},::current){url->
                if(current())_agyLoginUrl.value=url
            }
            _agyLoginUrl.value=null
            val observed=pinned.probeProviderAuth(ProviderId.AGY,profile=profile,runtimeId=receipt.runtimeId,mayDispatch=::current).getOrThrow()
            val generation=observed.resolvedGeneration?.toLongOrNull()
            check(current()&&observed.runtimeId==receipt.runtimeId&&observed.profile==profile.removePrefix("shared:")&&generation==receipt.generation){"AGY authentication owner changed"}
            val confirmed=projectAgyAcpAccount(owner.copy(runtimeId=receipt.runtimeId),observed)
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
