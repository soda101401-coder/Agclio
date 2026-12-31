package com.agclio.ui.chat

import com.agclio.data.agent.team.TeamMemberProfile
import com.agclio.domain.model.nativeModelDisplayName
import com.agclio.ui.components.label

internal fun TeamMemberProfile.isManagedRole(): Boolean =
    !id.equals(agentKind.name, ignoreCase = true) && roleInstructions.isNotBlank()

/** The model ID is a native dispatch key, never badge copy. Keep the provider badge short
 * so the actual catalogue display name has room even on the smallest composer popup. */
internal fun TeamMemberProfile.engineModelBadge(): String =
    if (acpProviderId != null) "ACP" else agentKind.label()

/** Display the current provider's authoritative label, including its reported variant.
 * An unresolved protocol placeholder is not a model name. Do not guess its identity. */
internal fun TeamMemberProfile.mentionDisplayName(unknownLabel: String): String {
    val name = if (isManagedRole()) displayName.trim().takeIf { it.isNotBlank() }
        else nativeModelDisplayName(displayName, agentKind, acpProviderId)
            ?: nativeModelDisplayName(modelId, agentKind, acpProviderId)
    return name ?: if (modelId.isBlank()) engineModelBadge() else unknownLabel
}

/** Persistent role names remain the user-authored title. Resolve their model label
 * against the same runtime-verified native choices, not a second name registry. */
internal fun TeamMemberProfile.mentionBoundModelName(
    nativeChoices: List<TeamMemberProfile>,
    unknownLabel: String,
): String? {
    if (modelId.isBlank()) return null // native default, not a known specific model
    return nativeChoices.asSequence().filter {
        !it.isManagedRole() && it.available && it.agentKind == agentKind &&
            it.acpProviderId == acpProviderId && it.modelId == modelId
    }.map { it.mentionDisplayName(unknownLabel) }
        .distinct().toList().singleOrNull() ?: unknownLabel
}
