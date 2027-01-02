package com.agclio.ui.team

import com.agclio.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Isolated preferences for Team Dot, strictly separating:
 * 1) Dot text chat profile (user-chosen concrete model + reasoning tier only; zero permission knobs).
 * 2) Voice call fast profile (defaults to auto-picking the fastest low-latency model + low/off reasoning).
 * 3) WeChat/Telegram-style group chat metadata (group profile, owner profile, announcement, pins, files, members).
 */
internal data class TeamDotRoomProfile(
    val groupPresetId: String = "",
    val groupName: String = "",
    val groupAvatarEmoji: String = "",
    val groupAnnouncement: String = "",
    val groupAnnouncementUpdatedAtMs: Long = 0L,
    val pinnedMessages: List<TeamDotPinnedMessage> = emptyList(),
    val groupFiles: List<TeamDotGroupFile> = emptyList(),
    val groupMembers: List<GroupMemberConfig> = emptyList(),
    val groupRoutingPolicy: GroupRoutingPolicy = GroupRoutingPolicy.ROUND_ROBIN,
    val autonomousChatPace: AutonomousChatPace = AutonomousChatPace.BALANCED,
    val workAdministrator: GroupAdministratorRef? = null,
    val dotWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
)

internal data class TeamDotConfig(
    val activeRoomProfileId: String = "",
    val roomProfiles: Map<String, TeamDotRoomProfile> = emptyMap(),
    val dotAgent: AgentKind? = null,
    val dotModelId: String = "",
    val dotNickname: String = "",
    val dotAvatarEmoji: String = "",
    val dotReasoningOptionId: String = "",
    val dotReasoningChoiceId: String = "",
    val voiceAutoFastModel: Boolean = true,
    val voiceAgent: AgentKind? = null,
    val voiceModelId: String = "",
    val groupPresetId: String = "",
    val groupName: String = "",
    val groupAvatarEmoji: String = "",
    val ownerNickname: String = "",
    val ownerAvatarEmoji: String = "",
    val groupAnnouncement: String = "",
    val groupAnnouncementUpdatedAtMs: Long = 0L,
    val pinnedMessages: List<TeamDotPinnedMessage> = emptyList(),
    val groupFiles: List<TeamDotGroupFile> = emptyList(),
    val groupMembers: List<GroupMemberConfig> = emptyList(),
    val groupRoutingPolicy: GroupRoutingPolicy = GroupRoutingPolicy.ROUND_ROBIN,
    val workAdministrator: GroupAdministratorRef? = null,
    val maxRelayRounds: Int = 3,
    val autonomousChatPace: AutonomousChatPace = AutonomousChatPace.BALANCED,
    val dotWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
    val soloWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
    val dotBuiltInEnabled: Boolean = true,
    val dotBuiltInTemplate: String? = null,
    val dotChatStyle: DotChatStyle = DotChatStyle.NATURAL_CHAT,
    val dotBubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    val dotEmojiAnimationMode: DotEmojiAnimationMode = DotEmojiAnimationMode.PLAY_ONCE,
    val dotCustomInstructions: String = "",
    val pinnedModelKeys: List<String> = emptyList(),
)

/** combine() may see the next transcript before activateRoom publishes its
 * profile. Resolve that room's own saved metadata, never the previous team's. */
internal fun effectiveGroupWorkProfile(presetId: String, requested: DotWorkProfile): DotWorkProfile =
    if (TeamDotGroupPreset.fromId(presetId) != TeamDotGroupPreset.GENERAL) DotWorkProfile.WORK else requested

private fun effectiveRoomPreset(saved: String, threadPreset: String): String =
    if (TeamDotGroupPreset.fromId(threadPreset) != TeamDotGroupPreset.GENERAL) threadPreset else saved

internal fun TeamDotConfig.forRoomProjection(thread: TeamDotThreadMeta?): TeamDotConfig {
    if (thread == null) return this
    if (thread.mode != TeamDotMode.GROUP_CHAT) {
        return if (dotWorkProfile == soloWorkProfile) this else copy(dotWorkProfile = soloWorkProfile)
    }
    if (activeRoomProfileId == thread.id ||
        (activeRoomProfileId.isBlank() && thread.id == TeamDotConversationStore.GROUP_STREAM_ID)) {
        val preset = effectiveRoomPreset(groupPresetId, thread.presetId)
        val work = effectiveGroupWorkProfile(preset, dotWorkProfile)
        return if (groupPresetId == preset && dotWorkProfile == work) this
        else copy(groupPresetId = preset, dotWorkProfile = work)
    }
    val room = roomProfiles[thread.id] ?: TeamDotRoomProfile(
        groupName = thread.title, groupPresetId = thread.presetId, groupAvatarEmoji = thread.avatarEmoji,
    )
    val preset = effectiveRoomPreset(room.groupPresetId, thread.presetId)
    return copy(
        activeRoomProfileId = thread.id,
        groupPresetId = preset, groupName = room.groupName, groupAvatarEmoji = room.groupAvatarEmoji,
        groupAnnouncement = room.groupAnnouncement, groupAnnouncementUpdatedAtMs = room.groupAnnouncementUpdatedAtMs,
        pinnedMessages = room.pinnedMessages, groupFiles = room.groupFiles, groupMembers = room.groupMembers,
        groupRoutingPolicy = room.groupRoutingPolicy, dotWorkProfile = effectiveGroupWorkProfile(preset, room.dotWorkProfile),
        autonomousChatPace = room.autonomousChatPace,
        workAdministrator = room.workAdministrator.validFor(room.groupMembers),
    )
}

