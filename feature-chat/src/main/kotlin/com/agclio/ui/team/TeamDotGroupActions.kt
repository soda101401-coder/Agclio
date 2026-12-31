package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.data.agent.team.DotGroupTurnResult
import com.agclio.data.agent.team.DotIsolatedSessionRegistry
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.teamGroupFiles
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.chat.ChatViewModel
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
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
    private val groupFileRequests = Mutex()

    fun appendNotice(
        text: String,
        kind: SystemNoticeKind = SystemNoticeKind.INFO,
        threadId: String = convStore.activeThreadId.value,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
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
        val roomId = currentGroupRoom() ?: return
        val prevName = prefs.config.value.groupName.trim()
        scope.launch {
            groupFileRequests.withLock {
                val saved = groupFileRequest(
                    roomId,
                    JSONObject()
                        .put("action", "set_profile")
                        .put("group_name", groupName)
                        .put("group_avatar_emoji", groupAvatarEmoji)
                        .put("owner_nickname", ownerNickname)
                        .put("owner_avatar_emoji", ownerAvatarEmoji),
                ) ?: return@withLock
                convStore.updateRoomMeta(
                    roomId = roomId,
                    title = groupName,
                    avatarEmoji = groupAvatarEmoji,
                )
                val nextName = saved.groupName.trim()
                if (nextName.isNotEmpty() && nextName != prevName) {
                    appendNotice(
                        appContext.getString(R.string.team_dot_notice_group_renamed, nextName),
                        SystemNoticeKind.RENAME,
                        roomId,
                    )
                }
            }
        }
    }

    suspend fun updateGroupAnnouncement(text: String, notifyAll: Boolean): Boolean {
        val roomId = currentGroupRoom() ?: return false
        return saveGroupAnnouncement(roomId, text, notifyAll)
    }

    private suspend fun saveGroupAnnouncement(roomId: String, text: String, notifyAll: Boolean): Boolean =
        groupFileRequests.withLock {
            val saved = groupFileRequest(roomId, JSONObject().put("action", "set_announcement").put("text", text))
            if (saved == null) {
                AppToastHelper.showToast(
                    appContext.getString(R.string.team_dot_announcement_save_failed),
                    ChatToastType.ERROR,
                )
                return@withLock false
            }
            if (saved.announcement.isNotEmpty()) {
                val snippet = saved.announcement.replace('\n', ' ').take(48)
                appendNotice(
                    appContext.getString(
                        if (notifyAll) R.string.team_dot_notice_announcement_notify_all else R.string.team_dot_notice_announcement_updated,
                        snippet,
                    ),
                    SystemNoticeKind.ANNOUNCEMENT,
                    roomId,
                )
            }
            true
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
        var nativeRouteChanged = false
        val updated = prefs.updateGroupMember(memberId) { previous ->
            transform(previous).also { edited ->
                nativeRouteChanged = edited.agentKind != previous.agentKind || edited.modelId != previous.modelId
            }
        } ?: return
        // Role/name/persona now travel with the next saved member delivery.
        // Editing metadata is not grounds to cancel a live native turn.
        if (nativeRouteChanged) {
            viewModel.teamRuntime.dotGroup.retireMemberWhenIdle(convStore.activeThreadId.value, updated.memberId)
        }
    }

    fun removeGroupMember(memberId: String) {
        val removed = prefs.removeGroupMember(memberId) ?: return
        group.onMemberRemoved(convStore.activeThreadId.value, memberId)
        appendNotice(
            appContext.getString(R.string.team_dot_notice_member_removed, removed.displayName),
            SystemNoticeKind.MEMBER_LEAVE,
        )
    }

    fun applyGroupPreset(
        preset: TeamDotGroupPreset,
        availableOptions: List<TeamDotModelOption>,
    ) {
        val roomId = currentGroupRoom() ?: return
        val current = prefs.config.value
        if (isGroupPresetInitialized(TeamDotGroupPreset.fromId(current.groupPresetId), preset, current.groupMembers.size)) return
        when (preset) {
            TeamDotGroupPreset.NOVEL_TEAM -> {
                val leads = buildNovelTeamPresetMembers(availableOptions)
                if (leads.size < TeamDotPreferences.MIN_GROUP_MEMBERS) {
                    AppToastHelper.showToast(
                        appContext.getString(R.string.team_dot_group_preset_no_models),
                        ChatToastType.ERROR,
                    )
                    return
                }
                group.onTopicReset(roomId)
                prefs.applyGroupPreset(preset, leads)
                val cfg = prefs.config.value
                val targetName = cfg.groupName.trim().ifBlank { NOVEL_TEAM_DEFAULT_GROUP_NAME }
                val targetAvatar = cfg.groupAvatarEmoji.trim().ifBlank { NOVEL_TEAM_DEFAULT_AVATAR }
                val shouldSeedAnnouncement = cfg.groupAnnouncement.isBlank()
                if (roomId.isNotBlank()) {
                    scope.launch {
                        groupFileRequests.withLock {
                            val profileSaved = groupFileRequest(
                                roomId,
                                JSONObject()
                                    .put("action", "set_profile")
                                    .put("group_name", targetName)
                                    .put("group_avatar_emoji", targetAvatar)
                                    .put("owner_nickname", cfg.ownerNickname)
                                    .put("owner_avatar_emoji", cfg.ownerAvatarEmoji),
                            )
                            if (profileSaved == null) {
                                AppToastHelper.showToast(
                                    appContext.getString(R.string.team_dot_announcement_save_failed),
                                    ChatToastType.ERROR,
                                )
                                return@withLock
                            }
                            if (shouldSeedAnnouncement) {
                                val annSaved = groupFileRequest(
                                    roomId,
                                    JSONObject()
                                        .put("action", "set_announcement")
                                        .put("text", NOVEL_TEAM_DEFAULT_ANNOUNCEMENT),
                                )
                                if (annSaved == null) {
                                    AppToastHelper.showToast(
                                        appContext.getString(R.string.team_dot_announcement_save_failed),
                                        ChatToastType.ERROR,
                                    )
                                }
                            }
                        }
                    }
                    convStore.updateRoomMeta(
                        roomId = roomId,
                        title = targetName,
                        avatarEmoji = targetAvatar,
                        presetId = preset.id,
                    )
                    appendNotice(
                        appContext.getString(R.string.team_dot_notice_preset_novel_applied),
                        SystemNoticeKind.INFO,
                        roomId,
                    )
                }
            }
            TeamDotGroupPreset.VIDEO_TEAM -> {
                val members = buildVideoTeamPresetMembers(availableOptions)
                if (members.size < TeamDotPreferences.MIN_GROUP_MEMBERS) {
                    AppToastHelper.showToast(
                        appContext.getString(R.string.team_dot_group_preset_video_no_models),
                        ChatToastType.ERROR,
                    )
                    return
                }
                group.onTopicReset(roomId)
                prefs.applyGroupPreset(preset, members)
                val cfg = prefs.config.value
                val targetName = cfg.groupName.trim().ifBlank { VIDEO_TEAM_DEFAULT_GROUP_NAME }
                val targetAvatar = cfg.groupAvatarEmoji.trim().ifBlank { VIDEO_TEAM_DEFAULT_AVATAR }
                val shouldSeedAnnouncement = cfg.groupAnnouncement.isBlank()
                if (roomId.isNotBlank()) {
                    scope.launch {
                        groupFileRequests.withLock {
                            val profileSaved = groupFileRequest(
                                roomId,
                                JSONObject()
                                    .put("action", "set_profile")
                                    .put("group_name", targetName)
                                    .put("group_avatar_emoji", targetAvatar)
                                    .put("owner_nickname", cfg.ownerNickname)
                                    .put("owner_avatar_emoji", cfg.ownerAvatarEmoji),
                            )
                            if (profileSaved == null) {
                                AppToastHelper.showToast(
                                    appContext.getString(R.string.team_dot_announcement_save_failed),
                                    ChatToastType.ERROR,
                                )
                                return@withLock
                            }
                            if (shouldSeedAnnouncement) {
                                val annSaved = groupFileRequest(
                                    roomId,
                                    JSONObject()
                                        .put("action", "set_announcement")
                                        .put("text", VIDEO_TEAM_DEFAULT_ANNOUNCEMENT),
                                )
                                if (annSaved == null) {
                                    AppToastHelper.showToast(
                                        appContext.getString(R.string.team_dot_announcement_save_failed),
                                        ChatToastType.ERROR,
                                    )
                                }
                            }
                        }
                    }
                    convStore.updateRoomMeta(
                        roomId = roomId,
                        title = targetName,
                        avatarEmoji = targetAvatar,
                        presetId = preset.id,
                    )
                    appendNotice(
                        appContext.getString(R.string.team_dot_notice_preset_video_applied),
                        SystemNoticeKind.INFO,
                        roomId,
                    )
                }
            }
            TeamDotGroupPreset.GENERAL -> {
                group.onTopicReset(roomId)
                prefs.applyGroupPreset(preset)
                if (roomId.isNotBlank()) {
                    appendNotice(
                        appContext.getString(R.string.team_dot_notice_preset_general_applied),
                        SystemNoticeKind.INFO,
                        roomId,
                    )
                }
            }
        }
    }

    fun togglePinMessage(target: TeamDotMessageMenuTarget) {
        val roomId = currentGroupRoom() ?: return
        scope.launch {
            groupFileRequests.withLock {
                val result = groupFileRequest(
                    roomId,
                    JSONObject()
                        .put("action", "toggle_pin")
                        .put("source_message_id", target.messageId)
                        .put("sender_name", target.senderName)
                        .put("content", target.text),
                ) ?: return@withLock
                val pinned = result.pinned ?: return@withLock
                val snippet = target.text.replace('\n', ' ').trim().take(36)
                appendNotice(
                    appContext.getString(
                        if (pinned) R.string.team_dot_notice_message_pinned else R.string.team_dot_notice_message_unpinned,
                        snippet,
                    ),
                    SystemNoticeKind.PIN,
                    roomId,
                )
            }
        }
    }

    fun unpinMessage(pinId: String) {
        val roomId = currentGroupRoom() ?: return
        scope.launch {
            groupFileRequests.withLock {
                groupFileRequest(roomId, JSONObject().put("action", "unpin").put("id", pinId))
            }
        }
    }

    suspend fun refreshGroupData(roomId: String, base: TeamDotConfig): TeamDotConfig =
        groupFileRequests.withLock {
            val data = groupFileRequest(roomId, JSONObject().put("action", "list")) ?: return@withLock base
            base.copy(
                groupFiles = data.files,
                groupAnnouncement = data.announcement,
                groupAnnouncementUpdatedAtMs = data.announcementUpdatedAtMs,
                groupName = data.groupName,
                groupAvatarEmoji = data.groupAvatarEmoji,
                ownerNickname = data.ownerNickname,
                ownerAvatarEmoji = data.ownerAvatarEmoji,
                pinnedMessages = data.pinnedMessages,
            )
        }

    suspend fun addGroupFile(title: String, content: String): Boolean {
        val roomId = currentGroupRoom() ?: return false
        return groupFileRequests.withLock {
            val result = groupFileRequest(roomId, JSONObject()
                .put("action", "add").put("title", title).put("content", content))
            val created = result?.created
            if (created == null) {
                showFileFailure()
                return@withLock false
            }
            appendNotice(
                appContext.getString(R.string.team_dot_notice_file_added, created.title),
                SystemNoticeKind.FILE_UPDATE,
                roomId,
            )
            true
        }
    }

    fun removeGroupFile(fileId: String) {
        val roomId = currentGroupRoom() ?: return
        scope.launch {
            groupFileRequests.withLock {
                if (groupFileRequest(roomId, JSONObject().put("action", "remove").put("id", fileId)) == null) {
                    showFileFailure()
                }
            }
        }
    }

    private data class GroupData(
        val files: List<TeamDotGroupFile>,
        val announcement: String,
        val announcementUpdatedAtMs: Long,
        val groupName: String,
        val groupAvatarEmoji: String,
        val ownerNickname: String,
        val ownerAvatarEmoji: String,
        val pinnedMessages: List<TeamDotPinnedMessage>,
        val created: TeamDotGroupFile?,
        val pinned: Boolean?,
    )

    private suspend fun groupFileRequest(roomId: String, request: JSONObject): GroupData? {
        val response = RustPublicServices.teamGroupFiles(appContext, request.put("root_session_id", roomId))
            ?: return null
        val raw = response.optJSONArray("files") ?: return null
        val files = List(raw.length()) { i -> raw.optJSONObject(i)?.toGroupFile() ?: return null }
        // The only Dot Group has its own room; a late acknowledgement must not
        // change a different room. Android keeps a projection, not a second store.
        val announcement = response.optString("announcement")
        val updatedAtMs = response.optLong("announcementUpdatedAtMs")
        val groupName = response.optString("groupName")
        val groupAvatarEmoji = response.optString("groupAvatarEmoji")
        val ownerNickname = response.optString("ownerNickname")
        val ownerAvatarEmoji = response.optString("ownerAvatarEmoji")
        val rawPins = response.optJSONArray("pinnedMessages")
        val pinnedMessages = if (rawPins != null) {
            (0 until rawPins.length()).mapNotNull { i -> rawPins.optJSONObject(i)?.toPinnedMessage() }
        } else {
            emptyList()
        }
        val pinned = if (response.has("pinned") && !response.isNull("pinned")) response.optBoolean("pinned") else null
        if (currentGroupRoom() == roomId) {
            prefs.projectGroupData(
                files = files,
                announcement = announcement,
                updatedAtMs = updatedAtMs,
                groupName = groupName,
                groupAvatarEmoji = groupAvatarEmoji,
                ownerNickname = ownerNickname,
                ownerAvatarEmoji = ownerAvatarEmoji,
                pinnedMessages = pinnedMessages,
            )
        }
        return GroupData(
            files = files,
            announcement = announcement,
            announcementUpdatedAtMs = updatedAtMs,
            groupName = groupName,
            groupAvatarEmoji = groupAvatarEmoji,
            ownerNickname = ownerNickname,
            ownerAvatarEmoji = ownerAvatarEmoji,
            pinnedMessages = pinnedMessages,
            created = response.optJSONObject("created")?.toGroupFile(),
            pinned = pinned,
        )
    }

    private fun JSONObject.toGroupFile(): TeamDotGroupFile? {
        val id = optString("id").takeIf(String::isNotBlank) ?: return null
        return TeamDotGroupFile(id, optString("title"), optString("content"), optLong("updatedAtMs"))
    }

    private fun JSONObject.toPinnedMessage(): TeamDotPinnedMessage? {
        val id = optString("id").takeIf(String::isNotBlank) ?: return null
        val sourceMessageId = optString("sourceMessageId").takeIf(String::isNotBlank) ?: return null
        return TeamDotPinnedMessage(
            id = id,
            sourceMessageId = sourceMessageId,
            senderName = optString("senderName").ifBlank { "Dot" },
            content = optString("content"),
            pinnedAtMs = optLong("pinnedAtMs"),
        )
    }

    private fun currentGroupRoom(): String? =
        convStore.activeThreadId.value.takeIf { id ->
            convStore.threads.value.any { it.id == id && it.mode == TeamDotMode.GROUP_CHAT }
        }

    private fun showFileFailure() {
        AppToastHelper.showToast(appContext.getString(R.string.team_dot_file_save_failed), ChatToastType.ERROR)
    }

    fun nudgeGroupMember(memberId: String) {
        val cfg = prefs.config.value
        val member = cfg.groupMembers.firstOrNull { it.memberId == memberId } ?: return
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
            members = cfg.groupMembers,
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
                    )
                }
                val summaryText = (result as? DotGroupTurnResult.Completed)?.text?.trim().orEmpty()
                if (summaryText.isNotEmpty()) {
                    if (saveToAnnouncement) {
                        saveGroupAnnouncement(threadId, summaryText, notifyAll = false)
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
                                senderMembershipId = candidate.membershipId,
                                senderAgent = candidate.agentKind,
                                senderName = senderLabel,
                                groupStatus = GroupBubbleStatus.COMPLETED,
                            ),
                        )
                        val pin = groupFileRequests.withLock {
                            groupFileRequest(
                                threadId,
                                JSONObject()
                                    .put("action", "toggle_pin")
                                    .put("source_message_id", bubbleId)
                                    .put("sender_name", senderLabel)
                                    .put("content", summaryText),
                            )
                        }
                        if (pin?.pinned == true) {
                            appendNotice(
                                appContext.getString(R.string.team_dot_notice_summary_pinned),
                                SystemNoticeKind.PIN,
                                threadId,
                            )
                        }
                    }
                }
            } finally {
                viewModel.teamRuntime.dotGroup.closeRoom(summaryRoomId)
                _isSummarizing.value = false
            }
        }
    }
}
