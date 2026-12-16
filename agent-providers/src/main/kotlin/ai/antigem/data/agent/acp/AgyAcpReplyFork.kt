package ai.antigem.data.agent.acp

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.isAgyForkStepId

internal fun AcpChatBackend.canForkFromAgyReplyImpl(id: String): Boolean =
    canFork(id) && supportsAgyReplyFork(id, executors[id]?.client)

private fun AcpChatBackend.supportsAgyReplyFork(id: String, client: AcpClient?): Boolean {
    val record = stateOrNull(id)?.transcript ?: return false
    return record.provider.id == "agy" && !record.conversation.readOnly &&
        !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
        client?.supportsAgyPerTurnFork == true
}

internal fun AcpChatBackend.agyForkStepForReply(id: String, localReplyId: String, client: AcpClient?): String? {
    if (!supportsAgyReplyFork(id, client)) return null
    val reply = stateOrNull(id)?.transcript?.messages?.firstOrNull { it.id == localReplyId } ?: return null
    return reply.nativeEventId?.takeIf { reply.role == MessageRole.ASSISTANT &&
        !reply.isStreaming && reply.content.isNotBlank() && isAgyForkStepId(it) }
}
