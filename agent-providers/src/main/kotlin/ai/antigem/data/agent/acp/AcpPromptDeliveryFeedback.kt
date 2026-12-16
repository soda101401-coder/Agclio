package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageDeliveryFeedback
import ai.antigem.protocol.acp.AcpRpcException
import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Observe only the ordinary prompt RPC, not local preparation, steering, toasts, or stop. */
internal suspend fun AcpChatBackend.observePromptDelivery(
    id: String, nativeSessionId: String, executor: AcpChatBackend.Executor, userId: String, replyId: String,
    userRetained: () -> Boolean, submit: suspend () -> JsonObject,
): JsonObject = try {
    submit()
} catch (failure: IOException) {
    if (userRetained() && executors[id] === executor) change(id) { state ->
        val transcript = state.transcript
        val messages = transcript.messages
        if (transcript.conversation.sessionId != nativeSessionId) state else {
            val feedback = acpPromptDeliveryFeedback(failure, messages.firstOrNull { it.id == replyId })
            if (feedback == null || messages.none { it.id == userId }) state else state.copy(
                transcript = transcript.copy(messages = messages.map {
                    if (it.id == userId) it.copy(deliveryFeedback = feedback) else it
                })
            )
        }
    }
    throw failure
}

/** A local write isn't an acknowledgment; visible Agent work is stronger than a later transport error. */
internal fun acpPromptDeliveryFeedback(failure: IOException, reply: ChatMessage?): MessageDeliveryFeedback? {
    if (reply != null && (reply.content.isNotBlank() || !reply.thoughtText.isNullOrBlank() ||
            reply.toolCalls.isNotEmpty() || reply.structuredBlocks.isNotEmpty())) return null
    val code = ((failure as? AcpRpcException)?.error as? JsonObject)?.get("code") as? JsonPrimitive
    return when (code?.takeUnless { it.isString }?.intOrNull) {
        // The JSON-RPC server declined method routing or parameter validation, before execution.
        -32600, -32601, -32602 -> MessageDeliveryFeedback.NotSent()
        else -> MessageDeliveryFeedback.Unconfirmed
    }
}
