package ai.antigem.ui.components

import androidx.compose.runtime.mutableStateMapOf
import ai.antigem.domain.model.ToolCall

/** One observable expansion store per content type; retain values during list recycling. */
internal class ConversationExpansionState {
    private var chatId: String? = null
    private val expanded = mutableStateMapOf<String, Boolean>()

    fun setChat(id: String?) {
        if (id != chatId) {
            chatId = id
            expanded.clear()
        }
    }

    // Tool calls can identify their trajectory before the screen sends its focus event.
    // Keep the previous rule: an unbound store is not implicitly bound by a tool call.
    fun checkTrajectory(id: String?) {
        if (!id.isNullOrBlank() && chatId != null) setChat(id)
    }

    fun isExpanded(key: String, default: Boolean = false): Boolean = expanded[key] ?: default

    fun setExpanded(key: String, value: Boolean) {
        expanded[key] = value
    }

    fun toggle(key: String, default: Boolean = false): Boolean =
        (!isExpanded(key, default)).also { setExpanded(key, it) }

    fun clear() {
        chatId = null
        expanded.clear()
    }
}

/** Tool-call expansion survives scrolling and resets on conversation changes. */
object ToolCallExpansionCache {
    private val state = ConversationExpansionState()

    fun setChat(chatId: String?) = state.setChat(chatId)

    fun isExpanded(toolCall: ToolCall, default: Boolean = false, scope: String = ""): Boolean {
        state.checkTrajectory(toolCall.trajectoryId)
        return state.isExpanded(scopedKey(toolCall, scope), default)
    }

    fun setExpanded(toolCall: ToolCall, expanded: Boolean, scope: String = "") {
        state.checkTrajectory(toolCall.trajectoryId)
        state.setExpanded(scopedKey(toolCall, scope), expanded)
    }

    fun toggle(toolCall: ToolCall, default: Boolean = false): Boolean {
        state.checkTrajectory(toolCall.trajectoryId)
        return state.toggle(getKey(toolCall), default)
    }

    private fun scopedKey(toolCall: ToolCall, scope: String): String =
        if (scope.isEmpty()) getKey(toolCall) else "$scope:${getKey(toolCall)}"

    fun getKey(toolCall: ToolCall): String =
        if (toolCall.stepIndex != null) "step_${toolCall.stepIndex}" else "id_${toolCall.id}"

    fun clear() = state.clear()
}

/** Independent code-block expansion state using the same conversation lifecycle. */
object CodeBlockExpansionCache {
    private val state = ConversationExpansionState()

    fun setChat(chatId: String?) = state.setChat(chatId)

    fun isExpanded(key: String, default: Boolean = false): Boolean = state.isExpanded(key, default)

    fun setExpanded(key: String, expanded: Boolean) = state.setExpanded(key, expanded)

    fun toggle(key: String, default: Boolean = false): Boolean = state.toggle(key, default)

    fun clear() = state.clear()
}