internal fun savedDiscussionPace(value: JSONObject, fallback: AutonomousChatPace): AutonomousChatPace =
    AutonomousChatPace.entries.firstOrNull { it.name == value.optString("autonomousChatPace") } ?: fallback

internal class TeamDotPreferences private constructor(appContext: Context) {
    private val dir = File(appContext.filesDir, "team_dot")
    private val file = File(dir, "team_dot_prefs.json")
    private val _config: MutableStateFlow<TeamDotConfig>
    val config: StateFlow<TeamDotConfig>

    init {
        val storedConfig = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
        _config = MutableStateFlow(loadFromDisk(storedConfig))
        config = _config.asStateFlow()
    }

    fun update(transform: (TeamDotConfig) -> TeamDotConfig) {
        val changed = transform(_config.value)
        val raw = changed.copy(workAdministrator = changed.workAdministrator.validFor(changed.groupMembers),
            dotWorkProfile = effectiveGroupWorkProfile(changed.groupPresetId, changed.dotWorkProfile))
        val next = syncActiveRoomProfile(raw)
        if (next == _config.value) return
        _config.value = next
        saveToDisk(next)
    }

    private fun extractRoomProfile(cfg: TeamDotConfig): TeamDotRoomProfile = TeamDotRoomProfile(
        groupPresetId = cfg.groupPresetId,
        groupName = cfg.groupName,
        groupAvatarEmoji = cfg.groupAvatarEmoji,
        groupAnnouncement = cfg.groupAnnouncement,
        groupAnnouncementUpdatedAtMs = cfg.groupAnnouncementUpdatedAtMs,
        pinnedMessages = cfg.pinnedMessages,
        groupFiles = cfg.groupFiles,
        groupMembers = cfg.groupMembers,
        groupRoutingPolicy = cfg.groupRoutingPolicy,
        autonomousChatPace = cfg.autonomousChatPace,
        workAdministrator = cfg.workAdministrator.validFor(cfg.groupMembers),
        dotWorkProfile = effectiveGroupWorkProfile(cfg.groupPresetId, cfg.dotWorkProfile),
    )

    private fun syncActiveRoomProfile(cfg: TeamDotConfig): TeamDotConfig {
        val roomId = cfg.activeRoomProfileId.ifBlank { return cfg }
        val snapshot = extractRoomProfile(cfg)
        if (cfg.roomProfiles[roomId] == snapshot) return cfg
        return cfg.copy(roomProfiles = cfg.roomProfiles + (roomId to snapshot))
    }

    /** Switches active room profile so each Dot room retains independent preset, members, and metadata. */
    fun activateRoom(
        roomId: String,
        fallbackPresetId: String = "",
        fallbackName: String = "",
        fallbackAvatar: String = "",
        initialWorkProfile: DotWorkProfile? = null,
    ) {
        if (roomId.isBlank()) return
        val prev = _config.value
        val savedProfiles = if (prev.activeRoomProfileId.isNotBlank()) {
            prev.roomProfiles + (prev.activeRoomProfileId to extractRoomProfile(prev))
        } else {
            prev.roomProfiles + (TeamDotConversationStore.GROUP_STREAM_ID to extractRoomProfile(prev))
        }
        val savedTarget = savedProfiles[roomId] ?: TeamDotRoomProfile(
            groupPresetId = fallbackPresetId,
            groupName = fallbackName.take(MAX_GROUP_NAME_CHARS),
            groupAvatarEmoji = fallbackAvatar.take(MAX_AVATAR_EMOJI_CHARS),
            groupMembers = if (roomId == TeamDotConversationStore.GROUP_STREAM_ID) prev.groupMembers else emptyList(),
            groupRoutingPolicy = when (TeamDotGroupPreset.fromId(fallbackPresetId)) {
                TeamDotGroupPreset.VIDEO_TEAM -> GroupRoutingPolicy.AUTO_RELAY
                TeamDotGroupPreset.NOVEL_TEAM -> GroupRoutingPolicy.AUTONOMOUS
                TeamDotGroupPreset.GENERAL -> prev.groupRoutingPolicy
            },
            dotWorkProfile = when (TeamDotGroupPreset.fromId(fallbackPresetId)) {
                TeamDotGroupPreset.VIDEO_TEAM, TeamDotGroupPreset.NOVEL_TEAM -> DotWorkProfile.WORK
                TeamDotGroupPreset.GENERAL -> initialGeneralRoomWorkProfile(roomId, prev.dotWorkProfile, initialWorkProfile)
            },
        )
        val preset = effectiveRoomPreset(savedTarget.groupPresetId, fallbackPresetId)
        val target = savedTarget.copy(groupPresetId = preset,
            dotWorkProfile = effectiveGroupWorkProfile(preset, savedTarget.dotWorkProfile))
        val next = prev.copy(
            activeRoomProfileId = roomId,
            roomProfiles = savedProfiles + (roomId to target),
            groupPresetId = target.groupPresetId,
            groupName = target.groupName,
            groupAvatarEmoji = target.groupAvatarEmoji,
            groupAnnouncement = target.groupAnnouncement,
            groupAnnouncementUpdatedAtMs = target.groupAnnouncementUpdatedAtMs,
            pinnedMessages = target.pinnedMessages,
            groupFiles = target.groupFiles,
            groupMembers = target.groupMembers,
            groupRoutingPolicy = target.groupRoutingPolicy,
            autonomousChatPace = target.autonomousChatPace,
            workAdministrator = target.workAdministrator.validFor(target.groupMembers),
            dotWorkProfile = target.dotWorkProfile,
        )
        if (next == prev) return
        _config.value = next
        saveToDisk(next)
    }

