package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.data.agent.LiveBackgroundTurn
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.local.AgyLocalSandbox
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RustAcpRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.RuntimeEnvironmentIdentity
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.session.AcpProviderConfigDto
import ai.antigem.data.session.AcpProviderSource
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    /** Resolve the selected provider in Rust, then provide only the Android executable plan. */
    suspend fun prepareNativeLaunch(
        profile: String,
        providerId: String,
        workspace: String?,
        retainedRuntimeId: String? = null,
    ): RustAcpRuntime.Bound? = withContext(Dispatchers.IO) {
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        check(AgentPersistentStorage.activeProfile(app) == profile) { "ACP storage profile changed" }
        fun selectedRuntime(): RuntimeEnvironment = if (retainedRuntimeId == null) RuntimeEnvironments.current(app)
            else checkNotNull(RuntimeEnvironments.byId(app, retainedRuntimeId)) { "Saved ACP runtime is not installed" }
        val runtime = selectedRuntime()
        check(runtime.isInstalled && runtime.supportsStdio) { "The selected ACP runtime cannot run stdio" }
        val provider = v2Services.resolveAcpProvider(providerId, runtime.id).getOrThrow()
        check(provider.id == providerId && provider.enabled &&
            (provider.detectedRuntimeId == null || provider.detectedRuntimeId == runtime.id)) {
            "ACP provider is unavailable in the selected runtime"
        }
        val cwd = workspace?.takeIf(String::isNotBlank)
            ?: provider.directory.takeIf(String::isNotBlank)
            ?: runtime.homePath
        val directory = RuntimeEnvironments.projectPathForRuntime(app, runtime, cwd)
        check(RuntimeEnvironments.isGuestDirectoryAccessible(app, runtime, directory)) {
            "ACP workspace is not available in the selected runtime"
        }
        val permissions = RustPermissionManager.acpLaunchPermissions(
            context = app,
            providerId = providerId,
            applyPermissionMode = true,
            agyFullAccess = providerId == "agy" && AcpPreferences.get(app).agyFullAccess,
            openCodeMode = if (providerId == "opencode") OpenCodePreferences(app).permissionMode.value else null,
        ).getOrThrow()
        val configured = checkNotNull(provider.command.firstOrNull()) { "Missing native ACP command" }
        val managed = if (providerId == "agy" || providerId == "opencode")
            RuntimeEnvironments.resolveManagedCli(runtime, providerId) else null
        val environment = provider.environment + permissions.extraEnv +
            AgentPersistentStorage.guestAgentEnvironment(app, runtime, profile)
        val executable = managed ?: runtime.resolveExecutable(configured, runtime.homePath, environment)
        if (providerId == "dsh") DshLocalRuntime.requireSupportedBinary(runtime, executable)
        if (providerId == "agy") AgyLocalSandbox.apply(app, runtime)
        check(!AuthPreferences.isRemoteEndpoint() && AgentPersistentStorage.activeProfile(app) == profile &&
            selectedRuntime().identity == runtime.identity) { "ACP launch route changed" }
        val command = listOf(executable) + provider.command.drop(1) + permissions.extraArgs
        RustAcpRuntime.bind(app, runtime, profile, providerId, directory, command, environment)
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

    fun sendPromptWithReceipt(
        conversationId: String,
        content: String,
        attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit,
    ): Boolean {
        val ok = sendPrompt(conversationId, content, attachments)
        if (!ok) onNotSent("ACP 会话未就绪")
        return ok
    }

    fun sendPromptWithReceipt(
        conversationId: String,
        content: String,
        attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit,
        @Suppress("UNUSED_PARAMETER") firstPrompt: AcpFirstPrompt?,
        onDispatched: (() -> Unit)?,
    ): Boolean {
        val ok = sendPrompt(conversationId, content, attachments)
        if (ok) onDispatched?.invoke() else onNotSent("ACP 会话未就绪")
        return ok
    }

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

    suspend fun probeAgyAccount(targetRuntimeId: String? = null): AgyAcpAccount =
        _agyAcpAccount.value ?: AgyAcpAccount(
            runtimeId = targetRuntimeId ?: RuntimeEnvironments.current(app).id,
            state = "unauthenticated",
            email = null,
            offersGoogleLogin = false,
            canLogout = false,
            version = null,
        )

    fun prepareAgyTerminalLogin(): String = UUID.randomUUID().toString()
    fun finishAgyTerminalLogin(@Suppress("UNUSED_PARAMETER") id: String) = Unit

    suspend fun signInAgy(@Suppress("UNUSED_PARAMETER") methodId: String = "oauth-personal"): AgyAcpAccount =
        probeAgyAccount()

    suspend fun signOutAgy(): AgyAcpAccount = probeAgyAccount()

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
