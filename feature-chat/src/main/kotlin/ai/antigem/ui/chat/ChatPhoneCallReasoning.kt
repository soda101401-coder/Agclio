package ai.antigem.ui.chat

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.core.voice.VoiceCallThinkingTier
import ai.antigem.core.voice.VoiceModeSessionController
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.core.voice.VoiceSessionPhase
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlScope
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
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val paseoSessionControls by viewModel.paseoBackend.sessionControls.collectAsStateWithLifecycle()
    val effectiveModelId = when {
        origin?.paseo == true -> {
            val convId = origin.conversationId
            val isDraft = isPaseoDraftId(convId)
            if (isDraft) {
                currentConv?.modelId?.takeIf { it.isNotBlank() }.orEmpty()
            } else {
                convId?.let { paseoSessionControls[it]?.model }?.takeIf { it.isNotBlank() }
                    ?: currentConv?.modelId?.takeIf { it.isNotBlank() }
                    ?: ""
            }
        }
        else -> modelId
    }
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
                val option = options.firstOrNull {
                    it.semantic == AgentControlCategory.REASONING && it.scope == AgentControlScope.SESSION &&
                        it.type != AgentControlType.READ_ONLY && it.choices.size >= 2
                }
                val choice = option?.let { phoneCallReasoningChoice(it, desired) }
                if (option != null && choice != null) {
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
    val off = choice("off", "none", "false", "disabled", "0", "no", "关闭", "关")
        ?.let { it to VoiceCallThinkingTier.OFF }
    val low = (choice("minimal", "min", "lowest", "极低") ?: choice("low", "fast", "brief", "低"))
        ?.let { it to VoiceCallThinkingTier.LOW }
    return when (desired) {
        VoiceCallThinkingTier.OFF -> off ?: low
        VoiceCallThinkingTier.LOW -> low ?: off
    }
}
