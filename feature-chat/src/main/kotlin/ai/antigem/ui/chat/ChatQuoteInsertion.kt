package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatComposerSwipeQuote
import ai.antigem.ui.components.ChatToastType
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

internal data class ChatQuoteInsertion(
    val preview: ChatComposerSwipeQuote?,
    val insert: (String, Boolean) -> Unit,
    val update: (ChatComposerSwipeQuote) -> Unit = {},
)

@Composable
internal fun rememberChatQuoteInsertion(
    draft: ChatDraftState,
    conversationId: String?,
    readOnly: Boolean,
): ChatQuoteInsertion {
    val context = LocalContext.current
    val conversationKey = conversationId ?: "new"
    var preview by remember(conversationKey) { mutableStateOf<ChatComposerSwipeQuote?>(null) }
    val latestDraft by rememberUpdatedState(draft)
    val latestKey by rememberUpdatedState(conversationKey)
    val latestReadOnly by rememberUpdatedState(readOnly)
    return ChatQuoteInsertion(
        preview = preview,
        insert = insert@{ quoted, fromSwipe ->
        val target = latestDraft
        if (quoted.isBlank() || latestReadOnly || latestKey != conversationKey ||
            target.activeConversationKey != conversationKey) return@insert
        val limit = 12000
        val excerpt = quoted.take(limit) + if (quoted.length > limit) {
            "\n" + context.getString(R.string.agclio_gesture_quote_truncated)
        } else ""
        val prefix = target.inputState.text.toString().trimEnd()
        val insertion = (if (prefix.isEmpty()) "" else "\n\n") +
            excerpt.lines().joinToString("\n") { "> $it" } + "\n\n"
        target.inputState.setTextAndPlaceCursorAtEnd(prefix + insertion)
        preview = if (fromSwipe) ChatComposerSwipeQuote(prefix.length, insertion, excerpt) else null
        if (!fromSwipe) AppToastHelper.showToast(
            context.getString(R.string.agclio_gesture_quote_added), ChatToastType.SUCCESS
        )
        },
        update = { updated ->
            if (latestKey == conversationKey && latestDraft.activeConversationKey == conversationKey) {
                preview = updated
            }
        },
    )
}
