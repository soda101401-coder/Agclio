package com.agclio.ui.team

import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlRecoveryStats
import com.agclio.domain.model.AgentKind
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf

internal enum class TeamDotMode { COORDINATOR, GROUP_CHAT }

internal enum class GroupRoutingPolicy { MENTION_ONLY, AUTO_RELAY, ROUND_ROBIN, AUTONOMOUS }

internal enum class MemberActivityLevel { LURKER, MODERATE, CHATTY }

internal enum class GroupBubbleStatus { QUEUED, STREAMING, COMPLETED, ABORTED, FAILED }

internal enum class GroupReadStatus { READING, SPEAKING, READ, SPOKE, PASSED }

internal enum class DotChatStyle { NATURAL_CHAT, CONCISE_DIRECT, PLAYFUL_BUDDY }

internal enum class DotWorkProfile { PURE_CHAT, WORK }

internal enum class DotEmojiAnimationMode {
    PLAY_ONCE,
    LOOP,
    OFF,
}

internal val LocalDotEmojiAnimationMode = compositionLocalOf { DotEmojiAnimationMode.PLAY_ONCE }

internal enum class DotBubbleStyle {
    APPLE_BLUE,
    QQ_BLUE,
    WECHAT_GREEN,
    MINIMAL_WHITE,
    COOL_GRAY,
}

internal enum class SystemNoticeKind {
    INFO,
    MEMBER_JOIN,
    MEMBER_LEAVE,
    RENAME,
    ANNOUNCEMENT,
    NUDGE,
    PIN,
    FILE_UPDATE,
}

@Immutable
internal data class GroupMemberConfig(
    val memberId: String,
    val agentKind: AgentKind,
    val modelId: String,
    val displayName: String,
    val mentionHandle: String,
    val roleTitle: String = "",
    val persona: String = "",
    val mentionOnly: Boolean = false,
    val avatarEmoji: String = "",
    val activityLevel: MemberActivityLevel = if (mentionOnly) MemberActivityLevel.LURKER else MemberActivityLevel.MODERATE,
    val membershipId: String = "",
) {
    val isLurker: Boolean
        get() = mentionOnly || activityLevel == MemberActivityLevel.LURKER
}

internal val GroupMemberConfig.baseModelKey: String
    get() = memberId.substringBefore('#')

internal val TeamDotModelOption.groupMemberId: String
    get() = "${agentKind.name}:$modelId"

@Immutable
data class TeamDotModelOption(
    val agentKind: AgentKind,
    val modelId: String,
    val displayName: String,
    val selected: Boolean = false,
    val manufacturer: String = providerDisplayName(agentKind),
)

@Immutable
data class TeamDotRosterMember(
    val agentKind: AgentKind,
    val displayName: String,
    val activeTaskCount: Int = 0,
    val isCoordinator: Boolean = false,
)

@Immutable
internal data class TeamDotAttachment(
    val id: String,
    val name: String,
    val path: String = "",
    val isImage: Boolean = false,
    val localUri: String? = null,
    val size: Long = 0L,
    val mimeType: String? = null,
    val reference: Boolean = false,
    val isUploading: Boolean = false,
    val progress: Float = 1f,
    val videoAsset: DotVideoAssetRef? = null,
)

/** Receipt of an actual Rust-registered video project asset; never a CLI file reference. */
@Immutable
internal data class DotVideoAssetRef(
    val roomId: String, val profile: String, val planId: String, val assetId: String, val version: Int,
)

@Immutable
internal data class TeamDotReaction(
    val emoji: String,
    val count: Int = 1,
    val mine: Boolean = true,
)

/** The local user is one actor per message: a different selection replaces
 * their previous reaction; selecting it again removes only their contribution.
 * Other actor counts, if present in a stored record, remain untouched.
 */
internal fun toggleTeamDotReaction(current: List<TeamDotReaction>, emoji: String): List<TeamDotReaction> {
    val selected = emoji.trim()
    if (selected.isEmpty()) return current
    val removeOnly = current.any { it.emoji == selected && it.mine }
    val next = current.mapNotNull { existing ->
        if (!existing.mine) existing
        else if (existing.count <= 1) null
        else existing.copy(count = existing.count - 1, mine = false)
    }.toMutableList()
    if (!removeOnly) {
        val index = next.indexOfFirst { it.emoji == selected }
        if (index < 0) next += TeamDotReaction(selected)
        else next[index] = next[index].let { it.copy(count = (it.count.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), mine = true) }
    }
    return next
}

