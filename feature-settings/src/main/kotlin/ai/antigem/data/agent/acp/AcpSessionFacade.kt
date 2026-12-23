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
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.session.AcpProviderConfigDto
import ai.antigem.data.session.AcpProviderSource
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.AuthLogoutRequest
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

    fun bindRustBackend(provider: () -> RustAgentChatBackend?) {
        rustBackendProvider = provider
    }

    private fun rust(): RustAgentChatBackend? = rustBackendProvider()?.takeIf { it.provider == ProviderId.ACP }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _sessions = MutableStateFlow<Map<String, AcpSessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, AcpSessionState>> = _sessions.asStateFlow()

    private val _providerProbes = MutableStateFlow<Map<String, AcpProbe>>(emptyMap())
    val providerProbes: StateFlow<Map<String, AcpProbe>> = _providerProbes.asStateFlow()

    private val _agyAcpAccount = MutableStateFlow<AgyAcpAccount?>(null)
    val agyAcpAccount: StateFlow<AgyAcpAccount?> = _agyAcpAccount.asStateFlow()

    private val _agyLoginUrl = MutableStateFlow<String?>(null)
    val agyLoginUrl: StateFlow<String?> = _agyLoginUrl.asStateFlow()

    private val _backgroundReadinessChanges = MutableStateFlow(0L)
    val backgroundReadinessChanges: StateFlow<Long> = _backgroundReadinessChanges.asStateFlow()

    val draftModels = AcpDraftModels()

    private var catalogCache: List<AcpCatalogEntry>? = null
    private val discoveredCache = mutableMapOf<String, List<AcpProvider>>()

    // ---- Registry & discovery (delegated to Rust /api/v2/acp) ----

    fun cachedCatalog(): List<AcpCatalogEntry>? = catalogCache ?: AcpRegistry.loadCachedCatalog(app)
    fun cachedDiscovered(runtimeId: String = RuntimeEnvironments.current(app).id): List<AcpProvider>? =
        discoveredCache[runtimeId]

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
    ): List<AcpProvider> {
        val runtimeId = RuntimeEnvironments.current(app).id
        if (!RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) return emptyList()
        val result = v2Services.discoverAcpProviders(runtimeId = runtimeId).getOrNull() ?: return emptyList()
        val providers = result.providers.map { dto ->
            AcpProvider(
                id = dto.id,
                name = dto.name,
                command = dto.command,
                directory = dto.directory,
                environment = dto.environment,
                enabled = dto.enabled,
                registryId = dto.registryId,
                usesAgyAccount = dto.usesAgyAccount,
                iconUrl = dto.iconUrl,
                version = dto.version,
                managedInstallDir = dto.managedInstallDir,
                detectedRuntimeId = dto.detectedRuntimeId ?: runtimeId,
            )
        }
        discoveredCache[runtimeId] = providers
        return providers
    }

    fun syncRegistryUpsert(provider: AcpProvider) {
        if (provider.name.isBlank() || provider.command.firstOrNull().isNullOrBlank()) return
        if (!RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) return
        val dto = AcpProviderConfigDto(
            id = provider.id,
            name = provider.name,
            command = provider.command,
            directory = provider.directory,
            environment = provider.environment,
            enabled = provider.enabled,
            registryId = provider.registryId,
            usesAgyAccount = provider.usesAgyAccount,
            iconUrl = provider.iconUrl,
            version = provider.version,
            managedInstallDir = provider.managedInstallDir,
            detectedRuntimeId = provider.detectedRuntimeId,
            source = if (!provider.managedInstallDir.isNullOrBlank()) AcpProviderSource.MANAGED else AcpProviderSource.MANUAL,
        )
        scope.launch { runCatching { v2Services.upsertAcpProvider(dto) } }
    }

    fun syncRegistryDelete(id: String) {
        if (id.isBlank()) return
        if (!RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) return
        scope.launch { runCatching { v2Services.deleteAcpProvider(id) } }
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

    fun sendPromptWithReceipt(
        conversationId: String,
        content: String,
        attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit,
        onDispatched: () -> Unit,
    ): Boolean = rust()?.sendMessageWithAttachments(
        content = content,
        attachments = attachments,
        conversationId = conversationId,
        onNotSent = onNotSent,
        onAccepted = { onDispatched() },
    ) ?: false

    fun create(agent: AgentKind, provider: AcpProvider, workspace: String): Conversation {
        val conv = Conversation(
            id = "acp-${UUID.randomUUID()}",
            title = provider.name,
            agent = agent,
            workspaceUri = workspace,
            acpProvider = provider.id,
        )
        _sessions.update { it + (conv.id to AcpSessionState(AcpTranscript(conv, provider))) }
        return conv
    }

    fun rename(id: String, title: String) {
        _sessions.update { map ->
            val state = map[id] ?: return@update map
            map + (id to state.copy(transcript = state.transcript.copy(conversation = state.transcript.conversation.copy(title = title))))
        }
    }

    fun archive(id: String, archived: Boolean) {
        _sessions.update { map ->
            val state = map[id] ?: return@update map
            map + (id to state.copy(transcript = state.transcript.copy(conversation = state.transcript.conversation.copy(archived = archived))))
        }
    }

    fun delete(id: String, onDone: () -> Unit = {}) {
        _sessions.update { it - id }
        onDone()
    }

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
    fun executionUnavailable(@Suppress("UNUSED_PARAMETER") id: String? = null): String? = null
    fun canUpdateWorkspace(@Suppress("UNUSED_PARAMETER") conversationId: String): Boolean = true
    fun updateWorkspace(@Suppress("UNUSED_PARAMETER") conversationId: String, @Suppress("UNUSED_PARAMETER") path: String?): Boolean = true
    fun changeWorkingDirectory(@Suppress("UNUSED_PARAMETER") conversationId: String, @Suppress("UNUSED_PARAMETER") path: String): String? = null
    fun supportsDirectAttachment(@Suppress("UNUSED_PARAMETER") conversationId: String, @Suppress("UNUSED_PARAMETER") mimeType: String): Boolean = true
    fun openingSessionForFirstSend(@Suppress("UNUSED_PARAMETER") conversationId: String): AcpOpeningSession? = null
    fun canFork(@Suppress("UNUSED_PARAMETER") conversationId: String): Boolean = false
    fun fork(@Suppress("UNUSED_PARAMETER") conversationId: String, @Suppress("UNUSED_PARAMETER") onCreated: (String) -> Unit = {}) = Unit
    fun canForkFromAgyReply(@Suppress("UNUSED_PARAMETER") conversationId: String): Boolean = false
    fun forkFromAgyReply(@Suppress("UNUSED_PARAMETER") conversationId: String, @Suppress("UNUSED_PARAMETER") replyId: String, @Suppress("UNUSED_PARAMETER") onCreated: (String) -> Unit = {}) = Unit

    fun requestContextCompaction(
        @Suppress("UNUSED_PARAMETER") id: String,
        @Suppress("UNUSED_PARAMETER") nativeId: String,
        onNotSent: (String) -> Unit,
    ): Boolean {
        onNotSent("当前会话暂不支持原生上下文压缩")
        return false
    }

    fun answerElicitation(
        @Suppress("UNUSED_PARAMETER") conversationId: String,
        @Suppress("UNUSED_PARAMETER") elicitationId: String,
        @Suppress("UNUSED_PARAMETER") action: String,
        @Suppress("UNUSED_PARAMETER") content: JsonObject?,
    ): Boolean = false

    fun sessionAgyAccount(@Suppress("UNUSED_PARAMETER") session: AcpSessionState): AgyAcpAccount? = _agyAcpAccount.value
    fun runtimeIdleCandidates(): List<AcpRuntimeIdleCandidate> = emptyList()
    fun reclaimRuntimeIdle(@Suppress("UNUSED_PARAMETER") candidate: AcpRuntimeIdleCandidate): Boolean = false
    fun captureBackgroundTurn(@Suppress("UNUSED_PARAMETER") conversation: Conversation, @Suppress("UNUSED_PARAMETER") modelId: String): LiveBackgroundTurn? = null

    suspend fun inspectAgyNativeChildren(
        @Suppress("UNUSED_PARAMETER") id: String,
        @Suppress("UNUSED_PARAMETER") childId: String? = null,
    ): AgyNativeChildSnapshot = AgyNativeChildSnapshot(children = emptyList(), unverifiedCount = 0)

    suspend fun inspectAgyNativeTasks(@Suppress("UNUSED_PARAMETER") id: String): AgyNativeTaskSnapshot =
        AgyNativeTaskSnapshot(tasks = emptyList(), truncated = false, observedAtMs = System.currentTimeMillis())

    suspend fun cancelNativeChild(@Suppress("UNUSED_PARAMETER") id: String, @Suppress("UNUSED_PARAMETER") childId: String) = Unit

    // ---- Probe / Auth compatibility surface for Settings ----

    fun cachedProbe(runtimeId: String, providerId: String): AcpProbe? =
        _providerProbes.value["$runtimeId:$providerId"]

    suspend fun probe(provider: AcpProvider): AcpProbe = AcpProbe(
        protocol = "acp",
        version = provider.version,
        authState = "unknown",
        offersLogin = false,
    )

    suspend fun refreshProviderAuth(provider: AcpProvider): AcpProbe = probe(provider)
    suspend fun signInProvider(provider: AcpProvider, @Suppress("UNUSED_PARAMETER") methodId: String, @Suppress("UNUSED_PARAMETER") onAuthUrl: (String) -> Unit = {}): AcpProbe = probe(provider)
    suspend fun signOutProvider(provider: AcpProvider): AcpProbe = probe(provider)
    suspend fun buildTerminalLoginCommand(
        @Suppress("UNUSED_PARAMETER") runtime: RuntimeEnvironment,
        provider: AcpProvider,
        method: AcpAuthMethod? = null,
    ): String = (method?.command?.takeIf { it.isNotEmpty() } ?: provider.command).joinToString(" ")

    fun prepareAgyConnection(@Suppress("UNUSED_PARAMETER") selection: String? = null) = Unit

    suspend fun probeAgyAccount(targetRuntimeId: String? = null): AgyAcpAccount {
        val runtimeId = targetRuntimeId ?: RuntimeEnvironments.current(app).id
        val profile = if (AuthPreferences.isRemoteEndpoint()) AgentPersistentStorage.DEFAULT_PROFILE
            else AgentPersistentStorage.activeProfile(app)

        if (!AuthPreferences.currentRemoteMode && LocalServerManager.ownsAgyHub()) {
            val binding = LocalServerManager.currentAgyHubRpcBinding(runtimeId)
            if (binding != null) {
                val live = v2Services.agyAccount(
                    routeScope = RustPublicServices.sharedBridgeScope(),
                    profile = profile,
                    runtimeId = runtimeId,
                    generation = binding.generation,
                    forceRefresh = true,
                ).getOrNull()
                if (live != null) {
                    val account = live.account
                    val resolved = AgyAcpAccount(
                        runtimeId = runtimeId,
                        state = if (account.isLoggedIn) "authenticated" else "unauthenticated",
                        email = account.email,
                        offersGoogleLogin = !account.isLoggedIn,
                        canLogout = account.isLoggedIn,
                        version = null,
                        verifiedSession = account.isLoggedIn,
                    )
                    _agyAcpAccount.value = resolved
                    return resolved
                }
            }
        }

        if (RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) {
            val status = v2Services.getAuthStatus(ProviderId.AGY, profile = profile).getOrNull()
            if (status != null) {
                val signedIn = status.phase == AuthPhase.SIGNED_IN
                val state = when (status.phase) {
                    AuthPhase.SIGNED_IN -> "authenticated"
                    AuthPhase.SIGNED_OUT, AuthPhase.EXPIRED, AuthPhase.ERROR -> "unauthenticated"
                    AuthPhase.UNKNOWN, AuthPhase.SIGNING_IN -> "unknown"
                }
                val resolved = AgyAcpAccount(
                    runtimeId = runtimeId,
                    state = state,
                    email = status.email ?: status.accountLabel,
                    offersGoogleLogin = !signedIn,
                    canLogout = signedIn,
                    version = null,
                    verifiedSession = signedIn,
                    verificationError = status.error,
                )
                _agyAcpAccount.value = resolved
                return resolved
            }
        }

        val fallback = AgyAcpAccount(
            runtimeId = runtimeId,
            state = "unknown",
            email = null,
            offersGoogleLogin = !AuthPreferences.currentRemoteMode,
            canLogout = false,
            version = null,
            verifiedSession = false,
        )
        _agyAcpAccount.value = fallback
        return fallback
    }

    fun prepareAgyTerminalLogin(): String = UUID.randomUUID().toString()
    fun finishAgyTerminalLogin(@Suppress("UNUSED_PARAMETER") id: String) {
        _agyAcpAccount.value = null
    }

    suspend fun signInAgy(@Suppress("UNUSED_PARAMETER") methodId: String = "oauth-personal"): AgyAcpAccount {
        val runtimeId = RuntimeEnvironments.current(app).id
        if (!AuthPreferences.currentRemoteMode && LocalServerManager.ownsAgyHub() &&
            LocalServerManager.currentAgyHubRpcBinding(runtimeId) == null
        ) {
            withTimeoutOrNull(45_000L) {
                LocalServerManager.ensureAgyHubStarted(app, runtimeId)?.join()
                LocalServerManager.agyHubStatuses.first { statuses ->
                    statuses[runtimeId]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                }
            }
        }

        AgyBridgeService.instance.clearNativeLoginFeedback()
        _agyLoginUrl.value = null
        val urlJob = scope.launch {
            AgyBridgeService.instance.loginUrlEvents.collect { url ->
                if (url.isNotBlank()) _agyLoginUrl.value = url
            }
        }
        var loginError: String? = null
        try {
            val pinned = AgyHubPinnedOperation.capture(
                if (LocalServerManager.ownsAgyHub()) runtimeId else null,
                strictAccount = false,
            )
            withContext(pinned) { AgyHubClient().login() }
                .onSuccess { result ->
                    if (result != null && !result.signedIn && !result.message.isNullOrBlank()) {
                        loginError = result.message
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    loginError = err.message ?: "Sign-in failed"
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            loginError = err.message ?: "Sign-in failed"
        } finally {
            urlJob.cancel()
            AgyBridgeService.instance.clearNativeLoginFeedback()
            _agyLoginUrl.value = null
        }

        val fresh = probeAgyAccount(runtimeId)
        return if (fresh.state != "authenticated" && !loginError.isNullOrBlank()) {
            fresh.copy(verificationError = loginError).also { _agyAcpAccount.value = it }
        } else {
            fresh
        }
    }

    suspend fun signOutAgy(): AgyAcpAccount {
        val runtimeId = RuntimeEnvironments.current(app).id
        if (!AuthPreferences.currentRemoteMode && LocalServerManager.ownsAgyHub() &&
            LocalServerManager.currentAgyHubRpcBinding(runtimeId) != null
        ) {
            runCatching {
                val pinned = AgyHubPinnedOperation.capture(runtimeId, strictAccount = false)
                withContext(pinned) { AgyHubClient().authLogout() }
            }
        }
        if (RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) {
            runCatching { v2Services.logoutAuth(AuthLogoutRequest(provider = ProviderId.AGY)) }
        }
        _agyAcpAccount.value = null
        return probeAgyAccount(runtimeId)
    }

    suspend fun syncAgyNativeHistory(): AcpHistorySync = AcpHistorySync(0, 0, 0)

    suspend fun applySelectedAgyRelease(
        @Suppress("UNUSED_PARAMETER") origin: RuntimeEnvironmentIdentity,
        @Suppress("UNUSED_PARAMETER") startIfStopped: Boolean = false,
    ) = Unit

    fun canReloadAgyPermissions(): Boolean = false
    fun reloadAgyPermissions(@Suppress("UNUSED_PARAMETER") fullAccess: Boolean): Boolean = false
    fun mcpUseObservations(
        @Suppress("UNUSED_PARAMETER") runtimeId: String,
        @Suppress("UNUSED_PARAMETER") workspace: String?,
    ): List<AgyMcpUseObservation> = emptyList()
}
