package ai.antigem.ui.team

import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Isolated preferences for Team Dot, strictly separating:
 * 1) Dot text chat profile (user-chosen concrete model + reasoning tier only; zero permission knobs).
 * 2) Voice call fast profile (defaults to auto-picking the fastest low-latency model + low/off reasoning).
 */
internal data class TeamDotConfig(
    val dotAgent: AgentKind? = null,
    val dotModelId: String = "",
    val dotReasoningOptionId: String = "",
    val dotReasoningChoiceId: String = "",
    val voiceAutoFastModel: Boolean = true,
    val voiceAgent: AgentKind? = null,
    val voiceModelId: String = "",
    val groupMembers: List<GroupMemberConfig> = emptyList(),
    val groupRoutingPolicy: GroupRoutingPolicy = GroupRoutingPolicy.ROUND_ROBIN,
    val maxRelayRounds: Int = 3,
    val dotWorkProfile: DotWorkProfile = DotWorkProfile.PURE_CHAT,
    val dotBuiltInEnabled: Boolean = true,
    val dotBuiltInTemplate: String? = null,
    val dotChatStyle: DotChatStyle = DotChatStyle.NATURAL_CHAT,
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

    fun setDotCustomInstructions(instructions: String) {
        val bounded = instructions.take(1_200)
        update { prev -> prev.copy(dotCustomInstructions = bounded) }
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
                    mentionHandle = availableHandle(option, existing),
                )
            } else {
                existing
            }
            prev.copy(groupMembers = next)
        }
    }

    private fun availableHandle(option: TeamDotModelOption, members: List<GroupMemberConfig>): String {
        val label = option.displayName.lowercase().replace(Regex("[^\\p{L}\\p{N}_-]+"), "-").trim('-')
        val base = label.ifBlank { option.agentKind.name.lowercase() }
        return generateSequence(1) { it + 1 }
            .map { if (it == 1) base else "$base-$it" }
            .first { candidate -> members.none { it.mentionHandle.equals(candidate, ignoreCase = true) } }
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
                groupRoutingPolicy = obj.optString("groupRoutingPolicy", "").let { raw ->
                    runCatching { GroupRoutingPolicy.valueOf(raw) }.getOrDefault(GroupRoutingPolicy.ROUND_ROBIN)
                },
                maxRelayRounds = obj.optInt("maxRelayRounds", 3).coerceIn(3, 5),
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
                put("groupRoutingPolicy", cfg.groupRoutingPolicy.name)
                put("maxRelayRounds", cfg.maxRelayRounds.coerceIn(3, 5))
                put("dotWorkProfile", cfg.dotWorkProfile.name)
                put("dotBuiltInEnabled", cfg.dotBuiltInEnabled)
                if (cfg.dotBuiltInTemplate != null) put("dotBuiltInTemplate", cfg.dotBuiltInTemplate.take(4_000))
                put("dotChatStyle", cfg.dotChatStyle.name)
                put("dotCustomInstructions", cfg.dotCustomInstructions.take(1_200))
                val pinnedArr = JSONArray()
                cfg.pinnedModelKeys.take(MAX_PINNED_MODELS).forEach { pinnedArr.put(it) }
                put("pinnedModelKeys", pinnedArr)
                val membersArr = JSONArray()
                cfg.groupMembers.forEach { m ->
                    membersArr.put(
                        JSONObject().apply {
                            put("memberId", m.memberId)
                            put("agentKind", m.agentKind.name)
                            put("modelId", m.modelId)
                            put("displayName", m.displayName)
                            put("mentionHandle", m.mentionHandle)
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
        const val MAX_GROUP_MEMBERS = 5
        const val MIN_GROUP_MEMBERS = 2
        const val MAX_PINNED_MODELS = 8

        @Volatile
        private var instance: TeamDotPreferences? = null

        fun get(context: Context): TeamDotPreferences =
            instance ?: synchronized(this) {
                instance ?: TeamDotPreferences(context.applicationContext).also { instance = it }
            }
    }
}
