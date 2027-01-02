package com.agclio.ui.chat

import com.agclio.data.session.ProviderId
import com.agclio.data.session.RunPhase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.toSubagentActivity
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.PlanStepItem
import com.agclio.domain.model.QueuedMessage
import com.agclio.domain.model.StructuredBlock
import com.agclio.data.session.acpPromptSuggestions
import com.agclio.data.session.acpSessionNotice
import com.agclio.data.session.claudeActiveHookNotice
import com.agclio.data.session.mcpToolProgress
import com.agclio.data.session.openCodeQuotaExhausted
import com.agclio.data.session.openCodeRevertStaged
import com.agclio.data.session.openCodeShellActive
import com.agclio.data.session.toAgentRunPhase

/** Immutable display values from one revision of the Rust session. */
internal data class ChatSessionChrome(
    val key: SessionKey? = null,
    val bridgeEpoch: Long? = null,
    val mcpProgress: String? = null,
    val quotaExhausted: Boolean = false,
    val claudeHook: String? = null,
    val shellActive: Boolean = false,
    val revertStaged: Boolean = false,
    val acpNotice: String? = null,
    val promptSuggestions: List<String> = emptyList(),
    val queuedMessages: List<QueuedMessage> = emptyList(),
    val queuedCount: Int = 0,
    val hasCanonicalPlan: Boolean = false,
    val canonicalPlan: StructuredBlock.PlanProgress? = null,
    val canonicalSubagents: List<StructuredBlock.SubagentActivity> = emptyList(),
    val hasCanonicalSubagents: Boolean = false,
    val canonicalSubagentIds: Set<String> = emptySet(),
    val canResumeDshQueue: Boolean = false,
) {
    fun forSession(selected: SessionKey?): ChatSessionChrome =
        if (key == selected) this else ChatSessionChrome()
}

internal fun SessionSnapshot?.toChatSessionChrome(): ChatSessionChrome {
    if (this == null) return ChatSessionChrome()
    val queuedMessages = canonicalMeta.queuedItems.map { it.asQueuedMessage() }
    return ChatSessionChrome(
        key = key,
        bridgeEpoch = bridgeEpoch,
        mcpProgress = if (key.provider == ProviderId.CODEX) {
            mcpToolProgress().values.lastOrNull()?.message?.trim()?.takeIf(String::isNotBlank)
        } else null,
        quotaExhausted = openCodeQuotaExhausted(),
        claudeHook = claudeActiveHookNotice(),
        shellActive = openCodeShellActive(),
        revertStaged = openCodeRevertStaged(),
        acpNotice = acpSessionNotice(),
        promptSuggestions = if (runState.phase.toAgentRunPhase().isActive) emptyList() else acpPromptSuggestions(),
        queuedMessages = queuedMessages,
        canResumeDshQueue = canonicalMeta.chatChrome?.canResumeDshQueue
            ?: (key.provider == ProviderId.DSH && runState.phase == RunPhase.IDLE &&
                ((nativeExt as? JsonObject)?.get("dshQueue") as? JsonArray)?.any {
                    (it as? JsonObject)?.get("placement") == JsonPrimitive("queued")
                } == true),
        queuedCount = if (canonicalMeta.queueDetailsComplete) queuedMessages.size else maxOf(queuedMessages.size, canonicalMeta.queuedCount),
        hasCanonicalPlan = canonicalMeta.planProjectionComplete || plans.isNotEmpty(),
        canonicalPlan = toCanonicalPlan(),
        canonicalSubagents = if (canonicalMeta.subagentProjectionComplete) currentNativeSubagents()
            else subagents.mapIndexed { idx, s -> s.toSubagentActivity(sequence = idx) },
        hasCanonicalSubagents = canonicalMeta.subagentProjectionComplete,
        canonicalSubagentIds = if (canonicalMeta.subagentProjectionComplete) buildSet {
            for (row in subagents) { add(row.subagentId); row.childSessionId?.let(::add) }
        } else emptySet(),
    )
}

internal fun ChatSessionChrome.nextProjection(snapshot: SessionSnapshot?): ChatSessionChrome {
    val next = snapshot.toChatSessionChrome()
    return if (next.key != null && next.key == key && next.bridgeEpoch == bridgeEpoch && hasCanonicalPlan)
        next.copy(hasCanonicalPlan = true)
    else next
}

/** Only presentation filtering: Rust already owns identity and status. */
private fun SessionSnapshot.currentNativeSubagents(): List<StructuredBlock.SubagentActivity> {
    val visibleTurn = runState.activeTurnId ?: messages.lastOrNull { it.role == "user" || it.role == "assistant" }?.turnId
    return buildList {
        for (row in subagents) {
            val activity = row.toSubagentActivity(sequence = size)
            val state = activity.status
            if (state.isActive || state == ExecutionState.WAITING_APPROVAL || state == ExecutionState.WAITING_INPUT ||
                visibleTurn != null && row.turnId == visibleTurn) add(activity)
        }
    }
}

/** Adapt the native plan already in the current WS projection to the existing card renderer. */
private fun SessionSnapshot.toCanonicalPlan(): StructuredBlock.PlanProgress? {
    val activeTurn = runState.activeTurnId
    val activePlan = plans.lastOrNull { it.planId == activeTurn }
    val plan = activePlan ?: plans.lastOrNull() ?: return null
    val steps = plan.entries.mapNotNull { step ->
        step.content.trim().takeIf(String::isNotEmpty)?.let { PlanStepItem(it, step.status) }
    }
    val summary = plan.markdown?.trim().orEmpty().ifBlank { plan.explanation?.trim().orEmpty() }
    if (steps.isEmpty() && summary.isBlank()) return null
    val complete = steps.isNotEmpty() && steps.all { it.executionState.isTerminal }
    if (complete && activeTurn != null && activePlan == null) return null
    return StructuredBlock.PlanProgress(
        id = "rust-plan:${plan.planId}",
        status = if (complete) ExecutionState.worstOf(steps.map { it.executionState }) else ExecutionState.RUNNING,
        steps = steps,
        markdownSummary = summary,
    )
}
