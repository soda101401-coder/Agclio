package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshModelSpec

internal data class DshPlanMode(val active: Boolean, val pending: Boolean = false) {
    val target: Boolean get() = active != pending
    val observedChoiceId: String get() = if (active) "plan" else "execute"
    val transition: AgentControlTransition? get() = if (pending) {
        AgentControlTransition(if (target) "plan" else "execute", AgentControlWriteState.AwaitingNative)
    } else null
}

internal data class DshDraftControlOwner(val origin: String, val draftIdentity: Any, val accountId: String?)

internal data class DshDraftAgentPreset(val owner: DshDraftControlOwner, val workspace: String?, val id: String) {
    val origin: String get() = owner.origin

    fun isFor(binding: AgentControlBinding?, actualWorkspace: String? = binding?.workspaceId): Boolean =
        binding != null && binding.owner == owner && binding.workspaceId == workspace && workspace == actualWorkspace
}

internal fun DshModelCatalog.dshDraftModelId(preferred: String): String = when {
    preferred.isBlank() -> defaultSelection?.compositeId.orEmpty()
    ':' in preferred -> preferred
    // Older app preferences saved only the model name.
    else -> providers.asSequence()
        .filter { it.available }
        .flatMap { it.models.asSequence() }
        .firstOrNull { it.compositeId.substringAfter(':').equals(preferred, ignoreCase = true) }
        ?.compositeId ?: preferred
}

/** Follow a native profile only for its own model; no declaration means no explicit override. */
internal fun DshModelSpec.dshReasoningEffort(
    selected: String?, profileDefault: DshModelSelection? = null,
): String? {
    val profileEffort = profileDefault?.takeIf { it.provider == providerId && it.model == modelId }?.reasoningEffort
    return selected?.takeIf { it in reasoningEfforts }
        ?: profileEffort?.takeIf { it in reasoningEfforts }
        ?: defaultReasoningEffort?.takeIf { it in reasoningEfforts }
}

internal data class DshSessionControlState(
    val sessionId: String, val plan: DshPlanMode?, val model: DshModelSelection?, val modelKnown: Boolean,
) {
    fun displayedModel(owner: String, default: DshModelSelection?): DshModelSelection? =
        if (sessionId == owner && modelKnown) model ?: default else null
}
