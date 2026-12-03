package ai.antigem.data.agent

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * State of the chat on screen, shared between ChatViewModel and the agent backend that owns the active conversation.
 */
class ChatSessionStore {
    val conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val currentConversation = MutableStateFlow<Conversation?>(null)
    val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val conversationError = MutableStateFlow<String?>(null)
    val userEmail = MutableStateFlow<String?>(null)
    val attachments = MutableStateFlow<List<ChatAttachment>>(emptyList())
    val terminatedToolDialog = MutableStateFlow<Pair<ToolCall, String>?>(null)
}

/** Merge optimistic local rows with native history; local rows win until acknowledged. */
fun mergeAgentConversations(local: Collection<Conversation>, native: Collection<Conversation>): List<Conversation> {
    val seen = HashSet<String>()
    return ArrayList<Conversation>(local.size + native.size).apply {
        for (row in local) if (seen.add(row.id)) add(row)
        for (row in native) if (seen.add(row.id)) add(row)
        sortByDescending { it.updatedAt }
    }
}

/** Replace matching display rows without reordering the catalog or copying it for unchanged metadata. */
fun List<Conversation>.withUpdatedConversation(id: String, transform: (Conversation) -> Conversation): List<Conversation> {
    var result: MutableList<Conversation>? = null
    forEachIndexed { index, row ->
        if (row.id == id) {
            val next = transform(row)
            if (next != row) {
                val changed = result ?: toMutableList().also { result = it }
                changed[index] = next
            }
        }
    }
    return result ?: this
}

/** The transform may be retried by StateFlow; keep it free of side effects. */
fun MutableStateFlow<List<Conversation>>.updateConversationRow(id: String, transform: (Conversation) -> Conversation) {
    update { it.withUpdatedConversation(id, transform) }
}

fun MutableStateFlow<Conversation?>.updateFocusedConversation(id: String, transform: (Conversation) -> Conversation) {
    update { current -> if (current?.id == id) transform(current) else current }
}
