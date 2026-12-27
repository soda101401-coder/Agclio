package ai.antigem.ui.chat

import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSnapshot
import ai.antigem.data.session.toSubagentActivity
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.data.session.acpPromptSuggestions
import ai.antigem.data.session.acpSessionNotice
import ai.antigem.data.session.claudeActiveHookNotice
import ai.antigem.data.session.mcpToolProgress
import ai.antigem.data.session.openCodeQuotaExhausted
import ai.antigem.data.session.openCodeRevertStaged
import ai.antigem.data.session.openCodeShellActive
import ai.antigem.data.session.paseoBackgroundWorkCount
import ai.antigem.data.session.paseoLastSendDisposition
import ai.antigem.data.session.paseoWaitingOn
import ai.antigem.data.session.toAgentRunPhase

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
    val waitingOn: String? = null,
    val backgroundWorkCount: Int = 0,
    val sendDisposition: String? = null,
    val promptSuggestions: List<String> = emptyList(),
    val queuedMessages: List<QueuedMessage> = emptyList(),
    val queuedCount: Int = 0,
    val hasCanonicalPlan: Boolean = false,
    val canonicalPlan: StructuredBlock.PlanProgress? = null,
    val canonicalSubagents: List<StructuredBlock.SubagentActivity> = emptyList(),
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
        waitingOn = paseoWaitingOn(),
        backgroundWorkCount = paseoBackgroundWorkCount(),
        sendDisposition = paseoLastSendDisposition(),
        promptSuggestions = if (runState.phase.toAgentRunPhase().isActive) emptyList() else acpPromptSuggestions(),
        queuedMessages = queuedMessages,
        queuedCount = if (canonicalMeta.queueDetailsComplete) queuedMessages.size else maxOf(queuedMessages.size, canonicalMeta.queuedCount),
        hasCanonicalPlan = plans.isNotEmpty(),
        canonicalPlan = toCanonicalPlan(),
        canonicalSubagents = subagents.mapIndexed { idx, s -> s.toSubagentActivity(sequence = idx) },
    )
}

internal fun ChatSessionChrome.nextProjection(snapshot: SessionSnapshot?): ChatSessionChrome {
    val next = snapshot.toChatSessionChrome()
    return if (next.key != null && next.key == key && next.bridgeEpoch == bridgeEpoch && hasCanonicalPlan)
        next.copy(hasCanonicalPlan = true)
    else next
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