    fun removeRoomProfile(roomId: String) {
        if (_config.value.activeRoomProfileId == roomId) {
            activateRoom(TeamDotConversationStore.GROUP_STREAM_ID)
        }
        update { it.copy(roomProfiles = it.roomProfiles - roomId) }
    }

    fun setDotModel(agent: AgentKind, modelId: String) {
        update { prev ->
            val modelChanged = prev.dotAgent != agent || prev.dotModelId != modelId
            prev.copy(
                dotAgent = agent,
                dotModelId = modelId,
                dotReasoningOptionId = if (modelChanged) "" else prev.dotReasoningOptionId,
                dotReasoningChoiceId = if (modelChanged) "" else prev.dotReasoningChoiceId,
            )
        }
    }

    fun setDotReasoningTier(optionId: String, choiceId: String, owner: TeamDotReasoningOwner? = null) {
        update { prev ->
            prev.copy(
                dotAgent = owner?.agent ?: prev.dotAgent,
                dotModelId = owner?.modelId ?: prev.dotModelId,
                dotReasoningOptionId = optionId,
                dotReasoningChoiceId = choiceId,
            )
        }
    }

    fun setWorkAdministrator(roomId: String, selected: GroupAdministratorRef?) {
        update { it.withWorkAdministrator(roomId, selected) }
    }

    fun setGroupRoutingPolicy(policy: GroupRoutingPolicy) {
        update { prev -> prev.copy(groupRoutingPolicy = policy) }
    }

    fun setMaxRelayRounds(rounds: Int) {
        update { prev -> prev.copy(maxRelayRounds = rounds.coerceIn(3, 5)) }
    }

    fun setDotWorkProfile(profile: DotWorkProfile) {
        update { prev -> prev.copy(dotWorkProfile = effectiveGroupWorkProfile(prev.groupPresetId, profile)) }
    }

    fun setSoloWorkProfile(profile: DotWorkProfile) {
        update { prev -> prev.copy(soloWorkProfile = profile) }
    }

    fun updateDotProfile(nickname: String, avatarEmoji: String) {
        update { prev ->
            prev.copy(
                dotNickname = nickname.trim().take(MAX_GROUP_NAME_CHARS),
                dotAvatarEmoji = avatarEmoji.trim().take(MAX_AVATAR_EMOJI_CHARS),
            )
        }
    }

    fun applyGroupPreset(
        preset: TeamDotGroupPreset,
        members: List<GroupMemberConfig>? = null,
    ) {
        update { prev ->
            when (preset) {
                TeamDotGroupPreset.NOVEL_TEAM -> prev.copy(
                    groupPresetId = preset.id,
                    groupMembers = members?.map { it.copy(membershipId = UUID.randomUUID().toString()) } ?: prev.groupMembers,
                    dotWorkProfile = DotWorkProfile.WORK,
                    groupRoutingPolicy = GroupRoutingPolicy.AUTONOMOUS,
                )
                TeamDotGroupPreset.VIDEO_TEAM -> {
                    val assigned = members?.map { it.copy(membershipId = UUID.randomUUID().toString()) }
                    val roster = assigned ?: prev.groupMembers
                    prev.copy(
                        groupPresetId = preset.id,
                        groupMembers = roster,
                        workAdministrator = newVideoAdministrator(prev.workAdministrator, assigned, roster),
                        dotWorkProfile = DotWorkProfile.WORK,
                        groupRoutingPolicy = GroupRoutingPolicy.AUTO_RELAY,
                    )
                }
                TeamDotGroupPreset.GENERAL -> prev.copy(
                    groupPresetId = "",
                )
            }
        }
    }

