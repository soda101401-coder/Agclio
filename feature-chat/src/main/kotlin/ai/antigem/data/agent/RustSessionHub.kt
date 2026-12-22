package ai.antigem.data.agent

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.TeamControlClient
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CoroutineScope
import java.util.EnumMap

/**
 * Single entry point in `feature-chat` owning one authenticated [AgclioSessionClient],
 * one [TeamControlClient], and lazily-created [RustAgentChatBackend] instances for all 7 providers.
 */
class RustSessionHub(
    private val store: ChatSessionStore,
    private val scope: CoroutineScope,
    private val profileProvider: () -> String = { "default" },
) {
    val client: AgclioSessionClient = AgclioSessionClient(
        baseUrlProvider = { AuthPreferences.currentBridgeHttpUrl },
        requestAuthorizer = { req ->
            RustPublicServices.routeSharedBridge(
                req,
                RustPublicServices.sharedBridgeScope(),
                AgclioSessionClient.CAPABILITY,
            )
        },
        wsRequestAuthorizer = { req -> RustPublicServices.route(req) ?: req },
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

    private val backends = EnumMap<ProviderId, RustAgentChatBackend>(ProviderId::class.java)

    @Synchronized
    fun backend(provider: ProviderId): RustAgentChatBackend =
        backends.getOrPut(provider) {
            RustAgentChatBackend(
                provider = provider,
                client = client,
                store = store,
                profileProvider = profileProvider,
                parentScope = scope,
            )
        }

    fun backendFor(kind: AgentKind): RustAgentChatBackend = when (kind) {
        AgentKind.CODEX -> backend(ProviderId.CODEX)
        AgentKind.CLAUDE -> backend(ProviderId.CLAUDE)
        AgentKind.OPENCODE -> backend(ProviderId.OPENCODE)
        AgentKind.DSH -> backend(ProviderId.DSH)
        AgentKind.AGY -> backend(ProviderId.AGY)
    }

    @Synchronized
    fun detachAll() {
        backends.values.forEach { it.detach() }
    }
}
