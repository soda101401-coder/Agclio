package ai.antigem.data.memory

import ai.antigem.data.agent.AgentRuntimeObservation
import ai.antigem.domain.model.Conversation

/**
 * Legacy memory auto-sync is intentionally paused pending the independent Memory Core.
 * Existing `~/.antigem/memory` files and [MemoryBridgeClient] read/export/manage endpoints
 * remain intact so user data is preserved for future migration.
 */
object MemorySync {
    fun start(@Suppress("UNUSED_PARAMETER") source: AgentRuntimeObservation) = Unit

    suspend fun sync(@Suppress("UNUSED_PARAMETER") c: Conversation) = Unit

    fun refreshOpenChat() = Unit

    fun onChatDeleted(@Suppress("UNUSED_PARAMETER") chatId: String) = Unit
}