    fun setDotBuiltInEnabled(enabled: Boolean) {
        update { prev -> prev.copy(dotBuiltInEnabled = enabled) }
    }

    fun setDotBuiltInTemplate(template: String?) {
        val normalized = template?.take(4_000)?.takeUnless { it == DEFAULT_DOT_BUILTIN_TEMPLATE }
        update { prev -> prev.copy(dotBuiltInTemplate = normalized) }
    }

    fun setDotChatStyle(style: DotChatStyle) {
        update { prev -> prev.copy(dotChatStyle = style) }
    }

    fun setDotBubbleStyle(style: DotBubbleStyle) {
        update { prev -> prev.copy(dotBubbleStyle = style) }
    }

    fun setDotEmojiAnimationMode(mode: DotEmojiAnimationMode) {
        update { prev -> prev.copy(dotEmojiAnimationMode = mode) }
    }

    fun setDotCustomInstructions(instructions: String) {
        val bounded = instructions.take(1_200)
        update { prev -> prev.copy(dotCustomInstructions = bounded) }
    }

    fun projectGroupData(
        files: List<TeamDotGroupFile>,
        announcement: String,
        updatedAtMs: Long,
        groupName: String,
        groupAvatarEmoji: String,
        ownerNickname: String,
        ownerAvatarEmoji: String,
        pinnedMessages: List<TeamDotPinnedMessage>,
    ) {
        _config.value = _config.value.copy(
            groupFiles = files,
            groupAnnouncement = announcement,
            groupAnnouncementUpdatedAtMs = updatedAtMs,
            groupName = groupName,
            groupAvatarEmoji = groupAvatarEmoji,
            ownerNickname = ownerNickname,
            ownerAvatarEmoji = ownerAvatarEmoji,
            pinnedMessages = pinnedMessages,
        )
    }

    fun togglePinnedModel(modelKey: String) {
        if (modelKey.isBlank()) return
        update { prev ->
            val next = if (modelKey in prev.pinnedModelKeys) {
                prev.pinnedModelKeys.filterNot { it == modelKey }
            } else {
                (listOf(modelKey) + prev.pinnedModelKeys).distinct().take(MAX_PINNED_MODELS)
            }
            prev.copy(pinnedModelKeys = next)
        }
    }

    fun toggleGroupMember(option: TeamDotModelOption) {
        update { prev ->
            val memberId = option.groupMemberId
            val existing = prev.groupMembers
            val next = if (existing.any { it.memberId == memberId }) {
                existing.filterNot { it.memberId == memberId }
            } else if (existing.size < MAX_GROUP_MEMBERS) {
                existing + GroupMemberConfig(
                    memberId = memberId,
                    agentKind = option.agentKind,
                    modelId = option.modelId,
                    displayName = option.displayName,
                    mentionHandle = availableHandle(option.displayName, option.agentKind, existing),
                    membershipId = UUID.randomUUID().toString(),
                )
            } else {
                existing
            }
            prev.copy(groupMembers = next)
        }
    }

    fun addGroupMember(
        option: TeamDotModelOption,
        displayName: String = option.displayName,
        roleTitle: String = "",
        persona: String = "",
        mentionOnly: Boolean = false,
        avatarEmoji: String = "",
    ): GroupMemberConfig? {
        var created: GroupMemberConfig? = null
        update { prev ->
            if (prev.groupMembers.size >= MAX_GROUP_MEMBERS) return@update prev
            val baseId = option.groupMemberId
            val memberId = if (prev.groupMembers.none { it.memberId == baseId }) {
                baseId
            } else {
                generateSequence(2) { it + 1 }
                    .map { "$baseId#$it" }
                    .first { candidate -> prev.groupMembers.none { it.memberId == candidate } }
            }
            val cleanName = displayName.trim().ifBlank { option.displayName }.take(MAX_MEMBER_NAME_CHARS)
            val handle = availableHandle(cleanName, option.agentKind, prev.groupMembers)
            val member = GroupMemberConfig(
                memberId = memberId,
                agentKind = option.agentKind,
                modelId = option.modelId,
                displayName = cleanName,
                mentionHandle = handle,
                membershipId = UUID.randomUUID().toString(),
                roleTitle = roleTitle.trim().take(MAX_MEMBER_ROLE_TITLE_CHARS),
                persona = persona.trim().take(MAX_MEMBER_PERSONA_CHARS),
                mentionOnly = mentionOnly,
                avatarEmoji = avatarEmoji.trim().take(MAX_AVATAR_EMOJI_CHARS),
            )
            created = member
            prev.copy(groupMembers = prev.groupMembers + member)
        }
        return created
    }

