package ai.antigem.ui.team

import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.TeamControlRecoveryStats
import ai.antigem.data.local.TeamControlTask
import ai.antigem.domain.model.AgentKind
import androidx.compose.runtime.Immutable

@Immutable
data class TeamDotRosterMember(
    val agentKind: AgentKind,
    val displayName: String,
    val activeTaskCount: Int = 0,
    val isCoordinator: Boolean = false,
)

@Immutable
sealed interface TeamDotThreadItem {
    val id: String
    val timestampMs: Long

    @Immutable
    data class UserBubble(
        override val id: String,
        val text: String,
        override val timestampMs: Long,
        val fromVoice: Boolean = false,
    ) : TeamDotThreadItem

    @Immutable
    data class CoordinatorBubble(
        override val id: String,
        val text: String,
        val agentKind: AgentKind,
        val modelLabel: String,
        override val timestampMs: Long,
        val isStreaming: Boolean = false,
    ) : TeamDotThreadItem

    @Immutable
    data class DispatchNotice(
        override val id: String,
        val childSessionId: String,
        val rootSessionId: String,
        val title: String,
        val agentKind: AgentKind,
        val modelId: String,
        val status: TeamControlNodeStatus,
        val summary: String,
        val readOnly: Boolean,
        override val timestampMs: Long,
    ) : TeamDotThreadItem

    @Immutable
    data class CoalescedUpdate(
        override val id: String,
        val senderId: String,
        val body: String,
        val noticeCount: Int,
        override val timestampMs: Long,
    ) : TeamDotThreadItem

    @Immutable
    data class ApprovalPrompt(
        override val id: String,
        val sessionId: String,
        val title: String,
        val detail: String,
        val agentKind: AgentKind,
        val resolved: Boolean = false,
        val approved: Boolean? = null,
        override val timestampMs: Long,
    ) : TeamDotThreadItem

    @Immutable
    data class CallSummary(
        override val id: String,
        val durationSec: Int,
        val coordinatorLabel: String,
        val summaryText: String,
        override val timestampMs: Long,
    ) : TeamDotThreadItem
}

@Immutable
data class TeamDotUiState(
    val rootSessionId: String = DEFAULT_TEAM_DOT_ROOT_ID,
    val coordinatorAgent: AgentKind = AgentKind.AGY,
    val roster: List<TeamDotRosterMember> = emptyList(),
    val timeline: List<TeamDotThreadItem> = emptyList(),
    val activeNodes: List<TeamControlNode> = emptyList(),
    val waitingApprovalNodes: List<TeamControlNode> = emptyList(),
    val completedNodes: List<TeamControlNode> = emptyList(),
    val interruptedNodes: List<TeamControlNode> = emptyList(),
    val tasks: List<TeamControlTask> = emptyList(),
    val heldMailboxCount: Int = 0,
    val pendingWakeupBatchCount: Int = 0,
    val recoveryStats: TeamControlRecoveryStats = TeamControlRecoveryStats(),
    val controlPlaneConnected: Boolean = false,
    val isSending: Boolean = false,
    val cancelingNodeIds: Set<String> = emptySet(),
    val degradedToQueueNotice: Boolean = false,
)

const val DEFAULT_TEAM_DOT_ROOT_ID = "dot-main"

internal fun agentDisplayName(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> "AGY"
    AgentKind.CODEX -> "Codex"
    AgentKind.CLAUDE -> "Claude"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.DSH -> "DSH"
}

internal fun parseAgentKindOrDefault(raw: String?, fallback: AgentKind = AgentKind.AGY): AgentKind {
    val norm = raw?.trim()?.uppercase().orEmpty()
    return when {
        norm.contains("CODEX") -> AgentKind.CODEX
        norm.contains("CLAUDE") -> AgentKind.CLAUDE
        norm.contains("OPENCODE") -> AgentKind.OPENCODE
        norm.contains("DSH") -> AgentKind.DSH
        norm.contains("AGY") -> AgentKind.AGY
        else -> fallback
    }
}
