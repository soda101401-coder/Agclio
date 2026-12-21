package ai.antigem.ui.team

import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlType
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.chat.ChatViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Reasoning/thinking tier choice exposed for a specific Dot model.
 * Strictly excludes permissions, approvals, and developer mode knobs.
 */
internal data class TeamDotReasoningOption(
    val optionId: String,
    val label: String,
    val selectedChoiceId: String,
    val choices: List<AgentControlChoice>,
)

/**
 * Shared zero-LLM-cost task complexity detector and reasoning-tier resolver used by both
 * Coordinator (Solo) mode and Group Chat mode for session-aware monotonic ("low" -> sticky "high") tiering.
 */
internal object TeamDotEffortPolicy {
    const val EFFORT_LOW = "low"
    const val EFFORT_HIGH = "high"

    private val complexSignalPattern = Regex(
        """(```|\.(kt|java|rs|ts|tsx|js|py|go|cpp|gradle|toml|yaml|yml|json)\b|\b(refactor|architect|architecture|debug|compile|build|crash|exception|stacktrace|migration|benchmark|optimize|implement|patch|diff)\b|重构|架构|排查|调试|编译|构建|报错|崩溃|异常|迁移|优化|实现|改代码|写代码|修\s*bug)""",
        RegexOption.IGNORE_CASE,
    )

    fun isComplexTaskPrompt(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length >= 280) return true
        return complexSignalPattern.containsMatchIn(trimmed)
    }

    fun resolveChoiceId(option: TeamDotReasoningOption, targetEffort: String): String? {
        if (option.choices.isEmpty()) return null
        val wantHigh = targetEffort == EFFORT_HIGH
        val keys = if (wantHigh) {
            listOf("high", "max", "deep", "heavy", "xhigh")
        } else {
            listOf("low", "minimal", "fast", "light", "off", "none")
        }
        val matched = keys.firstNotNullOfOrNull { key ->
            option.choices.firstOrNull { choice ->
                val idNorm = choice.id.lowercase()
                val labelNorm = choice.label.lowercase()
                idNorm == key || idNorm.contains(key) || labelNorm.contains(key)
            }
        }
        return matched?.id ?: if (wantHigh) option.choices.last().id else option.choices.first().id
    }
}

/**
 * Resolved fast model target for voice calls (decoupled from Dot's user-chosen text model).
 */
internal data class TeamDotFastVoiceTarget(
    val agentKind: AgentKind,
    val modelId: String,
    val displayName: String,
    val autoSelected: Boolean,
)

/**
 * Unified 5-backend (AGY, Codex, Claude, OpenCode, DSH) router for Team Dot:
 * - Exposes ONLY concrete Models + Reasoning Tiers (`AgentControlCategory.REASONING`),
 *   intentionally hiding all permissions, approval modes, and sandbox knobs.
 * - Keeps Dot text chat model/tier completely separate from Voice Call's fast low-latency model.
 */
internal object TeamDotModelRouter {

    fun collectAvailableModels(
        viewModel: ChatViewModel,
        selectedAgent: AgentKind,
        selectedModelId: String,
    ): List<TeamDotModelOption> {
        val enabled = viewModel.enabledAgents.value
            .ifEmpty { setOf(selectedAgent) }
            .toList()
        val options = mutableListOf<TeamDotModelOption>()
        enabled.forEach { kind ->
            val models = when (kind) {
                AgentKind.AGY -> viewModel.agyBackend.availableModels.value
                AgentKind.CODEX -> viewModel.codexBackend.availableModels.value
                AgentKind.CLAUDE -> viewModel.claudeBackend.availableModels.value
                AgentKind.OPENCODE -> viewModel.openCodeBackend.availableModels.value
                AgentKind.DSH -> viewModel.dshBackend.availableModels.value
            }
            if (models.isEmpty()) {
                options += TeamDotModelOption(
                    agentKind = kind,
                    modelId = "",
                    displayName = agentDisplayName(kind),
                    selected = kind == selectedAgent && selectedModelId.isBlank(),
                )
            } else {
                models.forEach { model ->
                    val name = model.displayName.ifBlank { model.id }
                    options += TeamDotModelOption(
                        agentKind = kind,
                        modelId = model.id,
                        displayName = name,
                        selected = kind == selectedAgent && (
                            selectedModelId == model.id ||
                                (selectedModelId.isBlank() && options.none { it.selected })
                            ),
                    )
                }
            }
        }
        return options
    }