    fun removeGroupMember(memberId: String): GroupMemberConfig? {
        var removed: GroupMemberConfig? = null
        update { prev ->
            removed = prev.groupMembers.firstOrNull { it.memberId == memberId }
            if (removed == null) return@update prev
            prev.copy(groupMembers = prev.groupMembers.filterNot { it.memberId == memberId })
        }
        return removed
    }

    fun updateGroupMember(memberId: String, transform: (GroupMemberConfig) -> GroupMemberConfig): GroupMemberConfig? {
        var updatedMember: GroupMemberConfig? = null
        update { prev ->
            val next = prev.groupMembers.map { m ->
                if (m.memberId != memberId) {
                    m
                } else {
                    val edited = transform(m)
                    val clean = edited.copy(
                        memberId = m.memberId,
                        displayName = edited.displayName.trim().ifBlank { m.displayName }.take(MAX_MEMBER_NAME_CHARS),
                        roleTitle = edited.roleTitle.trim().take(MAX_MEMBER_ROLE_TITLE_CHARS),
                        persona = edited.persona.trim().take(MAX_MEMBER_PERSONA_CHARS),
                        avatarEmoji = edited.avatarEmoji.trim().take(MAX_AVATAR_EMOJI_CHARS),
                    )
                    updatedMember = clean
                    clean
                }
            }
            prev.copy(groupMembers = deduplicateHandles(next))
        }
        return updatedMember
    }

    private fun availableHandle(
        displayName: String,
        agentKind: AgentKind,
        members: List<GroupMemberConfig>,
    ): String {
        val label = displayName.lowercase().replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-')
        val base = label.ifBlank { agentKind.name.lowercase() }
        return generateSequence(1) { it + 1 }
            .map { if (it == 1) base else "$base-$it" }
            .first { candidate -> members.none { it.mentionHandle.equals(candidate, ignoreCase = true) } }
    }

    private fun deduplicateHandles(members: List<GroupMemberConfig>): List<GroupMemberConfig> {
        val seen = HashSet<String>()
        return members.map { m ->
            val raw = m.mentionHandle.lowercase().replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-')
            val base = raw.ifBlank { m.agentKind.name.lowercase() }
            val unique = generateSequence(1) { it + 1 }
                .map { if (it == 1) base else "$base-$it" }
                .first { seen.add(it.lowercase()) }
            if (unique == m.mentionHandle) m else m.copy(mentionHandle = unique)
        }
    }

