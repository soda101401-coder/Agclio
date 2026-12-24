package ai.antigem.data.agent

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustAcpRuntime
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.TeamControlClient
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.util.EnumMap
import org.json.JSONObject

/**
 * Single entry point in `feature-chat` owning one authenticated [AgclioSessionClient],
 * one [TeamControlClient], and lazily-created [RustAgentChatBackend] instances for all 7 providers.
 */
class RustSessionHub(
    private val application: android.app.Application,
    private val store: ChatSessionStore,
    private val scope: CoroutineScope,
) {
    fun chatStorageProfile(): String =
        if (AuthPreferences.isRemoteEndpoint()) "default" else AgentPersistentStorage.activeProfile(application)

    private val dshRemoteRoute = ai.antigem.data.agent.dsh.DshRemoteChatRoute(
        ai.antigem.data.agent.dsh.DshPreferences(application), ::chatStorageProfile,
    )
    private fun selectedDshRuntimeId(): String? =
        if (dshRemoteRoute.configured()) dshRemoteRoute.instance()
        else if (AuthPreferences.isRemoteEndpoint()) null
        else RuntimeEnvironments.current(application).id

    private suspend fun prepareDshChat(runtimeId: String?, userInitiated: Boolean): String? {
        if (dshRemoteRoute.configured()) {
            check(runtimeId == null || runtimeId.startsWith("dsh-remote-")) { "DSH 会话不属于当前远程连接" }
            return dshRemoteRoute.ensure()
        }
        val selected = selectedDshRuntimeId() ?: return null
        return ai.antigem.data.local.DshLocalRuntime.ensureStarted(
            application, autoInstallIfMissing = false, userInitiated = userInitiated,
            runtimeId = runtimeId ?: selected,
            stillRequested = { selected == selectedDshRuntimeId() },
        ).runtimeId
    }

    private val prepareChatHost: suspend () -> Unit = { LocalServerManager.prepareLocalChatHost(application) }
    private val prepareAgySession: suspend (String?) -> String? = { owner ->
        val runtimeId = owner ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val ready = LocalServerManager.prepareAgyChat(application, runtimeId)
        check(owner != null || ready == null || ai.antigem.data.local.RuntimeEnvironments.current(application).id == runtimeId) { "AGY Hub 运行环境已切换。" }
        ready
    }
    private val preparePaseoSession: suspend (String?) -> String? = { owner -> paseoBackend.prepareLocalSession(owner) }
    private val prepareDshSession: suspend (String?) -> String? = { prepareDshChat(it, true) }
    private val dshRuntimeId: () -> String? = ::selectedDshRuntimeId
    private val dshRemoteIdentity: () -> Pair<String, String?>? = dshRemoteRoute::identity
    private val dshDraftOptions: (String?) -> kotlinx.serialization.json.JsonObject = { id -> dshNativeChat.draftParams(id) }
    private val prepareOpenCodeSession: suspend (String?, String?, Boolean) -> Map<String, String> = { id, owner, start ->
        openCodeBackend.prepareNativeSessionHeaders(id, owner, start)
    }
    private val openCodeDraftOptions: () -> kotlinx.serialization.json.JsonObject = { openCodeBackend.draftOptions() }
    private val acpLaunch: suspend (String,String,String?,String?) -> RustAcpRuntime.Bound? = { profile, provider, cwd, owner ->
        ai.antigem.data.agent.acp.AcpSessionFacade.get(application).prepareNativeLaunch(profile, provider, cwd, owner)
    }
    private val profileProvider: () -> String = ::chatStorageProfile
    private val prepareCodexCommand: suspend (String,String,String?,kotlinx.serialization.json.JsonObject) -> AgclioSessionClient.CodexCommandBinding? = { profile,command,id,params ->
        codexBackend.prepareRustCommand(profile,command,id,params)
    }

    val codexPrefs by lazy { ai.antigem.data.agent.codex.CodexPreferences(application) }
    val codexBackend: ai.antigem.data.agent.codex.CodexSessionFacade by lazy {
        ai.antigem.data.agent.codex.CodexSessionFacade(application,scope,store,codexPrefs,backend(ProviderId.CODEX))
    }
    val openCodePrefs by lazy { ai.antigem.data.agent.opencode.OpenCodePreferences(application) }
    val openCodeBackend: ai.antigem.data.agent.opencode.OpenCodeSessionFacade by lazy {
        ai.antigem.data.agent.opencode.OpenCodeSessionFacade(application,scope,openCodePrefs,backend(ProviderId.OPENCODE))
    }
    private val dshNativeChat: ai.antigem.data.agent.dsh.DshNativeChat by lazy {
        ai.antigem.data.agent.dsh.DshNativeChat(backend(ProviderId.DSH),dshClient,::chatStorageProfile,::selectedDshRuntimeId,::prepareDshChat,scope,dshRemoteRoute)
    }
    val dshBackend: ai.antigem.data.agent.dsh.DshChatBackend by lazy {
        ai.antigem.data.agent.dsh.DshChatBackend(application,scope,store,dshNativeChat) { conv ->
            if (conv != null) store.currentConversation.value = conv
        }
    }
    val paseoBackend: ai.antigem.data.agent.paseo.PaseoV2Controller by lazy {
        ai.antigem.data.agent.paseo.PaseoV2Controller(context=application,scope=scope,v2=v2Services,rustBackendProvider={backend(ProviderId.PASEO)})
    }

    val client: AgclioSessionClient = AgclioSessionClient(
        baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
        prepareCodexCommand = prepareCodexCommand,
        requestAuthorizer = { req ->
            RustPublicServices.routeSharedBridge(
                req,
                RustPublicServices.sharedBridgeScope(),
                AgclioSessionClient.CAPABILITY,
            )
        },
    )

    val dshClient: AgclioSessionClient = AgclioSessionClient(
        baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
        requestAuthorizer = { request ->
            val instance = request.header(AgclioSessionClient.INSTANCE_ID_HEADER)
            if (instance?.startsWith("dsh-remote-") == true || dshRemoteIdentity() != null) {
                if (instance.isNullOrBlank() || instance != dshRuntimeId())
                    throw java.io.IOException("DSH 远程连接尚未就绪或已切换")
                RustPublicServices.route(request) ?: throw java.io.IOException("本机 Rust Bridge 不可用")
            } else RustPublicServices.routeSharedBridge(
                request, RustPublicServices.sharedBridgeScope(), AgclioSessionClient.CAPABILITY,
            )
        },
    )
    val teamControl: TeamControlClient = TeamControlClient(
        baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
        requestAuthorizer = { req ->
            RustPublicServices.routeSharedBridge(
                req,
                RustPublicServices.sharedBridgeScope(),
                "team-control-v1",
            )
        },
    )

    val v2Services: AgclioV2ServicesClient = AgclioV2ServicesClient(
        baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
        requestAuthorizer = { req ->
            RustPublicServices.routeSharedBridge(
                req,
                RustPublicServices.sharedBridgeScope(),
                AgclioSessionClient.CAPABILITY,
            )
        },
    ).apply {
        onWakeRequired = {
            prepareChatHost()
            true
        }
    }

    private val backends = EnumMap<ProviderId, RustAgentChatBackend>(ProviderId::class.java)

    @Synchronized
    fun backend(provider: ProviderId): RustAgentChatBackend =
        backends.getOrPut(provider) {
            RustAgentChatBackend(
                provider = provider,
                attachmentContext = application,
                prepareChatHost = prepareChatHost,
                prepareAgySession = prepareAgySession.takeIf { provider == ProviderId.AGY },
                preparePaseoSession = preparePaseoSession.takeIf { provider == ProviderId.PASEO },
                prepareDshSession = prepareDshSession.takeIf { provider == ProviderId.DSH },
                dshDraftOptions = dshDraftOptions.takeIf { provider == ProviderId.DSH },
                prepareOpenCodeSession = prepareOpenCodeSession.takeIf { provider == ProviderId.OPENCODE },
                openCodeDraftOptions = openCodeDraftOptions.takeIf { provider == ProviderId.OPENCODE },
                prepareClaudeSession = if (provider == ProviderId.CLAUDE) { key, params, existing, runtimeId ->
                    if (!AuthPreferences.isRemoteEndpoint()) {
                        val launch = JSONObject(params.toString())
                        RustClaudeRuntime.prepareSend(key.conversationId, launch, existing, expectedProfile = key.profile, expectedRuntimeId = runtimeId)
                    }
                } else null,
                acpLaunch = acpLaunch.takeIf { provider == ProviderId.ACP },
                client = if (provider == ProviderId.DSH) dshClient else client,
                store = store,
                profileProvider = profileProvider,
                extraHeadersProvider = {
                    // Discovery and create need the foreground Hub. Bound native
                    // sessions always obtain their owner from Rust, not this hint.
                    if (provider == ProviderId.AGY) {
                        LocalServerManager.currentAgyHubRpcBinding()?.let {
                            mapOf("X-Agclio-Instance-Id" to it.runtimeId)
                        }.orEmpty()
                    } else if (provider == ProviderId.DSH) {
                        dshRuntimeId()?.let { mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to it) }.orEmpty()
                    } else emptyMap()
                },
                parentScope = scope,
                connectionIdentity = {
                    (if (provider == ProviderId.DSH) dshRemoteIdentity() else null)
                        ?: (RustPublicServices.sharedBridgeScope() to
                            if (AuthPreferences.isRemoteEndpoint()) null else LocalServerManager.rustHostConnection().generation)
                },
            )
        }

    fun backendFor(kind: AgentKind): RustAgentChatBackend = when (kind) {
        AgentKind.CODEX -> backend(ProviderId.CODEX)
        AgentKind.CLAUDE -> backend(ProviderId.CLAUDE)
        AgentKind.OPENCODE -> backend(ProviderId.OPENCODE)
        AgentKind.DSH -> backend(ProviderId.DSH)
        AgentKind.AGY -> backend(ProviderId.AGY)
    }

    fun backendFor(conversation: Conversation): RustAgentChatBackend =
        backend(conversation.toProviderId())

    @Synchronized
    fun allInitializedBackends(): List<RustAgentChatBackend> = backends.values.toList()

    fun runStatesFor(providers: Collection<ProviderId>): Flow<List<AgentRunSnapshot>> {
        val list = providers.map { backend(it).runState }
        return combine(list) { it.toList() }
    }

    @Synchronized
    fun detachAll() {
        backends.values.forEach { it.detach() }
    }

    @Synchronized
    fun detachAllExcept(keep: ProviderId?) {
        for ((provider, backend) in backends) {
            if (provider != keep) backend.detach()
        }
    }
}
