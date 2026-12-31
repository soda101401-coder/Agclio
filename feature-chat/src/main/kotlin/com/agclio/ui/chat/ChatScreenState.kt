package com.agclio.ui.chat


import com.agclio.domain.model.ChatMessage
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*

// Ignore unavailable history entries while preserving the empty-history loading fallback.
internal fun conversationBackTargetIndex(
    stack: List<String>,
    conversations: List<com.agclio.domain.model.Conversation>,
): Int = if (conversations.isEmpty()) {
    stack.lastIndex
} else {
    stack.indexOfLast { id -> conversations.any { it.id.equals(id, ignoreCase = true) } }
}

internal fun popConversationBackStack(
    stack: MutableList<String>,
    conversations: List<com.agclio.domain.model.Conversation>,
): String? {
    val index = conversationBackTargetIndex(stack, conversations)
    val target = stack.getOrNull(index)
    while (stack.size > index.coerceAtLeast(0)) stack.removeAt(stack.lastIndex)
    return target
}

internal fun saveVisibleConversationScroll(
    id: String?,
    hasFeedItems: Boolean,
    listState: LazyListState,
    isAtBottom: Boolean,
) {
    if (id.isNullOrBlank() || !hasFeedItems) return
    val first = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == listState.firstVisibleItemIndex }
    ConversationScrollCache.save(id, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, isAtBottom, first?.key as? String)
}

enum class MessageActionType { EDIT, RETRY }
data class PendingMessageAction(val type: MessageActionType, val message: ChatMessage)

/** A `/command` being typed (no space after it yet): where its `/` is, the text after it, and whether only blanks precede it. */
internal data class SlashTrigger(val index: Int, val query: String, val nothingBefore: Boolean)

internal fun findSlashTrigger(text: CharSequence): SlashTrigger? {
    val index = text.lastIndexOf('/')
    val isCommand = index == 0 || (index > 0 && text[index - 1].isWhitespace())
    return if (isCommand && !text.subSequence(index, text.length).contains(' ')) {
        SlashTrigger(index, text.subSequence(index + 1, text.length).toString(), text.subSequence(0, index).isBlank())
    } else null
}

/** An `@file` mention being typed (no space after it yet): where its `@` is and the text after it. */
internal data class MentionTrigger(val index: Int, val query: String)