    internal fun loadFromDisk(obj: JSONObject?): TeamDotConfig {
        if (obj == null) return TeamDotConfig()
        val legacyPace = savedDiscussionPace(obj, AutonomousChatPace.BALANCED)
        fun parseMembers(arr: JSONArray?, presetId: String): List<GroupMemberConfig> = buildList {
            if (arr == null) return@buildList
            for (i in 0 until minOf(arr.length(), MAX_GROUP_MEMBERS)) {
                val m = arr.optJSONObject(i) ?: continue
                val agent = runCatching { AgentKind.valueOf(m.optString("agentKind")) }.getOrNull() ?: continue
                val memberId = m.optString("memberId").ifBlank { continue }
                val displayName = m.optString("displayName").ifBlank { agentDisplayName(agent) }
                add(projectLegacyVideoReviewMember(presetId,
                    GroupMemberConfig(
                        memberId = memberId,
                        agentKind = agent,
                        modelId = m.optString("modelId", ""),
                        displayName = displayName,
                        mentionHandle = m.optString("mentionHandle").ifBlank { agent.name.lowercase() },
                        membershipId = m.optString("membershipId"),
                        roleTitle = m.optString("roleTitle", "").take(MAX_MEMBER_ROLE_TITLE_CHARS),
                        persona = m.optString("persona", "").take(MAX_MEMBER_PERSONA_CHARS),
                        mentionOnly = m.optString("activityLevel", "").let { raw ->
                            if (raw.isNotBlank()) raw == MemberActivityLevel.LURKER.name
                            else m.optBoolean("mentionOnly", false)
                        },
                        avatarEmoji = m.optString("avatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                        activityLevel = m.optString("activityLevel", "").let { raw ->
                            runCatching { MemberActivityLevel.valueOf(raw) }.getOrNull()
                        } ?: if (m.optBoolean("mentionOnly", false)) MemberActivityLevel.LURKER else MemberActivityLevel.MODERATE,
                    ),
                ))
            }
        }
        val parsedRoomProfiles = LinkedHashMap<String, TeamDotRoomProfile>()
        val profilesObj = obj.optJSONObject("roomProfiles")
        if (profilesObj != null) {
            val keys = profilesObj.keys()
            while (keys.hasNext()) {
                val roomId = keys.next().trim()
                if (roomId.isBlank()) continue
                val pObj = profilesObj.optJSONObject(roomId) ?: continue
                parsedRoomProfiles[roomId] = TeamDotRoomProfile(
                    groupPresetId = pObj.optString("groupPresetId", "").trim(),
                    groupName = pObj.optString("groupName", "").take(MAX_GROUP_NAME_CHARS),
                    groupAvatarEmoji = pObj.optString("groupAvatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                    groupAnnouncement = pObj.optString("groupAnnouncement", "").take(MAX_GROUP_ANNOUNCEMENT_CHARS),
                    groupAnnouncementUpdatedAtMs = pObj.optLong("groupAnnouncementUpdatedAtMs", 0L),
                    groupMembers = parseMembers(pObj.optJSONArray("groupMembers"), pObj.optString("groupPresetId", "").trim()),
                    workAdministrator = decodeGroupAdministrator(pObj),
                    autonomousChatPace = savedDiscussionPace(pObj, legacyPace),
                    groupRoutingPolicy = pObj.optString("groupRoutingPolicy", "").let { raw ->
                        runCatching { GroupRoutingPolicy.valueOf(raw) }.getOrDefault(GroupRoutingPolicy.ROUND_ROBIN)
                    },
                    dotWorkProfile = pObj.optString("dotWorkProfile", "").let { raw ->
                        runCatching { DotWorkProfile.valueOf(raw) }.getOrDefault(DotWorkProfile.PURE_CHAT)
                    },
                ).let { it.copy(workAdministrator = it.workAdministrator.validFor(it.groupMembers),
                    dotWorkProfile = effectiveGroupWorkProfile(it.groupPresetId, it.dotWorkProfile)) }
            }
        }
        return runCatching {
            TeamDotConfig(
                activeRoomProfileId = obj.optString("activeRoomProfileId", "").trim(),
                roomProfiles = parsedRoomProfiles,
                dotAgent = obj.optString("dotAgent", "").takeIf { it.isNotBlank() }?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() },
                dotModelId = obj.optString("dotModelId", ""),
                dotNickname = obj.optString("dotNickname", "").take(MAX_GROUP_NAME_CHARS),
                dotAvatarEmoji = obj.optString("dotAvatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                dotReasoningOptionId = obj.optString("dotReasoningOptionId", ""),
                dotReasoningChoiceId = obj.optString("dotReasoningChoiceId", ""),
                voiceAutoFastModel = obj.optBoolean("voiceAutoFastModel", true),
                voiceAgent = obj.optString("voiceAgent", "").takeIf { it.isNotBlank() }?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() },
                voiceModelId = obj.optString("voiceModelId", ""),
                groupPresetId = obj.optString("groupPresetId", "").trim(),
                groupName = obj.optString("groupName", "").take(MAX_GROUP_NAME_CHARS),
                groupAvatarEmoji = obj.optString("groupAvatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                ownerNickname = obj.optString("ownerNickname", "").take(MAX_OWNER_NICKNAME_CHARS),
                ownerAvatarEmoji = obj.optString("ownerAvatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                pinnedMessages = buildList {
                    val arr = obj.optJSONArray("pinnedMessages") ?: return@buildList
                    for (i in 0 until minOf(arr.length(), MAX_PINNED_MESSAGES)) {
                        val p = arr.optJSONObject(i) ?: continue
                        val id = p.optString("id", "").ifBlank { continue }
                        val sourceMessageId = p.optString("sourceMessageId", "").ifBlank { continue }
                        val content = p.optString("content", "").take(MAX_PINNED_CONTENT_CHARS).ifBlank { continue }
                        add(
                            TeamDotPinnedMessage(
                                id = id,
                                sourceMessageId = sourceMessageId,
                                senderName = p.optString("senderName", "").ifBlank { "Dot" },
                                content = content,
                                pinnedAtMs = p.optLong("pinnedAtMs", 0L),
                            ),
                        )
                    }
                },
                workAdministrator = decodeGroupAdministrator(obj),
                groupRoutingPolicy = obj.optString("groupRoutingPolicy", "").let { raw ->
                    runCatching { GroupRoutingPolicy.valueOf(raw) }.getOrDefault(GroupRoutingPolicy.ROUND_ROBIN)
                },
                maxRelayRounds = obj.optInt("maxRelayRounds", 3).coerceIn(3, 5),
                autonomousChatPace = parsedRoomProfiles[obj.optString("activeRoomProfileId").trim()]?.autonomousChatPace
                    ?: legacyPace,
                dotWorkProfile = obj.optString("dotWorkProfile", "").let { raw ->
                    runCatching { DotWorkProfile.valueOf(raw) }.getOrDefault(DotWorkProfile.PURE_CHAT)
                },
                soloWorkProfile = obj.optString("soloWorkProfile").let { raw ->
                    runCatching { DotWorkProfile.valueOf(raw) }.getOrDefault(
                        if (obj.optString("activeRoomProfileId").isBlank() &&
                            TeamDotGroupPreset.fromId(obj.optString("groupPresetId")) == TeamDotGroupPreset.GENERAL)
                            runCatching { DotWorkProfile.valueOf(obj.optString("dotWorkProfile")) }.getOrDefault(DotWorkProfile.PURE_CHAT)
                        else DotWorkProfile.PURE_CHAT
                    )
                },
                dotBuiltInEnabled = obj.optBoolean("dotBuiltInEnabled", true),
                dotBuiltInTemplate = if (obj.has("dotBuiltInTemplate") && !obj.isNull("dotBuiltInTemplate")) {
                    obj.optString("dotBuiltInTemplate", "").take(4_000)
                        .takeUnless { it == DEFAULT_DOT_BUILTIN_TEMPLATE }
                } else null,
                dotChatStyle = obj.optString("dotChatStyle", "").let { raw ->
                    runCatching { DotChatStyle.valueOf(raw) }.getOrDefault(DotChatStyle.NATURAL_CHAT)
                },
                dotBubbleStyle = obj.optString("dotBubbleStyle", "").let { raw ->
                    runCatching { DotBubbleStyle.valueOf(raw) }.getOrDefault(DotBubbleStyle.APPLE_BLUE)
                },
                dotEmojiAnimationMode = obj.optString("dotEmojiAnimationMode", "").let { raw ->
                    runCatching { DotEmojiAnimationMode.valueOf(raw) }.getOrDefault(DotEmojiAnimationMode.PLAY_ONCE)
                },
                dotCustomInstructions = obj.optString("dotCustomInstructions", "").take(1_200),
                pinnedModelKeys = buildList {
                    val arr = obj.optJSONArray("pinnedModelKeys") ?: return@buildList
                    for (i in 0 until minOf(arr.length(), MAX_PINNED_MODELS)) {
                        val key = arr.optString(i, "").trim()
                        if (key.isNotBlank()) add(key)
                    }
                }.distinct(),
                groupMembers = parseMembers(obj.optJSONArray("groupMembers"), obj.optString("groupPresetId", "").trim()),
            ).let { it.copy(workAdministrator = it.workAdministrator.validFor(it.groupMembers),
                dotWorkProfile = effectiveGroupWorkProfile(it.groupPresetId, it.dotWorkProfile)) }
        }.getOrDefault(TeamDotConfig())
    }

    private fun encodeMembersArray(members: List<GroupMemberConfig>): JSONArray = JSONArray().apply {
        members.take(MAX_GROUP_MEMBERS).forEach { m ->
            put(
                JSONObject().apply {
                    put("memberId", m.memberId)
                    put("agentKind", m.agentKind.name)
                    put("modelId", m.modelId)
                    put("displayName", m.displayName)
                    put("mentionHandle", m.mentionHandle)
                    if (m.membershipId.isNotBlank()) put("membershipId", m.membershipId)
                    if (m.roleTitle.isNotBlank()) put("roleTitle", m.roleTitle.take(MAX_MEMBER_ROLE_TITLE_CHARS))
                    if (m.persona.isNotBlank()) put("persona", m.persona.take(MAX_MEMBER_PERSONA_CHARS))
                    if (m.isLurker) put("mentionOnly", true)
                    put("activityLevel", if (m.isLurker) MemberActivityLevel.LURKER.name else m.activityLevel.name)
                    if (m.avatarEmoji.isNotBlank()) put("avatarEmoji", m.avatarEmoji.take(MAX_AVATAR_EMOJI_CHARS))
                },
            )
        }
    }

    internal fun encodeConfig(cfg: TeamDotConfig): JSONObject = JSONObject().apply {
                if (cfg.activeRoomProfileId.isNotBlank()) put("activeRoomProfileId", cfg.activeRoomProfileId)
                if (cfg.roomProfiles.isNotEmpty()) {
                    val profilesObj = JSONObject()
                    cfg.roomProfiles.forEach { (roomId, rp) ->
                        profilesObj.put(
                            roomId,
                            JSONObject().apply {
                                if (rp.groupPresetId.isNotBlank()) put("groupPresetId", rp.groupPresetId)
                                if (rp.groupName.isNotBlank()) put("groupName", rp.groupName.take(MAX_GROUP_NAME_CHARS))
                                if (rp.groupAvatarEmoji.isNotBlank()) put("groupAvatarEmoji", rp.groupAvatarEmoji.take(MAX_AVATAR_EMOJI_CHARS))
                                if (rp.groupAnnouncement.isNotBlank()) put("groupAnnouncement", rp.groupAnnouncement.take(MAX_GROUP_ANNOUNCEMENT_CHARS))
                                if (rp.groupAnnouncementUpdatedAtMs > 0L) put("groupAnnouncementUpdatedAtMs", rp.groupAnnouncementUpdatedAtMs)
                                put("groupRoutingPolicy", rp.groupRoutingPolicy.name)
                                put("autonomousChatPace", rp.autonomousChatPace.name)
                                rp.workAdministrator.validFor(rp.groupMembers)?.let { put("workAdministrator", it.toJson()) }
                                put("dotWorkProfile", rp.dotWorkProfile.name)
                                put("groupMembers", encodeMembersArray(rp.groupMembers))
                            },
                        )
                    }
                    put("roomProfiles", profilesObj)
                }
                put("dotAgent", cfg.dotAgent?.name ?: "")
                put("dotModelId", cfg.dotModelId)
                if (cfg.dotNickname.isNotBlank()) put("dotNickname", cfg.dotNickname.take(MAX_GROUP_NAME_CHARS))
                if (cfg.dotAvatarEmoji.isNotBlank()) put("dotAvatarEmoji", cfg.dotAvatarEmoji.take(MAX_AVATAR_EMOJI_CHARS))
                put("dotReasoningOptionId", cfg.dotReasoningOptionId)
                put("dotReasoningChoiceId", cfg.dotReasoningChoiceId)
                put("voiceAutoFastModel", cfg.voiceAutoFastModel)
                put("voiceAgent", cfg.voiceAgent?.name ?: "")
                put("voiceModelId", cfg.voiceModelId)
                if (cfg.groupPresetId.isNotBlank()) put("groupPresetId", cfg.groupPresetId)
                put("groupRoutingPolicy", cfg.groupRoutingPolicy.name)
                cfg.workAdministrator.validFor(cfg.groupMembers)?.let { put("workAdministrator", it.toJson()) }
                put("maxRelayRounds", cfg.maxRelayRounds.coerceIn(3, 5))
                put("autonomousChatPace", cfg.autonomousChatPace.name)
                put("dotWorkProfile", cfg.dotWorkProfile.name)
                put("soloWorkProfile", cfg.soloWorkProfile.name)
                put("dotBuiltInEnabled", cfg.dotBuiltInEnabled)
                if (cfg.dotBuiltInTemplate != null) put("dotBuiltInTemplate", cfg.dotBuiltInTemplate.take(4_000))
                put("dotChatStyle", cfg.dotChatStyle.name)
                put("dotBubbleStyle", cfg.dotBubbleStyle.name)
                put("dotEmojiAnimationMode", cfg.dotEmojiAnimationMode.name)
                put("dotCustomInstructions", cfg.dotCustomInstructions.take(1_200))
                val pinnedArr = JSONArray()
                cfg.pinnedModelKeys.take(MAX_PINNED_MODELS).forEach { pinnedArr.put(it) }
                put("pinnedModelKeys", pinnedArr)
                val membersArr = JSONArray()
                cfg.groupMembers.take(MAX_GROUP_MEMBERS).forEach { m ->
                    membersArr.put(
                        JSONObject().apply {
                            put("memberId", m.memberId)
                            put("agentKind", m.agentKind.name)
                            put("modelId", m.modelId)
                            put("displayName", m.displayName)
                            put("mentionHandle", m.mentionHandle)
                            if (m.membershipId.isNotBlank()) put("membershipId", m.membershipId)
                            if (m.roleTitle.isNotBlank()) put("roleTitle", m.roleTitle.take(MAX_MEMBER_ROLE_TITLE_CHARS))
                            if (m.persona.isNotBlank()) put("persona", m.persona.take(MAX_MEMBER_PERSONA_CHARS))
                            if (m.isLurker) put("mentionOnly", true)
                            put("activityLevel", if (m.isLurker) MemberActivityLevel.LURKER.name else m.activityLevel.name)
                            if (m.avatarEmoji.isNotBlank()) put("avatarEmoji", m.avatarEmoji.take(MAX_AVATAR_EMOJI_CHARS))
                        },
                    )
                }
                put("groupMembers", membersArr)
    }

    private fun saveToDisk(cfg: TeamDotConfig) {
        runCatching {
            dir.mkdirs()
            val obj = encodeConfig(cfg)
            val tmp = File(dir, "${file.name}.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(obj.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_GROUP_MEMBERS = 24
        const val MIN_GROUP_MEMBERS = 2
        const val MAX_PINNED_MODELS = 8
        const val MAX_GROUP_NAME_CHARS = 48
        const val MAX_OWNER_NICKNAME_CHARS = 32
        const val MAX_MEMBER_NAME_CHARS = 32
        const val MAX_AVATAR_EMOJI_CHARS = 64
        const val MAX_MEMBER_ROLE_TITLE_CHARS = 24
        const val MAX_MEMBER_PERSONA_CHARS = 600
        const val MAX_GROUP_ANNOUNCEMENT_CHARS = 2_000
        const val MAX_PINNED_MESSAGES = 20
        const val MAX_PINNED_CONTENT_CHARS = 1_000
        const val MAX_GROUP_FILE_TITLE_CHARS = 80
        const val MAX_GROUP_FILE_CONTENT_CHARS = 8_000

        @Volatile
        private var instance: TeamDotPreferences? = null

        fun get(context: Context): TeamDotPreferences =
            instance ?: synchronized(this) {
                instance ?: TeamDotPreferences(context.applicationContext).also { instance = it }
            }
    }
}
