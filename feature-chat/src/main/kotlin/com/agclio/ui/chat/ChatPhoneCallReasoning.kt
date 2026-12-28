package com.agclio.ui.chat

import com.agclio.core.voice.VoiceCallThinkingTier
import com.agclio.core.voice.VoiceModeSessionController
import com.agclio.core.voice.VoiceSettings
import com.agclio.core.voice.VoiceSessionPhase
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlBinding
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlType
import com.agclio.data.agent.AgentControlScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.collect

internal class PhoneCallReasoning(private val viewModel: ChatViewModel) {
    private data class Change(
        val surface: ComposerControlSurface,
        val option: AgentControl,
        val binding: AgentControlBinding,
        val original: String,
        val target: String,
    )

    private var change: Change? = null

    fun select(surface: ComposerControlSurface, option: AgentControl, target: String): Boolean {
        val binding = viewModel.captureControlBinding(surface, option) ?: return false
        val current = option.transition?.targetId ?: option.selectedId ?: return false
        if (option.choices.none { it.id == current }) return false
        val prior = change
        if (prior != null && (prior.surface != surface || prior.binding != binding || prior.option.id != option.id)) {
            restore()
        }
        if (current != target) {
            val original = change?.original ?: current
            change = Change(surface, option, binding, original, target)
            viewModel.selectComposerControl(surface, option, target, binding)
        }
        return true
    }

    fun restore() {
        val prior = change ?: return
        change = null
        if (prior.original != prior.target) {
            viewModel.selectComposerControl(prior.surface, prior.option, prior.original, prior.binding)
        }
    }
}

@Composable
internal fun PhoneCallReasoningEffect(
    viewModel: ChatViewModel,
    controller: VoiceModeSessionController,
    reasoning: PhoneCallReasoning,
    active: Boolean,
    settings: VoiceSettings,
    origin: SendOriginSnapshot?,
) {
    val modelId by viewModel.selectedModelId.collectAsStateWithLifecycle()
    val effectiveModelId = modelId
    val desired = settings.voiceCallThinkingTier.takeIf { active && settings.voiceCallAutoLowThinking }
    DisposableEffect(reasoning) { onDispose { reasoning.restore() } }
    LaunchedEffect(origin, effectiveModelId, desired) {
        controller.updatePhoneCallThinkingTier(null)
        if (desired == null || origin == null) {
            reasoning.restore()
            return@LaunchedEffect
        }
        var requested: Pair<ComposerControlSurface, String>? = null
        fun observe(surface: ComposerControlSurface?, options: List<AgentControl>) {
            val phase = controller.state.value.phase
            if (phase != VoiceSessionPhase.IDLE && phase != VoiceSessionPhase.ERROR && surface != null &&
                origin.matchesDestination(viewModel.currentSendOrigin().snapshot())
            ) {
                val selection = options.asSequence().filter {
                    it.semantic == AgentControlCategory.REASONING && it.scope == AgentControlScope.SESSION &&
                        it.type != AgentControlType.READ_ONLY && it.choices.size >= 2
                }.mapNotNull { option ->
                    phoneCallReasoningChoice(option, desired)?.let { option to it }
                }.minByOrNull { (_, choice) -> if (choice.second == desired) 0 else 1 }
                if (selection != null) {
                    val (option, choice) = selection
                    val (id, tier) = choice
                    val key = surface to id
                    if (requested != key && reasoning.select(surface, option, id)) requested = key
                    controller.updatePhoneCallThinkingTier(tier.takeIf { option.selectedId == id })
                    return
                }
            }
            controller.updatePhoneCallThinkingTier(null)
        }
        if (origin.acpProvider != null) {
            viewModel.activeControls.collect { controls ->
                observe(controls?.let { viewModel.routedControlSurface(it) }, controls?.options.orEmpty())
            }
        } else {
            val conversation = viewModel.currentConversation.value
            val backend = viewModel.nativeChatOptionsBackend(conversation, viewModel.newChatAgent.value)
                ?: return@LaunchedEffect
            if (effectiveModelId.isBlank()) return@LaunchedEffect
            backend.observeChatOptions(effectiveModelId).collect { options ->
                observe(viewModel.nativeControlSurface(backend, origin.conversationId, effectiveModelId), options)
            }
        }
    }
}

internal fun phoneCallReasoningChoice(
    option: AgentControl,
    desired: VoiceCallThinkingTier,
): Pair<String, VoiceCallThinkingTier>? {
    fun choice(vararg labels: String): String? = option.choices.firstOrNull {
        it.id.trim().lowercase() in labels || it.label.trim().lowercase() in labels
    }?.id
    if (desired == VoiceCallThinkingTier.OFF) {
        choice("off", "none", "false", "disabled", "0", "no", "关闭", "关")?.let {
            return it to VoiceCallThinkingTier.OFF
        }
    }
    choice("low", "低")?.let { return it to VoiceCallThinkingTier.LOW }
    if (desired == VoiceCallThinkingTier.OFF) {
        return choice("minimal", "min", "lowest", "极低")?.let { it to VoiceCallThinkingTier.LOW }
    }
    return choice("medium", "中", "中等")?.let { it to VoiceCallThinkingTier.MEDIUM }
}

/** Independent workers inherit the model's current effort when it offers neither low nor medium. */
internal fun workerReasoningEffort(option: AgentControl?, settings: VoiceSettings): String {
    val current = option?.selectedId?.takeIf { it.isNotBlank() }
    if (option != null && settings.voiceCallAutoLowThinking) {
        phoneCallReasoningChoice(option, settings.voiceCallThinkingTier)?.let { return it.first }
    }
    return current ?: "low"
}
