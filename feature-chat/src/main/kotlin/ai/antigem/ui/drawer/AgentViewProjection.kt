package ai.antigem.ui.drawer

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation

/** Antigravity CLI 1.6.0 Agent View 6-section priority order. */
enum class AgentViewSection {
    PINNED,
    NEEDS_YOU,
    WORKING,
    UNREAD,
    RECENT,
    OLDER,
}

data class AgentViewSectionGroup(
    val section: AgentViewSection,
    val conversations: List<Conversation>,
)

internal const val AGENT_VIEW_RECENT_WINDOW_MS: Long = 7L * 24L * 60L * 60L * 1000L

internal fun Conversation.isPinnedEffective(localPinnedIds: Set<String>): Boolean =
    pinned || id in localPinnedIds

internal fun Conversation.isNeedsYou(
    phase: AgentRunPhase? = null,
    childWait: AgentRunPhase? = null,
): Boolean {
    if (readOnly || hideFromConversationList) return false
    if (phase == AgentRunPhase.RECONNECTING || phase == AgentRunPhase.RATE_LIMITED ||
        phase == AgentRunPhase.IDLE || phase?.isTerminal == true
    ) return false
    if (phase == AgentRunPhase.WAITING_APPROVAL || phase == AgentRunPhase.WAITING_INPUT ||
        childWait == AgentRunPhase.WAITING_APPROVAL || childWait == AgentRunPhase.WAITING_INPUT
    ) return true
    val native = !paseo && acpProvider == null
    return phase == null && native &&
        (agent == AgentKind.DSH || agent == AgentKind.AGY) &&
        (awaitingApproval || waitingStepCount > 0)
}

internal fun Conversation.isWorkingEffective(
    phase: AgentRunPhase? = null,
    isHubOnline: Boolean = true,
): Boolean {
    if (hideFromConversationList) return false
    if (phase != null) {
        return phase.isActive &&
            phase != AgentRunPhase.WAITING_APPROVAL &&
            phase != AgentRunPhase.WAITING_INPUT
    }
    return isRunning && (isHubOnline || agent != AgentKind.AGY)
}

/**
 * Projects visible root conversations into the 6 Agent View priority sections:
 * Pinned -> Needs you -> Working -> Unread -> Recent -> Older.
 * Each conversation appears at most once in its highest-priority section.
 */
internal fun buildAgentViewSections(
    conversations: List<Conversation>,
    localPinnedIds: Set<String>,
    runStates: Map<String, AgentRunSnapshot> = emptyMap(),
    currentConversationId: String? = null,
    isHubOnline: Boolean = true,
    openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
    nowMs: Long = System.currentTimeMillis(),
    recentWindowMs: Long = AGENT_VIEW_RECENT_WINDOW_MS,
): List<AgentViewSectionGroup> {
    val buckets = AgentViewSection.entries.associateWith { ArrayList<Conversation>() }
    for (conv in conversations) {
        if (conv.hideFromConversationList) continue
        val phase = runStates[conv.id]
            ?.takeIf { it.conversationId == conv.id && it.agent == conv.agent }?.phase
        val native = !conv.paseo && conv.acpProvider == null
        val childWait = if (native && conv.agent == AgentKind.OPENCODE &&
            conv.parentConversationId != null
        ) openCodeChildWaits[conv.id] else null

        val section = when {
            conv.isPinnedEffective(localPinnedIds) -> AgentViewSection.PINNED
            conv.isNeedsYou(phase, childWait) -> AgentViewSection.NEEDS_YOU
            conv.isWorkingEffective(phase, isHubOnline) -> AgentViewSection.WORKING
            conv.hasUnread && conv.id != currentConversationId -> AgentViewSection.UNREAD
            conv.updatedAt <= 0L || (nowMs - conv.updatedAt) <= recentWindowMs -> AgentViewSection.RECENT
            else -> AgentViewSection.OLDER
        }
        buckets.getValue(section).add(conv)
    }
    return AgentViewSection.entries.mapNotNull { section ->
        val items = buckets.getValue(section)
        if (items.isEmpty()) null
        else AgentViewSectionGroup(
            section = section,
            conversations = items.sortedByDescending { it.updatedAt },
        )
    }
}

/**
 * Counts visible, non-archived sessions currently waiting for user approval or input.
 * Exported so the main chat top bar can display a closed-drawer "Needs you" badge.
 */
fun countNeedsYouSessions(
    conversations: List<Conversation>,
    runStates: Map<String, AgentRunSnapshot> = emptyMap(),
    excludeConversationId: String? = null,
    connectedAcpIds: Set<String> = emptySet(),
    unavailableNativeAgents: Set<AgentKind> = emptySet(),
    paseoConnected: Boolean = false,
    openCodeChildWaits: Map<String, AgentRunPhase> = emptyMap(),
): Int {
    val seenIds = HashSet<String>()
    var count = 0
    for (conv in conversations) {
        if (conv.id.isBlank() || conv.archived || conv.hideFromConversationList || conv.readOnly) continue
        if (excludeConversationId != null && conv.id == excludeConversationId) continue
        if (!seenIds.add(conv.id)) continue

        val live = when {
            conv.paseo -> paseoConnected
            conv.acpProvider != null -> conv.id in connectedAcpIds
            else -> conv.agent !in unavailableNativeAgents
        }
        if (!live) continue

        val phase = runStates[conv.id]
            ?.takeIf { it.conversationId == conv.id && it.agent == conv.agent }?.phase
        val native = !conv.paseo && conv.acpProvider == null
        val childWait = if (native && conv.agent == AgentKind.OPENCODE &&
            conv.parentConversationId != null
        ) openCodeChildWaits[conv.id] else null

        if (conv.isNeedsYou(phase, childWait)) {
            count++
        }
    }
    return count
}

/** Returns IDs of all archived conversations and their descendants. */
internal fun archivedConversationIds(conversations: List<Conversation>): Set<String> {
    if (conversations.none { it.archived }) return emptySet()
    val byId = conversations.associateBy { it.id }
    fun isArchived(c: Conversation): Boolean {
        var cur: Conversation? = c
        var hops = 0
        while (cur != null && hops++ < 32) {
            if (cur.archived) return true
            val p = cur.parentConversationId
            if (p == null || p == cur.id) return false
            cur = byId[p]
        }
        return false
    }
    return byId.values.filter(::isArchived).map { it.id }.toSet()
}

/** Combines local PinnedChats IDs with server-synced `Conversation.pinned` flags. */
internal fun combinePinnedIds(localPinnedIds: Set<String>, conversations: List<Conversation>): Set<String> =
    buildSet {
        addAll(localPinnedIds)
        for (conv in conversations) {
            if (conv.pinned) add(conv.id)
        }
    }
