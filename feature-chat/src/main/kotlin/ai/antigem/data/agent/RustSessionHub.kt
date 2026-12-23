package ai.antigem.data.agent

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
    private val store: ChatSessionStore,
    private val scope: CoroutineScope,
    private val prepareChatHost: suspend () -> Unit = {},
    private val prepareAgySession: (suspend (String?) -> String?)? = null,
    private val preparePaseoSession: (suspend () -> String?)? = null,
    private val prepareDshSession: (suspend (String?) -> String?)? = null,
    private val dshRuntimeId: () -> String? = { null },
    private val dshRemoteIdentity: () -> Pair<String, String?>? = { null },
    private val dshDraftOptions: ((String?) -> kotlinx.serialization.json.JsonObject)? = null,
    private val prepareOpenCodeSession: (suspend (String?, String?, Boolean) -> Map<String, String>)? = null,
    private val openCodeDraftOptions: (() -> kotlinx.serialization.json.JsonObject)? = null,
    private val acpLaunch: (suspend (String, String, String?, String?) -> RustAcpRuntime.Bound?)? = null,
    private val profileProvider: () -> String = { "default" },
    private val prepareCodexCommand: (suspend (String, String, String?, kotlinx.serialization.json.JsonObject)
        -> AgclioSessionClient.CodexCommandBinding?)? = null,
) {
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
            prepareChatHost?.invoke()
            true
        }
    }

    private val backends = EnumMap<ProviderId, RustAgentChatBackend>(ProviderId::class.java)

    @Synchronized
    fun backend(provider: ProviderId): RustAgentChatBackend =
        backends.getOrPut(provider) {
            RustAgentChatBackend(
                provider = provider,
                prepareChatHost = prepareChatHost,
                prepareAgySession = prepareAgySession.takeIf { provider == ProviderId.AGY },
                preparePaseoSession = preparePaseoSession.takeIf { provider == ProviderId.PASEO },
                prepareDshSession = prepareDshSession.takeIf { provider == ProviderId.DSH },
                dshDraftOptions = dshDraftOptions.takeIf { provider == ProviderId.DSH },
                prepareOpenCodeSession = prepareOpenCodeSession.takeIf { provider == ProviderId.OPENCODE },
                openCodeDraftOptions = openCodeDraftOptions.takeIf { provider == ProviderId.OPENCODE },
                prepareClaudeSession = if (provider == ProviderId.CLAUDE) { key, params, existing ->
                    if (!AuthPreferences.isRemoteEndpoint()) {
                        val launch = JSONObject(params.toString())
                        launch.optString("permissionMode").takeIf(String::isNotBlank)
                            ?.let { launch.put("permission_mode", it) }
                        RustClaudeRuntime.prepareSend(key.conversationId, launch, existing, expectedProfile = key.profile)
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
