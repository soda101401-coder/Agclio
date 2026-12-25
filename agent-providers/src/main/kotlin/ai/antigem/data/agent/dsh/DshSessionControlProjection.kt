package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshModelSpec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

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

/** One projection per followed session. An exact Host baseline supersedes legacy follow events. */
internal class DshSessionControlProjection {
    var plan: DshPlanMode? = null
        private set
    var permission: String? = null
        private set

    var model: DshModelSelection? = null
        private set
    var modelKnown = false
        private set
    var agentPreset: String? = null
        private set
    var agentPresetSelectable: Boolean? = null
        private set
    private var nativeSeq: Int? = null

    fun acceptBaseline(reply: JsonObject): Boolean {
        if (reply.str("kind") != "sequenced") return false
        val seq = (reply["asOfSeq"] as? JsonPrimitive)?.intOrNull ?: return false
        val values = reply["values"] as? JsonObject ?: return false
        if (nativeSeq?.let { seq < it } == true) return false
        plan = dshPlanMode(values["plan"] as? JsonObject)
        permission = (values["permissions"] as? JsonObject)?.str("currentValue")
        setModel(values["modelSelection"] as? JsonObject)
        agentPreset = values.str("agentPreset")
        agentPresetSelectable = (values["agentPresetSelectable"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        nativeSeq = seq
        return true
    }

    private fun setModel(value: JsonObject?) {
        modelKnown = value?.containsKey("next") == true
        val next = value?.get("next") as? JsonObject
        val provider = next?.str("provider")?.takeIf { it.isNotBlank() }
        val name = next?.str("model")?.takeIf { it.isNotBlank() }
        model = if (provider != null && name != null) DshModelSelection(provider, name, next.str("reasoningEffort")) else null
    }
}

private fun dshPlanMode(value: JsonObject?): DshPlanMode? {
    val active = (value?.get("active") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return null
    val pending = (value["pending"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
    return DshPlanMode(active, pending)
}

internal fun isDshSessionControlCommand(line: String): Boolean =
    line.trimStart().takeWhile { !it.isWhitespace() }.lowercase() in setOf("/plan", "/permission")

/** Recheck after waiting for an earlier command; do not retarget a queued user action. */
internal suspend fun <T, R> executeDshBound(
    target: T, current: () -> T?, execute: suspend (T) -> R,
): R {
    check(current() == target) { "SESSION_CHANGED" }
    return execute(target)
}


/** Explicit model selection may replace the model. A reasoning adjustment is bound to what the user saw. */
internal fun dshModelForWrite(model: String, expectedModel: String?, current: String?): String? {
    if (expectedModel == null) return model
    if (expectedModel.isBlank() && current == "") return null
    check(current != null && current == expectedModel) { "当前模型已变化或尚未同步，请重新选择推理档位。" }
    return current
}

/** Host command result; selection still comes from the original session projection. */
internal fun dshCommandWriteState(reply: JsonElement): AgentControlWriteState {
    val result = (reply as? JsonObject)?.get("result") as? JsonObject
    return when (result?.str("kind")) {
        "success" -> AgentControlWriteState.Accepted
        "error" -> AgentControlWriteState.Rejected(result.str("text"))
        else -> AgentControlWriteState.AwaitingNative
    }
}