    /**
     * Observes ONLY the reasoning/thinking tier control for [agentKind] + [modelId].
     * All permission, sandbox, and developer mode controls are stripped out.
     */
    fun observeReasoningControl(
        viewModel: ChatViewModel,
        agentKind: AgentKind,
        modelId: String,
    ): Flow<TeamDotReasoningOption?> {
        val backend = viewModel.backendRegistry.backendOf(agentKind) as? AgentChatOptionsBackend
            ?: return flowOf(null)
        val effectiveModelId = modelId.ifBlank {
            whenever(agentKind, viewModel)
        }
        if (effectiveModelId.isBlank()) return flowOf(null)
        return backend.observeChatOptions(effectiveModelId)
            .map { controls -> controls.firstOrNull { isExposedReasoningControl(it) }?.toDotReasoningOption() }
            .distinctUntilChanged()
    }

    private fun whenever(agentKind: AgentKind, viewModel: ChatViewModel): String = when (agentKind) {
        AgentKind.AGY -> viewModel.agyBackend.availableModels.value.firstOrNull()?.id.orEmpty()
        AgentKind.CODEX -> viewModel.codexBackend.availableModels.value.firstOrNull()?.id.orEmpty()
        AgentKind.CLAUDE -> viewModel.claudeBackend.availableModels.value.firstOrNull()?.id.orEmpty()
        AgentKind.OPENCODE -> viewModel.openCodeBackend.availableModels.value.firstOrNull()?.id.orEmpty()
        AgentKind.DSH -> viewModel.dshBackend.availableModels.value.firstOrNull()?.id.orEmpty()
    }

    /**
     * Applies Dot's concrete model + reasoning tier to the target backend without exposing or altering permissions.
     */
    fun applyDotProfile(
        viewModel: ChatViewModel,
        config: TeamDotConfig,
        fallbackAgent: AgentKind,
        targetConversationId: String?,
    ) {
        val conversation = viewModel.currentConversation.value ?: return
        if (conversation.id != targetConversationId || conversation.agent != fallbackAgent || conversation.readOnly ||
            conversation.acpProvider != null || conversation.paseo || config.dotAgent != fallbackAgent
        ) return
        val convId = conversation.id
        val backend = viewModel.backendRegistry.backendOf(fallbackAgent)
        val modelId = config.dotModelId
        if (modelId.isNotBlank()) viewModel.selectModelForConversation(convId, modelId)
        val optionId = config.dotReasoningOptionId
        val choiceId = config.dotReasoningChoiceId
        if (optionId.isNotBlank() && choiceId.isNotBlank()) {
            (backend as? AgentChatOptionsBackend)?.selectChatOption(
                conversationId = convId,
                modelId = modelId,
                optionId = optionId,
                choiceId = choiceId,
            )
        }
    }

