package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexTranscript.Item
import ai.antigem.data.agent.codex.CodexTranscript.Turn
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class CodexSubagentState(val status: ExecutionState, val message: String?)

internal fun Item.subagentChildId(): String? = when (type) {
    "subAgentActivity" -> json.str("agentThreadId") ?: json.str("childThreadId")
        ?: json.str("subAgentThreadId") ?: json.str("threadId")
    "collabAgentToolCall" -> if (json.str("tool") == "spawnAgent" && json.str("status") != "failed") {
        json.a("receiverThreadIds").orEmpty().firstNotNullOfOrNull { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        } ?: json.a("receiverAgents").orEmpty().firstNotNullOfOrNull {
            it.obj().str("threadId")?.takeIf(String::isNotBlank)
        } ?: json.str("childThreadId") ?: json.str("subAgentThreadId")
    } else null
    else -> null
}?.takeIf { it.isNotBlank() && it != json.str("senderThreadId") }

internal fun Turn.subagentStates(): Map<String, CodexSubagentState> {
    val states = mutableMapOf<String, CodexSubagentState>()
    val children = items.values.mapNotNull(Item::subagentChildId).toSet()
    if (children.isEmpty()) return states

    fun update(id: String, status: ExecutionState, message: String?) {
        val previous = states[id]
        if (status == ExecutionState.UNKNOWN && message.isNullOrBlank()) return
        val nextStatus = status.takeUnless { it == ExecutionState.UNKNOWN } ?: previous?.status ?: status
        states[id] = CodexSubagentState(nextStatus, message?.takeIf { it.isNotBlank() }
            ?: previous?.takeIf { it.status == nextStatus }?.message)
    }

    // An earlier wait can finish after later items have already been inserted.
    val updates = items.values.filter { it.type == "subAgentActivity" || it.type == "collabAgentToolCall" }
        .sortedBy { it.completedAt ?: it.startedAt ?: 0L }
    for (item in updates) {
        val json = item.json
        when (item.type) {
            "subAgentActivity" -> {
                val childId = item.subagentChildId() ?: continue
                val status = when (json.str("kind")) {
                    "spawn", "started", "interacted" -> ExecutionState.RUNNING
                    "completed" -> ExecutionState.SUCCESS
                    "interrupted" -> ExecutionState.CANCELED
                    else -> ExecutionState.UNKNOWN
                }
                update(childId, status, json.str("result") ?: json.str("summary"))
            }
            "collabAgentToolCall" -> for ((id, value) in json.o("agentsStates").orEmpty()) {
                if (id !in children) continue
                val state = value.obj() ?: continue
                val status = when (state.str("status")) {
                    "pendingInit" -> ExecutionState.QUEUED
                    "errored" -> ExecutionState.FAILED
                    "shutdown" -> ExecutionState.TERMINATED
                    else -> ExecutionState.fromLegacyStatus(state.str("status"))
                }
                update(id, status, state.str("message"))
            }
        }
    }
    return states
}

internal fun Item.subagentBlock(
    childId: String, state: CodexSubagentState?, call: ToolCall, sequence: Int, timestampMs: Long,
): StructuredBlock.SubagentActivity {
    val receiver = json.a("receiverAgents").orEmpty().mapNotNull { it.obj() }
        .firstOrNull { it.str("threadId") == childId }
    return StructuredBlock.SubagentActivity(
        id = call.id,
        sequence = sequence,
        timestampMs = timestampMs,
        status = state?.status ?: ExecutionState.UNKNOWN,
        nativeEventId = id.ifBlank { null },
        childConversationId = childId,
        role = json.str("agentPath") ?: json.str("agentNickname") ?: receiver.str("agentNickname")
            ?: json.str("agentRole") ?: receiver.str("agentRole") ?: "子智能体",
        agentType = json.str("kind") ?: json.str("tool") ?: json.str("agentRole") ?: "codex",
        taskPrompt = json.str("prompt") ?: if (type == "subAgentActivity") {
            listOfNotNull(json.str("model"), json.str("reasoningEffort")).joinToString(" · ")
        } else "",
        resultSummary = state?.message ?: json.str("result") ?: json.str("summary").orEmpty(),
        durationMs = call.durationMs,
    )
}
