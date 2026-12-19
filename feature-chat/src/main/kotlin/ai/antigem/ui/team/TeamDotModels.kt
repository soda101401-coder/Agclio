package ai.antigem.ui.team

import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlRecoveryStats
import ai.antigem.data.local.TeamControlTask
import ai.antigem.domain.model.AgentKind
import androidx.compose.runtime.Immutable

@Immutable
data class TeamDotModelOption(
    val agentKind: AgentKind,
    val modelId: String,
    val displayName: String,
    val selected: Boolean = false,
)

@Immutable
data class TeamDotRosterMember(
    val agentKind: AgentKind,
    val displayName: String,
    val activeTaskCount: Int = 0,
    val isCoordinator: Boolean = false,
)

/**
 * Pure dual-sided IM thread items (aligned with Dots consumer chat flow).
 * Background execution nodes stay tucked inside the top-avatar sheet instead of
 * cluttering the chat stream.
 */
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
    data class DotBubble(
        override val id: String,
        val text: String,
        override val timestampMs: Long,
        val isAck: Boolean = false,
        val isCallSummary: Boolean = false,
        val callDurationSec: Int = 0,
    ) : TeamDotThreadItem
}

@Immutable
internal data class TeamDotUiState(
    val rootSessionId: String = DEFAULT_TEAM_DOT_ROOT_ID,
    val activeThreadId: String = "",
    val threads: List<TeamDotThreadMeta> = emptyList(),
    val coordinatorAgent: AgentKind = AgentKind.AGY,
    val coordinatorModelId: String = "",
    val coordinatorDisplayName: String = "Dot",
    val modelOptions: List<TeamDotModelOption> = emptyList(),
    val reasoningOption: TeamDotReasoningOption? = null,
    val fastVoiceTarget: TeamDotFastVoiceTarget? = null,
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
