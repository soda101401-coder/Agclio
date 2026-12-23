package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal data class CodexSessionControlsKey(val thread: String, val owner: String)
internal data class CodexSessionControls(
    val plan: Boolean?, val tier: JsonElement?, val effort: String? = null, val effortModel: String? = null,
)

/** Keep the thread readback, but do not apply an effort the newly chosen model excludes. */
internal fun CodexSessionControls?.effortForModel(model: String, advertised: List<String>): String? =
    this?.effort?.takeUnless {
        model.isNotBlank() && effortModel != null && effortModel != model && advertised.isNotEmpty() && it !in advertised
    }

internal data class CodexPreparedScope(
    val thread: String,
    val owner: String?,
    val workspace: String,
    val cwd: String?,
) {
    fun matches(id: String, activeOwner: String?, activeWorkspace: String, activeCwd: String?): Boolean =
        thread == id && workspace == activeWorkspace && cwd == activeCwd &&
            (owner == activeOwner || (owner == null && isCodexDraftId(thread)))
}

internal class CodexPlanChoice(val scope: CodexPreparedScope, val plan: Boolean) {
    fun forSession(id: String, activeOwner: String?, workspace: String, cwd: String?): Boolean? =
        plan.takeIf { scope.matches(id, activeOwner, workspace, cwd) }
}

internal class CodexEffortChoice(val scope: CodexPreparedScope, val model: String, val effort: String) {
    fun matchesModel(activeModel: String): Boolean = model == activeModel || (model.isBlank() && isCodexDraftId(scope.thread))
}

internal fun JsonObject?.codexNativePlan(): Boolean? = when (o("collaborationMode").str("mode")) {
    "plan" -> true
    "default" -> false
    else -> null
}

internal fun mergeCodexSessionControls(prior: CodexSessionControls?, raw: JsonObject?): CodexSessionControls? {
    val plan = raw.codexNativePlan()
    val tier = raw?.get("serviceTier")
    val effortKey = when {
        raw?.containsKey("effort") == true -> "effort"
        raw?.containsKey("reasoningEffort") == true -> "reasoningEffort"
        else -> null
    }
    if (plan == null && tier == null && effortKey == null) return prior
    val effort = if (effortKey == null) prior?.effort else raw.str(effortKey)?.takeIf(String::isNotBlank)
    val effortModel = if (effortKey == null) prior?.effortModel
        else raw.str("model")?.takeIf { effort != null && it.isNotBlank() }
    return CodexSessionControls(plan ?: prior?.plan, tier ?: prior?.tier, effort, effortModel)
}

internal fun CodexSessionFacade.sessionControlsKey(threadId: String): CodexSessionControlsKey? {
    val owner = if (client.usesRustRuntime()) {
        val runtime = nativeRuntimeId(threadId) ?: return null
        RustCodexRuntime.existingBinding(application, runtime)?.bindingId ?: return null
    } else "remote:${ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl}"
    return CodexSessionControlsKey(threadId, owner)
}

internal fun CodexSessionFacade.stagedCodexPlan(threadId: String): Boolean? =
    currentConversation.value?.takeIf { it.id == threadId }?.let { conv ->
        _planMode.value?.forSession(threadId, sessionControlsKey(threadId)?.owner, conv.workspaceUri, conv.workingDirectory)
    }

internal fun CodexSessionFacade.currentCodexPlan(threadId: String): Boolean? =
    stagedCodexPlan(threadId) ?: observedCodexPlan(threadId)

internal fun CodexSessionFacade.observedCodexPlan(threadId: String): Boolean? =
    observedCodexControls(threadId)?.plan

internal fun CodexSessionFacade.observedCodexControls(threadId: String): CodexSessionControls? =
    sessionControlsKey(threadId)?.let { sessionControls.value[it] }

internal fun CodexSessionFacade.rememberCodexSessionControls(
    threadId: String, raw: JsonObject?, binding: RustCodexRuntime.Binding?,
) {
    if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return
    val key = CodexSessionControlsKey(threadId, binding?.bindingId ?: "remote:${ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl}")
    sessionControls.update { active ->
        val next = mergeCodexSessionControls(active[key], raw)
        if (next == null || next == active[key]) active
        // Keep recent confirmations, never reuse them after the owning service binding changes.
        else ((active - key).entries.toList().takeLast(63).associate { it.toPair() }) + (key to next)
    }
}

/** Resolve exactly the value the selector shows and the next turn applies. */
internal fun effectiveCodexEffort(
    selected: String, preferred: String, modelDefault: String?, supported: List<String>, useDraftDefault: Boolean,
): String? {
    if (selected.isNotBlank() && (supported.isEmpty() || selected in supported)) return selected
    if (!useDraftDefault) return null
    return CodexPersistentModeOptions(supported).regularEffort(preferred, modelDefault)
}

internal fun isCodexDraftId(id: String?): Boolean = id?.startsWith("codex-new-") == true
