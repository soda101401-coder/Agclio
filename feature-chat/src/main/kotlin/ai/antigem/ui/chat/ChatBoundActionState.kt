package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Values that identify the editable chat, not titles or per-message updates. */
internal data class ChatActionConversation(
    val id: String,
    val sessionId: String,
    val agent: AgentKind,
    val acpProvider: String?,
    val paseo: Boolean,
    val cloudProjectId: String?,
    val workspaceUri: String,
    val workingDirectory: String?,
    val readOnly: Boolean,
) {
    companion object {
        fun from(conversation: Conversation) = with(conversation) {
            ChatActionConversation(id, sessionId, agent, acpProvider, paseo, cloudProjectId,
                workspaceUri, workingDirectory, readOnly)
        }
    }
}

internal data class ChatActionTarget(
    val chat: ChatActionConversation?,
    val destination: SendOriginSnapshot,
    val gitRuntime: GitRuntime? = null,
) {
    data class GitRuntime(val id: String, val executorRevision: Long, val path: String)
}

internal sealed class ChatBoundAction(val target: ChatActionTarget) {
    class CloudCommand(target: ChatActionTarget) : ChatBoundAction(target)
    class GitWorkbench(target: ChatActionTarget, val openWorktrees: Boolean) : ChatBoundAction(target)
}

/** Token identity also rejects late callbacks from a closed and reopened dialog for the same target. */
internal class ChatBoundActionSlot {
    private val active = MutableStateFlow<ChatBoundAction?>(null)
    val state = active.asStateFlow()

    fun open(action: ChatBoundAction) {
        active.value = action
    }

    fun close(action: ChatBoundAction) {
        active.compareAndSet(action, null)
    }

    fun isCurrent(action: ChatBoundAction, current: ChatActionTarget?): Boolean =
        active.value === action && action.target == current
}