    /**
     * Resolves the fast/low-latency model for Voice Calls, completely independent from Dot text chat.
     * Prioritizes lightweight/fast models (`flash-lite`, `nano`, `mini`, `flash`, `haiku`, `fast`, `lite`)
     * so voice calls stream back immediately instead of stalling on slow high-reasoning models.
     */
    fun resolveFastVoiceTarget(
        viewModel: ChatViewModel,
        config: TeamDotConfig,
        fallbackAgent: AgentKind,
        modelOptions: List<TeamDotModelOption> = collectAvailableModels(viewModel, fallbackAgent, selectedModelId = ""),
    ): TeamDotFastVoiceTarget {
        val allModels = modelOptions.filter { it.agentKind == fallbackAgent }
        if (!config.voiceAutoFastModel && config.voiceAgent != null && config.voiceModelId.isNotBlank()) {
            val matched = allModels.firstOrNull {
                it.agentKind == config.voiceAgent && it.modelId == config.voiceModelId
            }
            if (matched != null) {
                return TeamDotFastVoiceTarget(
                    agentKind = matched.agentKind,
                    modelId = matched.modelId,
                    displayName = matched.displayName,
                    autoSelected = false,
                )
            }
        }
        val bestFast = allModels
            .filter { it.modelId.isNotBlank() }
            .minByOrNull { fastModelLatencyScore(it.modelId, it.displayName) }
        return if (bestFast != null) {
            TeamDotFastVoiceTarget(
                agentKind = bestFast.agentKind,
                modelId = bestFast.modelId,
                displayName = bestFast.displayName,
                autoSelected = true,
            )
        } else {
            TeamDotFastVoiceTarget(
                agentKind = fallbackAgent,
                modelId = "",
                displayName = agentDisplayName(fallbackAgent),
                autoSelected = true,
            )
        }
    }

    private fun isExposedReasoningControl(control: AgentControl): Boolean =
        control.semantic == AgentControlCategory.REASONING &&
            control.type != AgentControlType.READ_ONLY &&
            control.choices.size >= 2

    private fun AgentControl.toDotReasoningOption(): TeamDotReasoningOption = TeamDotReasoningOption(
        optionId = id,
        label = label,
        selectedChoiceId = transition?.targetId ?: selectedId ?: choices.firstOrNull()?.id.orEmpty(),
        choices = choices,
    )

    private fun fastModelLatencyScore(modelId: String, displayName: String): Int {
        val key = "${modelId.lowercase()} ${displayName.lowercase()}"
        return when {
            "flash-lite" in key || "nano" in key -> 10
            "flash" in key || "haiku" in key -> 20
            "mini" in key || "lite" in key || "fast" in key || "spark" in key -> 30
            "sonnet" in key || "v3" in key || "coder" in key -> 50
            "pro" in key || "gpt-5" in key -> 70
            "opus" in key || "ultra" in key || "max" in key || "o1" in key || "o3" in key -> 90
            else -> 60
        }
    }
}

/**
 * Snapshot-and-restore helper for Voice Calls (mirrors [ai.antigem.ui.chat.PhoneCallReasoning]).
 * Temporarily routes a Team Dot voice call onto the fast low-latency model and restores the
 * user's previous agent/model cleanly as soon as the call ends.
 */
internal class PhoneCallModelSwap(private val viewModel: ChatViewModel) {
    private data class Snapshot(
        val agent: AgentKind,
        val modelId: String,
        val conversationId: String?,
    )

    private var saved: Snapshot? = null

    fun applyFastVoiceModel(target: TeamDotFastVoiceTarget, conversationId: String?) {
        val current = viewModel.currentConversation.value ?: return
        if (current.id != conversationId || current.agent != target.agentKind || current.readOnly ||
            current.acpProvider != null || current.paseo || current.isCloud
        ) return
        val backend = viewModel.backendRegistry.backendOf(current.agent)
        val previous = backend.selectedModelId.value
        if (previous.isBlank() || target.modelId.isBlank() || previous == target.modelId) return
        saved = Snapshot(current.agent, previous, current.id)
        viewModel.selectModelForConversation(current.id, target.modelId)
    }

    fun restore() {
        val snap = saved ?: return
        saved = null
        val current = viewModel.currentConversation.value ?: return
        if (current.agent == snap.agent && (current.id == snap.conversationId ||
            current.firstPromptHandoff?.draftId == snap.conversationId)
        ) viewModel.selectModelForConversation(current.id, snap.modelId)
    }
}
