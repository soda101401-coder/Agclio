package com.agclio.data.agent

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.toProviderId
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.CoroutineScope
import java.util.EnumMap

/**
 * Single entry point in `feature-chat` owning one authenticated [AgclioSessionClient]
 * and lazily-created [RustAgentChatBackend] instances for all 7 providers.
 */
class RustSessionHub(
    private val application: android.app.Application,
    private val store: ChatSessionStore,
    private val scope: CoroutineScope,
) {
    fun chatStorageProfile(): String =
        if (AuthPreferences.isRemoteEndpoint()) "default" else AgentPersistentStorage.activeProfile(application)

    private val dshRemoteRoute = com.agclio.data.agent.dsh.DshRemoteChatRoute(
        com.agclio.data.agent.dsh.DshPreferences(application), ::chatStorageProfile,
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
        LocalServerManager.prepareLocalChatHost(application)
        check(selected == selectedDshRuntimeId()) { "DSH 运行环境已切换" }
        return runtimeId ?: selected
    }

    private val prepareChatHost: suspend () -> Unit = { LocalServerManager.prepareLocalChatHost(application) }
    private val prepareDirectDsh: suspend (String?) -> String? = { owner ->
        check(dshRemoteRoute.configured()) { "DSH 远程连接已切换" }
        prepareDshChat(owner,true)
    }
    private val dshRuntimeId: () -> String? = ::selectedDshRuntimeId
    private val dshRemoteIdentity: () -> Pair<String, String?>? = dshRemoteRoute::identity
    private val profileProvider: () -> String = ::chatStorageProfile
    private val prepareCodexCommand: suspend (String,String,String?,kotlinx.serialization.json.JsonObject) -> AgclioSessionClient.CodexCommandBinding? = { profile,command,id,params ->
        codexBackend.prepareRustCommand(profile,command,id,params)
    }

    val codexPrefs by lazy { com.agclio.data.agent.codex.CodexPreferences(application) }
    val codexBackend: com.agclio.data.agent.codex.CodexSessionFacade by lazy {
        com.agclio.data.agent.codex.CodexSessionFacade(application,scope,store,codexPrefs,backend(ProviderId.CODEX))
    }
    val openCodePrefs by lazy { com.agclio.data.agent.opencode.OpenCodePreferences(application) }
    val openCodeBackend: com.agclio.data.agent.opencode.OpenCodeSessionFacade by lazy {
        com.agclio.data.agent.opencode.OpenCodeSessionFacade(application,scope,openCodePrefs,backend(ProviderId.OPENCODE))
    }
    private val dshNativeChat: com.agclio.data.agent.dsh.DshNativeChat by lazy {
        com.agclio.data.agent.dsh.DshNativeChat(backend(ProviderId.DSH),dshClient,::chatStorageProfile,::selectedDshRuntimeId,::prepareDshChat,scope,dshRemoteRoute)
    }
    val dshBackend: com.agclio.data.agent.dsh.DshChatBackend by lazy {
        com.agclio.data.agent.dsh.DshChatBackend(application, scope, dshNativeChat)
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
                prepareDirectDsh = prepareDirectDsh.takeIf { provider == ProviderId.DSH },
                selectedRuntimeIntent = {
                    if (AuthPreferences.isRemoteEndpoint() || (provider == ProviderId.DSH && dshRemoteRoute.configured())) null
                    else if (provider==ProviderId.CODEX) store.currentConversation.value?.id?.let(codexBackend::nativeRuntimeId) ?: RuntimeEnvironments.current(application).id
                    else RuntimeEnvironments.current(application).id
                },
                client = if (provider == ProviderId.DSH) dshClient else client,
                store = store,
                profileProvider = profileProvider,
                extraHeadersProvider = {
                    if (provider == ProviderId.DSH && dshRemoteRoute.configured()) {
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

    @Synchronized
    fun detachAllExcept(keep: ProviderId?) {
        for ((provider, backend) in backends) {
            if (provider != keep) backend.detach()
        }
    }
}
