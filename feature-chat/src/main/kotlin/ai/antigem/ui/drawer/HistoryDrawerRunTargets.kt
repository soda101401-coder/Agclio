package ai.antigem.ui.drawer

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation

internal enum class DrawerRunKind(val needsUser: Boolean) {
    APPROVAL(true), REPLY(true), NEEDS_USER(true), WORKING(false)
}

internal data class DrawerRunTarget(val conversation: Conversation, val kind: DrawerRunKind)

private data class DrawerRunIdentity(
    val owner: String,
    val cloudProjectId: String?,
    val sessionId: String,
)

private fun Conversation.drawerRunIdentity(): DrawerRunIdentity = DrawerRunIdentity(
    owner = when {
        paseo -> "paseo"
        acpProvider != null -> "acp:$acpProvider"
        else -> "native:${agent.name}"
    },
    cloudProjectId = cloudProjectId,
    sessionId = sessionId.ifBlank { id },
)

/** A live view of the drawer's conversation scope, independent of collapsed workspace or child rows. */
internal fun historyDrawerRunTargets(
    conversations: List<Conversation>,
    currentConversationId: String?,
    runStates: Map<String, AgentRunSnapshot>,
    connectedAcpIds: Set<String> = emptySet(),
    unavailableNativeAgents: Set<AgentKind> = emptySet(),
    paseoConnected: Boolean = false,
    openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
): List<DrawerRunTarget> {
    val currentIdentity = conversations.firstOrNull { it.id == currentConversationId }?.drawerRunIdentity()
    val waiting = ArrayList<DrawerRunTarget>()
    val working = ArrayList<DrawerRunTarget>()
    for (conversation in conversations) {
        if (conversation.hideFromConversationList) continue
        if (conversation.id.isBlank() || conversation.id == currentConversationId ||
            conversation.drawerRunIdentity() == currentIdentity
        ) continue
        val live = when {
            conversation.paseo -> paseoConnected
            conversation.acpProvider != null -> conversation.id in connectedAcpIds
            else -> conversation.agent !in unavailableNativeAgents
        }
        if (!live) continue

        val phase = runStates[conversation.id]
            ?.takeIf { it.conversationId == conversation.id && it.agent == conversation.agent }?.phase
        val native = !conversation.paseo && conversation.acpProvider == null
        val childWait = if (native && conversation.agent == AgentKind.OPENCODE &&
            conversation.parentConversationId != null
        ) openCodeChildWaits[conversation.id] else null
        val kind = when {
            // A definitive live phase takes precedence over an older catalogue badge.
            phase == AgentRunPhase.RECONNECTING || phase == AgentRunPhase.RATE_LIMITED ||
                phase == AgentRunPhase.IDLE || phase?.isTerminal == true -> null
            phase == AgentRunPhase.WAITING_APPROVAL || childWait == AgentRunPhase.WAITING_APPROVAL ->
                DrawerRunKind.APPROVAL
            phase == AgentRunPhase.WAITING_INPUT || childWait == AgentRunPhase.WAITING_INPUT ->
                DrawerRunKind.REPLY
            // Rust's scoped session summary exposes pending requests for every provider.
            phase == null && (conversation.waitingStepCount > 0 ||
                (native && (conversation.agent == AgentKind.DSH || conversation.agent == AgentKind.AGY) &&
                    conversation.awaitingApproval)) ->
                DrawerRunKind.NEEDS_USER
            phase?.isActive ?: conversation.isRunning -> DrawerRunKind.WORKING
            else -> null
        } ?: continue
        when {
            !kind.needsUser -> working.add(DrawerRunTarget(conversation, kind))
            !conversation.readOnly -> waiting.add(DrawerRunTarget(conversation, kind))
        }
    }
    val ids = HashSet<String>()
    val sessions = HashSet<DrawerRunIdentity>()
    return (waiting + working).filter { target ->
        val conversation = target.conversation
        val identity = conversation.drawerRunIdentity()
        if (conversation.id in ids || identity in sessions) false else {
            ids.add(conversation.id)
            sessions.add(identity)
            true
        }
    }
}
