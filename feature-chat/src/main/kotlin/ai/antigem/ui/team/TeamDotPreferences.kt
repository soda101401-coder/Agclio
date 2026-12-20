package ai.antigem.ui.team

import ai.antigem.domain.model.AgentKind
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
internal data class TeamDotConfig(
    val dotAgent: AgentKind? = null,
    val dotModelId: String = "",
    val dotReasoningOptionId: String = "",
    val dotReasoningChoiceId: String = "",
    val voiceAutoFastModel: Boolean = true,
    val voiceAgent: AgentKind? = null,
    val voiceModelId: String = "",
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
    val maxRelayRounds: Int = 3,
    val autonomousChatPace: AutonomousChatPace = AutonomousChatPace.BALANCED,
    val dotWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
    val dotBuiltInEnabled: Boolean = true,
    val dotBuiltInTemplate: String? = null,
    val dotChatStyle: DotChatStyle = DotChatStyle.NATURAL_CHAT,
    val dotBubbleStyle: DotBubbleStyle = DotBubbleStyle.APPLE_BLUE,
    val dotCustomInstructions: String = "",
    val pinnedModelKeys: List<String> = emptyList(),
)

internal class TeamDotPreferences private constructor(appContext: Context) {
    private val dir = File(appContext.filesDir, "team_dot")
    private val file = File(dir, "team_dot_prefs.json")
    private val _config = MutableStateFlow(loadFromDisk())
    val config: StateFlow<TeamDotConfig> = _config.asStateFlow()

