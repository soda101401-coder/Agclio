package com.agclio.ui.team

import com.agclio.data.agent.AgentControlChoice
import com.agclio.domain.model.AgentKind

/** Identity of the native directory observed independently for Dot. */
internal data class TeamDotReasoningOwner(
    val agent: AgentKind,
    val modelId: String,
    val profile: String,
    val runtimeId: String,
    val runtimeIdentity: Any,
    val host: Any,
    val account: String?,
)

internal data class TeamDotReasoningOption(
    val owner: TeamDotReasoningOwner,
    val optionId: String,
    val label: String,
    val selectedChoiceId: String,
    val choices: List<AgentControlChoice>,
    val nativeDefaultChoiceId: String? = null,
)

/** Native options provide capabilities only. The Dot profile is the source of its selection. */
internal fun TeamDotReasoningOption.projectDotSelection(
    owner: TeamDotReasoningOwner?,
    manualOptionId: String,
    manualChoiceId: String,
): TeamDotReasoningOption? {
    if (owner != this.owner) return null
    val selected = manualChoiceId.takeIf {
        manualOptionId == optionId && choices.any { choice -> choice.id == it }
    }.orEmpty()
    return copy(selectedChoiceId = selected)
}
