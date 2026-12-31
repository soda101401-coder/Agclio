package com.agclio.ui.chat

import com.agclio.data.session.SessionRunDirectory
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun focusedChatRunSnapshot(
    conversation: Conversation?,
    snapshots: SessionRunDirectory,
): AgentRunSnapshot {
    if (conversation == null) return AgentRunSnapshot.IDLE
    return snapshots[conversation]
        ?: conversation.firstPromptHandoff?.takeIf { it.conversationId == conversation.id }?.let { handoff ->
            snapshots[conversation.copy(id = handoff.draftId)]
                ?.takeIf { it.agent == conversation.agent && it.phase == AgentRunPhase.WAITING_MODEL }
                ?.copy(conversationId = conversation.id)
        }
        ?: AgentRunSnapshot.IDLE
}

/** Select before collecting in composition: unrelated runtime rows cannot change this chat. */
internal fun observeFocusedChatRun(
    conversation: Conversation?,
    snapshots: Flow<SessionRunDirectory>,
): Flow<AgentRunSnapshot> = snapshots.map { focusedChatRunSnapshot(conversation, it) }.distinctUntilChanged()
