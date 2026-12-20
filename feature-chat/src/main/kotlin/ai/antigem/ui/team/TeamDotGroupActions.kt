package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.agent.team.DotGroupTurnResult
import ai.antigem.data.agent.team.DotIsolatedSessionRegistry
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.chat.ChatViewModel
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Encapsulates WeChat/Telegram-style group owner management, avatar nudge ("拍一拍"),
 * pinned message toggles, shared group files, and isolated one-tap group discussion digests.
 */
internal class TeamDotGroupActions(
    private val appContext: Context,
    private val viewModel: ChatViewModel,
    private val prefs: TeamDotPreferences,
    private val convStore: TeamDotConversationStore,
    private val group: GroupChatRouter,
    private val scope: CoroutineScope,
) {
    private val _isSummarizing = MutableStateFlow(false)
    val isSummarizing: StateFlow<Boolean> = _isSummarizing.asStateFlow()

    fun appendNotice(text: String, kind: SystemNoticeKind = SystemNoticeKind.INFO) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val threadId = convStore.activeThreadId.value
        convStore.appendMessage(
            threadId = threadId,
            item = TeamDotThreadItem.SystemNotice(
                id = "notice-${UUID.randomUUID().toString().take(8)}",
                timestampMs = System.currentTimeMillis(),
                text = clean,
                kind = kind,
            ),
        )
    }

    fun updateGroupProfile(
        groupName: String,
        groupAvatarEmoji: String,
        ownerNickname: String,
        ownerAvatarEmoji: String,
    ) {
        val prevName = prefs.config.value.groupName.trim()
        prefs.updateGroupProfile(groupName, groupAvatarEmoji, ownerNickname, ownerAvatarEmoji)
        val nextName = groupName.trim()
        if (nextName.isNotEmpty() && nextName != prevName) {
            appendNotice(
                appContext.getString(R.string.team_dot_notice_group_renamed, nextName),
                SystemNoticeKind.RENAME,
            )
        }
    }

    fun updateGroupAnnouncement(text: String, notifyAll: Boolean) {
        val clean = text.trim()
        prefs.updateGroupAnnouncement(clean)
        if (clean.isEmpty()) return
        val snippet = clean.replace('\n', ' ').take(48)
        appendNotice(
            appContext.getString(
                if (notifyAll) R.string.team_dot_notice_announcement_notify_all else R.string.team_dot_notice_announcement_updated,
                snippet,
            ),
            SystemNoticeKind.ANNOUNCEMENT,
        )
    }

    fun addGroupMember(
        option: TeamDotModelOption,
        displayName: String = option.displayName,
        roleTitle: String = "",
        persona: String = "",
        mentionOnly: Boolean = false,
        avatarEmoji: String = "",
    ): GroupMemberConfig? {
        val created = prefs.addGroupMember(
            option = option,
            displayName = displayName,
            roleTitle = roleTitle,
            persona = persona,
            mentionOnly = mentionOnly,
            avatarEmoji = avatarEmoji,
        ) ?: return null
        appendNotice(
            appContext.getString(R.string.team_dot_notice_member_joined, created.displayName),
            SystemNoticeKind.MEMBER_JOIN,
        )
        return created
    }

    fun updateGroupMember(memberId: String, transform: (GroupMemberConfig) -> GroupMemberConfig) {
        val updated = prefs.updateGroupMember(memberId, transform) ?: return
        // Close warm member session so updated displayName/roleTitle/persona reloads on next turn.
        viewModel.teamRuntime.dotGroup.closeMember(convStore.activeThreadId.value, updated.memberId)
    }

    fun removeGroupMember(memberId: String) {
        val removed = prefs.removeGroupMember(memberId) ?: return
        group.onMemberRemoved(convStore.activeThreadId.value, memberId)
        appendNotice(
            appContext.getString(R.string.team_dot_notice_member_removed, removed.displayName),
            SystemNoticeKind.MEMBER_LEAVE,
        )
    }

    fun togglePinMessage(target: TeamDotMessageMenuTarget) {
        val pinned = prefs.togglePinMessage(
            sourceMessageId = target.messageId,
            senderName = target.senderName,
            content = target.text,
        )
        val snippet = target.text.replace('\n', ' ').trim().take(36)
        appendNotice(
            appContext.getString(
                if (pinned) R.string.team_dot_notice_message_pinned else R.string.team_dot_notice_message_unpinned,
                snippet,
            ),
            SystemNoticeKind.PIN,
        )
    }

    fun unpinMessage(pinId: String) {
        prefs.unpinMessage(pinId)
    }

    fun addGroupFile(title: String, content: String): TeamDotGroupFile? {
        val created = prefs.addGroupFile(title, content) ?: return null
        appendNotice(
            appContext.getString(R.string.team_dot_notice_file_added, created.title),
            SystemNoticeKind.FILE_UPDATE,
        )
        return created
    }

    fun removeGroupFile(fileId: String) {
        prefs.removeGroupFile(fileId)
    }

    fun nudgeGroupMember(memberId: String) {
        val cfg = prefs.config.value
        val enabled = viewModel.enabledAgents.value
        val activeMembers = cfg.groupMembers.filter {
            (enabled.isEmpty() || it.agentKind in enabled) && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
        }
        val member = activeMembers.firstOrNull { it.memberId == memberId } ?: return
        val threadId = convStore.activeThreadId.value
        appendNotice(
            appContext.getString(R.string.team_dot_notice_nudged_member, member.displayName),
            SystemNoticeKind.NUDGE,
        )
        val ownerName = cfg.ownerNickname.trim().ifBlank { "User" }
        val nudgePrompt = "$ownerName nudged you (${member.displayName}) in the group chat. " +
            "Briefly chime in, react, or share your take on the latest topic in your own voice."
        group.nudge(
            roomId = threadId,
            member = member,
            members = activeMembers,
            config = cfg,
            nudgeText = nudgePrompt,
        )
    }

    fun summarizeGroupDiscussion(saveToAnnouncement: Boolean) {
        if (_isSummarizing.value) return
        val threadId = convStore.activeThreadId.value
        val cfg = prefs.config.value
        val transcript = convStore.messagesOfThread(threadId)
        val topic = transcript.drop(transcript.indexOfLast { it is TeamDotThreadItem.TopicDivider } + 1)
        val lines = topic.mapNotNull { item ->
            when (item) {
                is TeamDotThreadItem.UserBubble -> {
                    val owner = cfg.ownerNickname.trim().ifBlank { "User" }
                    item.text.trim().takeIf { it.isNotEmpty() }?.let { "[$owner] $it" }
                }
                is TeamDotThreadItem.DotBubble -> {
                    if (item.failed || item.groupStatus != GroupBubbleStatus.COMPLETED) null
                    else item.text.trim().takeIf { it.isNotEmpty() }?.let {
                        val who = item.senderName?.takeIf { n -> n.isNotBlank() } ?: "Dot"
                        "[$who] $it"
                    }
                }
                is TeamDotThreadItem.TopicDivider, is TeamDotThreadItem.SystemNotice -> null
            }
        }.takeLast(24)
        if (lines.isEmpty()) return

        val enabled = viewModel.enabledAgents.value
        val candidate = cfg.groupMembers.firstOrNull {
            !it.isLurker && (enabled.isEmpty() || it.agentKind in enabled) && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
        } ?: cfg.groupMembers.firstOrNull {
            (enabled.isEmpty() || it.agentKind in enabled) && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
        } ?: return

        _isSummarizing.value = true
        scope.launch {
            val summaryRoomId = "$threadId:summary"
            try {
                val prompt = buildString {
                    appendLine("Summarize the following group chat into concise, structured key takeaways and decisions (under 220 Chinese chars or 150 English words). Reply in the same language as the chat, plain text only:")
                    appendLine()
                    var budget = 5_000
                    for (line in lines) {
                        val clipped = line.take(360)
                        if (clipped.length > budget) break
                        appendLine(clipped)
                        budget -= clipped.length
                    }
                }
                val result = withTimeoutOrNull(60_000L) {
                    viewModel.teamRuntime.dotGroup.runMemberTurn(
                        roomId = summaryRoomId,
                        memberId = "summary:${candidate.agentKind.name.lowercase()}",
                        kind = candidate.agentKind,
                        modelId = candidate.modelId,
                        displayName = candidate.displayName,
                        initialPrompt = { prompt },
                        roomPrompt = prompt,
                        reasoningEffort = TeamDotEffortPolicy.EFFORT_LOW,
                        pureChat = true,
                        onSession = { sessionId ->
                            DotIsolatedSessionRegistry.get(appContext).register(sessionId)
                        },
                        onText = {},
                    )
                }
                val summaryText = (result as? DotGroupTurnResult.Completed)?.text?.trim().orEmpty()
                if (summaryText.isNotEmpty()) {
                    if (saveToAnnouncement) {
                        updateGroupAnnouncement(summaryText, notifyAll = false)
                    } else {
                        val bubbleId = "summary-${UUID.randomUUID().toString().take(8)}"
                        val senderLabel = appContext.getString(R.string.team_dot_summary_sender_label)
                        convStore.appendMessage(
                            threadId = threadId,
                            item = TeamDotThreadItem.DotBubble(
                                id = bubbleId,
                                text = summaryText,
                                timestampMs = System.currentTimeMillis(),
                                groupMemberId = candidate.memberId,
                                senderAgent = candidate.agentKind,
                                senderName = senderLabel,
                                groupStatus = GroupBubbleStatus.COMPLETED,
                            ),
                        )
                        prefs.togglePinMessage(
                            sourceMessageId = bubbleId,
                            senderName = senderLabel,
                            content = summaryText,
                        )
                        appendNotice(
                            appContext.getString(R.string.team_dot_notice_summary_pinned),
                            SystemNoticeKind.PIN,
                        )
                    }
                }
            } finally {
                viewModel.teamRuntime.dotGroup.closeRoom(summaryRoomId)
                _isSummarizing.value = false
            }
        }
    }
}