/** Adds an external (Agent) reaction without modifying the local user's `mine` flag. */
internal fun addExternalTeamDotReaction(current: List<TeamDotReaction>, emoji: String): List<TeamDotReaction> {
    val selected = emoji.trim()
    if (selected.isEmpty()) return current
    val next = current.toMutableList()
    val index = next.indexOfFirst { it.emoji == selected }
    if (index < 0) {
        next += TeamDotReaction(emoji = selected, count = 1, mine = false)
    } else {
        val existing = next[index]
        next[index] = existing.copy(count = (existing.count.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
    return next
}

internal fun TeamDotThreadItem.messageReactions(): List<TeamDotReaction>? = when (this) {
    is TeamDotThreadItem.UserBubble -> reactions
    is TeamDotThreadItem.DotBubble -> reactions
    else -> null
}

internal fun TeamDotThreadItem.withMessageReactions(reactions: List<TeamDotReaction>): TeamDotThreadItem = when (this) {
    is TeamDotThreadItem.UserBubble -> copy(reactions = reactions)
    is TeamDotThreadItem.DotBubble -> copy(reactions = reactions)
    else -> this
}

internal fun TeamDotThreadItem.canReact(): Boolean = when (this) {
    is TeamDotThreadItem.UserBubble -> true
    is TeamDotThreadItem.DotBubble -> !failed && groupStatus == GroupBubbleStatus.COMPLETED
    else -> false
}

@Immutable
internal data class TeamDotReplyRef(
    val messageId: String,
    val senderName: String,
    val snippet: String,
    val groupMemberId: String? = null,
    val senderAgent: AgentKind? = null,
)

@Immutable
internal data class TeamDotPinnedMessage(
    val id: String,
    val sourceMessageId: String,
    val senderName: String,
    val content: String,
    val pinnedAtMs: Long,
)

@Immutable
internal data class TeamDotGroupFile(
    val id: String,
    val title: String,
    val content: String,
    val updatedAtMs: Long,
)

/**
 * Pure dual-sided IM thread items (aligned with Dots consumer chat flow).
 * Background execution nodes stay tucked inside the top-avatar sheet instead of
 * cluttering the chat stream.
 */
@Immutable
internal sealed interface TeamDotThreadItem {
    val id: String
    val timestampMs: Long

    @Immutable
    data class UserBubble(
        override val id: String,
        val text: String,
        override val timestampMs: Long,
        val fromVoice: Boolean = false,
        val replyTo: TeamDotReplyRef? = null,
        val attachments: List<TeamDotAttachment> = emptyList(),
        val reactions: List<TeamDotReaction> = emptyList(),
    ) : TeamDotThreadItem

    @Immutable
    data class DotBubble(
        override val id: String,
        val text: String,
        override val timestampMs: Long,
        val isAck: Boolean = false,
        val isCallSummary: Boolean = false,
        val callDurationSec: Int = 0,
        val groupMemberId: String? = null,
        val senderMembershipId: String? = null,
        val senderAgent: AgentKind? = null,
        val senderName: String? = null,
        val groupStatus: GroupBubbleStatus = GroupBubbleStatus.COMPLETED,
        val errorReason: String? = null,
        val failed: Boolean = false,
        val replyTo: TeamDotReplyRef? = null,
        val stableKey: String = id,
        val executionTools: List<com.agclio.data.session.ToolRecord> = emptyList(),
        // Opaque Rust context state, attached only to a confirmed native Solo completion.
        val soloContextReceipt: String? = null,
        val reactions: List<TeamDotReaction> = emptyList(),
    ) : TeamDotThreadItem

    @Immutable
    data class TopicDivider(
        override val id: String,
        override val timestampMs: Long,
    ) : TeamDotThreadItem

    @Immutable
    data class SystemNotice(
        override val id: String,
        override val timestampMs: Long,
        val text: String,
        val kind: SystemNoticeKind = SystemNoticeKind.INFO,
    ) : TeamDotThreadItem
}

@Immutable
internal data class TeamDotUiState(
    val rootSessionId: String = DEFAULT_TEAM_DOT_ROOT_ID,
    val activeThreadId: String = "",
    val rooms: List<TeamDotRoomSummary> = emptyList(),
    val mode: TeamDotMode = TeamDotMode.COORDINATOR,
    val groupPresetId: String = "",
    val groupName: String = "",
    val groupAvatarEmoji: String = "",
    val ownerNickname: String = "",
    val ownerAvatarEmoji: String = "",
    val groupAnnouncement: String = "",
    val groupAnnouncementUpdatedAtMs: Long = 0L,
    val pinnedMessages: List<TeamDotPinnedMessage> = emptyList(),
    val groupFiles: List<TeamDotGroupFile> = emptyList(),
    val isSummarizingGroup: Boolean = false,
    val groupMembers: List<GroupMemberConfig> = emptyList(),
    val groupModelOptions: List<TeamDotModelOption> = emptyList(),
    val groupRoutingPolicy: GroupRoutingPolicy = GroupRoutingPolicy.ROUND_ROBIN,
    val workAdministrator: GroupAdministratorRef? = null,
    val maxRelayRounds: Int = 3,
    val groupRunning: Boolean = false,
    val groupReadingMemberIds: Set<String> = emptySet(),
    val groupReceipts: Map<String, Map<String, GroupReadStatus>> = emptyMap(),
    val coordinatorAgent: AgentKind = AgentKind.AGY,
    val coordinatorModelId: String = "",
    val coordinatorDisplayName: String = "Dot",
    val dotNickname: String = "",
    val dotAvatarEmoji: String = "",
    val modelOptions: List<TeamDotModelOption> = emptyList(),
    val reasoningOption: TeamDotReasoningOption? = null,
    val isAutoReasoning: Boolean = true,
    val dotWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
    val dotBuiltInEnabled: Boolean = true,
    val dotBuiltInTemplate: String? = null,
    val dotChatStyle: DotChatStyle = DotChatStyle.NATURAL_CHAT,
    val dotBubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    val dotEmojiAnimationMode: DotEmojiAnimationMode = DotEmojiAnimationMode.PLAY_ONCE,
    val dotCustomInstructions: String = "",
    val pinnedModelKeys: List<String> = emptyList(),
    val fastVoiceTarget: TeamDotFastVoiceTarget? = null,
    val roster: List<TeamDotRosterMember> = emptyList(),
    val timeline: List<TeamDotThreadItem> = emptyList(),
    val pendingAttachments: List<TeamDotAttachment> = emptyList(),
    val activeNodes: List<TeamControlNode> = emptyList(),
    val waitingApprovalNodes: List<TeamControlNode> = emptyList(),
    val completedNodes: List<TeamControlNode> = emptyList(),
    val interruptedNodes: List<TeamControlNode> = emptyList(),
    val heldMailboxCount: Int = 0,
    val pendingWakeupBatchCount: Int = 0,
    val recoveryStats: TeamControlRecoveryStats = TeamControlRecoveryStats(),
    val controlPlaneConnected: Boolean = false,
    val isSending: Boolean = false,
    val coordinatorTyping: Boolean = false,
    val coordinatorRunning: Boolean = false,
    val cancelingNodeIds: Set<String> = emptySet(),
)

@Immutable
internal data class TeamDotRoomSummary(
    val id: String,
    val title: String,
    val mode: TeamDotMode,
    val presetId: String = "",
    val avatarEmoji: String = "",
    val lastPreview: String = "",
    val updatedAtMs: Long = 0L,
    val memberCount: Int = 1,
)

const val DEFAULT_TEAM_DOT_ROOT_ID = "dot-main"

internal fun agentDisplayName(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> "AGY"
    AgentKind.CODEX -> "Codex"
    AgentKind.CLAUDE -> "Claude"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.DSH -> "DSH"
}

internal fun providerDisplayName(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> "Google"
    AgentKind.CODEX -> "OpenAI"
    AgentKind.CLAUDE -> "Anthropic"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.DSH -> "DeepSeek"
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