    fun update(transform: (TeamDotConfig) -> TeamDotConfig) {
        val next = transform(_config.value)
        if (next == _config.value) return
        _config.value = next
        saveToDisk(next)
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

    fun setDotReasoningTier(optionId: String, choiceId: String) {
        update { prev ->
            prev.copy(
                dotReasoningOptionId = optionId,
                dotReasoningChoiceId = choiceId,
            )
        }
    }

    fun setVoiceFastMode(autoFast: Boolean, agent: AgentKind? = null, modelId: String = "") {
        update { prev ->
            if (autoFast) {
                prev.copy(voiceAutoFastModel = true, voiceAgent = null, voiceModelId = "")
            } else {
                prev.copy(
                    voiceAutoFastModel = false,
                    voiceAgent = agent ?: prev.voiceAgent,
                    voiceModelId = modelId.ifBlank { prev.voiceModelId },
                )
            }
        }
    }

    fun setGroupRoutingPolicy(policy: GroupRoutingPolicy) {
        update { prev -> prev.copy(groupRoutingPolicy = policy) }
    }

    fun setMaxRelayRounds(rounds: Int) {
        update { prev -> prev.copy(maxRelayRounds = rounds.coerceIn(3, 5)) }
    }

    fun setDotWorkProfile(profile: DotWorkProfile) {
        update { prev -> prev.copy(dotWorkProfile = profile) }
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

    fun setDotCustomInstructions(instructions: String) {
        val bounded = instructions.take(1_200)
        update { prev -> prev.copy(dotCustomInstructions = bounded) }
    }

    fun updateGroupProfile(
        groupName: String,
        groupAvatarEmoji: String,
        ownerNickname: String,
        ownerAvatarEmoji: String,
    ) {
        update { prev ->
            prev.copy(
                groupName = groupName.trim().take(MAX_GROUP_NAME_CHARS),
                groupAvatarEmoji = groupAvatarEmoji.trim().take(MAX_AVATAR_EMOJI_CHARS),
                ownerNickname = ownerNickname.trim().take(MAX_OWNER_NICKNAME_CHARS),
                ownerAvatarEmoji = ownerAvatarEmoji.trim().take(MAX_AVATAR_EMOJI_CHARS),
            )
        }
    }

    fun updateGroupAnnouncement(text: String, nowMs: Long = System.currentTimeMillis()) {
        val bounded = text.trim().take(MAX_GROUP_ANNOUNCEMENT_CHARS)
        update { prev ->
            prev.copy(
                groupAnnouncement = bounded,
                groupAnnouncementUpdatedAtMs = if (bounded.isBlank()) 0L else nowMs,
            )
        }
    }

    fun togglePinMessage(
        sourceMessageId: String,
        senderName: String,
        content: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        var nowPinned = false
        update { prev ->
            val existing = prev.pinnedMessages.firstOrNull { it.sourceMessageId == sourceMessageId }
            val next = if (existing != null) {
                nowPinned = false
                prev.pinnedMessages.filterNot { it.sourceMessageId == sourceMessageId }
            } else {
                nowPinned = true
                val pin = TeamDotPinnedMessage(
                    id = "pin-${UUID.randomUUID().toString().take(8)}",
                    sourceMessageId = sourceMessageId,
                    senderName = senderName.trim().ifBlank { "Dot" },
                    content = content.trim().take(MAX_PINNED_CONTENT_CHARS),
                    pinnedAtMs = nowMs,
                )
                (listOf(pin) + prev.pinnedMessages).take(MAX_PINNED_MESSAGES)
            }
            prev.copy(pinnedMessages = next)
        }
        return nowPinned
    }

    fun unpinMessage(pinId: String) {
        update { prev ->
            prev.copy(pinnedMessages = prev.pinnedMessages.filterNot { it.id == pinId || it.sourceMessageId == pinId })
        }
    }

    fun addGroupFile(
        title: String,
        content: String,
        nowMs: Long = System.currentTimeMillis(),
    ): TeamDotGroupFile? {
        val cleanTitle = title.trim().take(MAX_GROUP_FILE_TITLE_CHARS)
        val cleanContent = content.trim().take(MAX_GROUP_FILE_CONTENT_CHARS)
        if (cleanTitle.isBlank() || cleanContent.isBlank()) return null
        val fileItem = TeamDotGroupFile(
            id = "file-${UUID.randomUUID().toString().take(8)}",
            title = cleanTitle,
            content = cleanContent,
            updatedAtMs = nowMs,
        )
        update { prev ->
            prev.copy(groupFiles = (listOf(fileItem) + prev.groupFiles).take(MAX_GROUP_FILES))
        }
        return fileItem
    }

    fun removeGroupFile(fileId: String) {
        update { prev ->
            prev.copy(groupFiles = prev.groupFiles.filterNot { it.id == fileId })
        }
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

    private fun loadFromDisk(): TeamDotConfig {
        if (!file.exists()) return TeamDotConfig()
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            TeamDotConfig(
                dotAgent = obj.optString("dotAgent", "").takeIf { it.isNotBlank() }?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() },
                dotModelId = obj.optString("dotModelId", ""),
                dotReasoningOptionId = obj.optString("dotReasoningOptionId", ""),
                dotReasoningChoiceId = obj.optString("dotReasoningChoiceId", ""),
                voiceAutoFastModel = obj.optBoolean("voiceAutoFastModel", true),
                voiceAgent = obj.optString("voiceAgent", "").takeIf { it.isNotBlank() }?.let { runCatching { AgentKind.valueOf(it) }.getOrNull() },
                voiceModelId = obj.optString("voiceModelId", ""),
                groupName = obj.optString("groupName", "").take(MAX_GROUP_NAME_CHARS),
                groupAvatarEmoji = obj.optString("groupAvatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                ownerNickname = obj.optString("ownerNickname", "").take(MAX_OWNER_NICKNAME_CHARS),
                ownerAvatarEmoji = obj.optString("ownerAvatarEmoji", "").take(MAX_AVATAR_EMOJI_CHARS),
                groupAnnouncement = obj.optString("groupAnnouncement", "").take(MAX_GROUP_ANNOUNCEMENT_CHARS),
                groupAnnouncementUpdatedAtMs = obj.optLong("groupAnnouncementUpdatedAtMs", 0L),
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
                groupFiles = buildList {
                    val arr = obj.optJSONArray("groupFiles") ?: return@buildList
                    for (i in 0 until minOf(arr.length(), MAX_GROUP_FILES)) {
                        val f = arr.optJSONObject(i) ?: continue
                        val id = f.optString("id", "").ifBlank { continue }
                        val title = f.optString("title", "").take(MAX_GROUP_FILE_TITLE_CHARS).ifBlank { continue }
                        add(
                            TeamDotGroupFile(
                                id = id,
                                title = title,
                                content = f.optString("content", "").take(MAX_GROUP_FILE_CONTENT_CHARS),
                                updatedAtMs = f.optLong("updatedAtMs", 0L),
                            ),
                        )
                    }
                },
                groupRoutingPolicy = obj.optString("groupRoutingPolicy", "").let { raw ->
                    runCatching { GroupRoutingPolicy.valueOf(raw) }.getOrDefault(GroupRoutingPolicy.ROUND_ROBIN)
                },
                maxRelayRounds = obj.optInt("maxRelayRounds", 3).coerceIn(3, 5),
                autonomousChatPace = AutonomousChatPace.entries.firstOrNull {
                    it.name == obj.optString("autonomousChatPace")
                } ?: AutonomousChatPace.BALANCED,
                dotWorkProfile = obj.optString("dotWorkProfile", "").let { raw ->
                    runCatching { DotWorkProfile.valueOf(raw) }.getOrDefault(DotWorkProfile.PURE_CHAT)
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
                dotCustomInstructions = obj.optString("dotCustomInstructions", "").take(1_200),
                pinnedModelKeys = buildList {
                    val arr = obj.optJSONArray("pinnedModelKeys") ?: return@buildList
                    for (i in 0 until minOf(arr.length(), MAX_PINNED_MODELS)) {
                        val key = arr.optString(i, "").trim()
                        if (key.isNotBlank()) add(key)
                    }
                }.distinct(),
                groupMembers = buildList {
                    val arr = obj.optJSONArray("groupMembers") ?: return@buildList
                    for (i in 0 until minOf(arr.length(), MAX_GROUP_MEMBERS)) {
                        val m = arr.optJSONObject(i) ?: continue
                        val agent = runCatching { AgentKind.valueOf(m.optString("agentKind")) }.getOrNull() ?: continue
                        val memberId = m.optString("memberId").ifBlank { continue }
                        val displayName = m.optString("displayName").ifBlank { agentDisplayName(agent) }
                        add(
                            GroupMemberConfig(
                                memberId = memberId,
                                agentKind = agent,
                                modelId = m.optString("modelId", ""),
                                displayName = displayName,
                                mentionHandle = m.optString("mentionHandle").ifBlank { agent.name.lowercase() },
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
                        )
                    }
                },
            )
        }.getOrDefault(TeamDotConfig())
    }

    private fun saveToDisk(cfg: TeamDotConfig) {
        runCatching {
            dir.mkdirs()
            val obj = JSONObject().apply {
                put("dotAgent", cfg.dotAgent?.name ?: "")
                put("dotModelId", cfg.dotModelId)
                put("dotReasoningOptionId", cfg.dotReasoningOptionId)
                put("dotReasoningChoiceId", cfg.dotReasoningChoiceId)
                put("voiceAutoFastModel", cfg.voiceAutoFastModel)
                put("voiceAgent", cfg.voiceAgent?.name ?: "")
                put("voiceModelId", cfg.voiceModelId)
                put("groupName", cfg.groupName.take(MAX_GROUP_NAME_CHARS))
                put("groupAvatarEmoji", cfg.groupAvatarEmoji.take(MAX_AVATAR_EMOJI_CHARS))
                put("ownerNickname", cfg.ownerNickname.take(MAX_OWNER_NICKNAME_CHARS))
                put("ownerAvatarEmoji", cfg.ownerAvatarEmoji.take(MAX_AVATAR_EMOJI_CHARS))
                put("groupAnnouncement", cfg.groupAnnouncement.take(MAX_GROUP_ANNOUNCEMENT_CHARS))
                put("groupAnnouncementUpdatedAtMs", cfg.groupAnnouncementUpdatedAtMs)
                val pinnedMsgsArr = JSONArray()
                cfg.pinnedMessages.take(MAX_PINNED_MESSAGES).forEach { p ->
                    pinnedMsgsArr.put(
                        JSONObject().apply {
                            put("id", p.id)
                            put("sourceMessageId", p.sourceMessageId)
                            put("senderName", p.senderName)
                            put("content", p.content.take(MAX_PINNED_CONTENT_CHARS))
                            put("pinnedAtMs", p.pinnedAtMs)
                        },
                    )
                }
                put("pinnedMessages", pinnedMsgsArr)
                val filesArr = JSONArray()
                cfg.groupFiles.take(MAX_GROUP_FILES).forEach { f ->
                    filesArr.put(
                        JSONObject().apply {
                            put("id", f.id)
                            put("title", f.title.take(MAX_GROUP_FILE_TITLE_CHARS))
                            put("content", f.content.take(MAX_GROUP_FILE_CONTENT_CHARS))
                            put("updatedAtMs", f.updatedAtMs)
                        },
                    )
                }
                put("groupFiles", filesArr)
                put("groupRoutingPolicy", cfg.groupRoutingPolicy.name)
                put("maxRelayRounds", cfg.maxRelayRounds.coerceIn(3, 5))
                put("autonomousChatPace", cfg.autonomousChatPace.name)
                put("dotWorkProfile", cfg.dotWorkProfile.name)
                put("dotBuiltInEnabled", cfg.dotBuiltInEnabled)
                if (cfg.dotBuiltInTemplate != null) put("dotBuiltInTemplate", cfg.dotBuiltInTemplate.take(4_000))
                put("dotChatStyle", cfg.dotChatStyle.name)
                put("dotBubbleStyle", cfg.dotBubbleStyle.name)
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
        const val MAX_AVATAR_EMOJI_CHARS = 16
        const val MAX_MEMBER_ROLE_TITLE_CHARS = 24
        const val MAX_MEMBER_PERSONA_CHARS = 600
        const val MAX_GROUP_ANNOUNCEMENT_CHARS = 2_000
        const val MAX_PINNED_MESSAGES = 20
        const val MAX_PINNED_CONTENT_CHARS = 1_000
        const val MAX_GROUP_FILES = 20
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
