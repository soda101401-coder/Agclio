package com.agclio.ui.team

import com.agclio.core.voice.VoiceSettings
import com.agclio.data.agent.AgentControl
import com.agclio.ui.chat.workerReasoningEffort

/** Only actual phone calls use the existing voice policy; dictated chat stays a text turn. */
internal fun dotTurnManualEffort(
    textEffort: String,
    voiceSettings: VoiceSettings?,
    voiceDirectory: TeamDotReasoningOption?,
): String {
    if (voiceSettings == null) return textEffort
    val native = voiceDirectory?.let {
        AgentControl(it.optionId, it.label, it.nativeDefaultChoiceId, it.choices, category = "reasoning")
    }
    return workerReasoningEffort(native, voiceSettings)
}

/** Retain only this call's exact native model directory, never a text counterpart's chosen tier. */
internal suspend fun TeamDotController.resolveVoiceReasoningDirectory(
    call: TeamDotVoiceCallOwner,
): TeamDotReasoningOption? {
    if (voiceCallOwner !== call) return null
    val owner = TeamDotModelRouter.reasoningOwner(appContext, viewModel, call.agent, call.modelId) ?: return null
    val existing = listOfNotNull(voiceReasoningDirectory, reasoningOption.value)
        .firstOrNull { it.owner == owner }
    val directory = existing ?: TeamDotModelRouter.readReasoningControl(appContext, viewModel, owner)
    if (voiceCallOwner === call) voiceReasoningDirectory = directory
    return directory
}
