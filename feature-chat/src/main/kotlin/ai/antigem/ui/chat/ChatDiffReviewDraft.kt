package ai.antigem.ui.chat

import ai.antigem.data.daemon.DiffReviewDrafts
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue

@Composable
internal fun ReceiveDiffReviewDraft(
    viewModel: ChatViewModel,
    conversationId: String?,
    readOnly: Boolean,
    state: ChatDraftState
) {
    val context = LocalContext.current
    val revision = DiffReviewDrafts.changes.collectAsStateWithLifecycle().value
    LaunchedEffect(conversationId, readOnly, revision, state.activeConversationKey, state.inputState) {
        if (conversationId != null && state.activeConversationKey == conversationId && !readOnly) {
            DiffReviewDrafts.consume(context, conversationId) { text ->
                val current = state.inputState.text.toString()
                val combined = listOf(current.trimEnd(), text).filter { it.isNotBlank() }.joinToString("\n\n")
                state.inputState.setTextAndPlaceCursorAtEnd(combined)
                viewModel.setDraft(conversationId, TextFieldValue(combined, state.inputState.selection))
            }
        }
    }
}
