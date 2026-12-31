package com.agclio.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import com.agclio.core.resources.R
import com.agclio.data.history.UnifiedConversationStore
import com.agclio.data.session.SessionKey
import com.agclio.domain.model.Conversation
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.MarkdownBlock
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal data class HistoryMessageTarget(
    val key: SessionKey,
    val messageId: String,
    val scope: String,
    val origin: SessionKey?,
)

/** Prefer the actual user/plain assistant row, not its hidden thought/tool item.
 * Feed order is the existing LazyColumn order; no fabricated tail index. */
internal fun historyMessageFeedIndex(feedItems: List<ChatFeedItem>, messageId: String): Int =
    feedItems.indexOfFirst { item ->
        when (item) {
            is ChatFeedItem.User -> item.message.id == messageId
            is ChatFeedItem.AssistantBlock -> item.messageId == messageId && item.nativeToolKey == null &&
                item.block !is MarkdownBlock.AgentTool && item.block !is MarkdownBlock.AgentThought &&
                item.block !is MarkdownBlock.AgentError && item.block !is MarkdownBlock.MemoryChip
            is ChatFeedItem.Structured -> item.messageId == messageId && item.block is com.agclio.domain.model.StructuredBlock.Text
            else -> false
        }
    }

private data class AnchorViewport(
    val key: SessionKey?,
    val feed: List<ChatFeedItem>,
    val listState: LazyListState,
    val visible: Boolean,
    val hostScope: String?,
)

@Composable
internal fun HistoryMessageAnchorEffect(
    viewModel: ChatViewModel,
    target: HistoryMessageTarget?,
    currentConversation: Conversation?,
    listState: LazyListState,
    feedItems: List<ChatFeedItem>,
    pauseFollowTail: () -> Unit,
    visible: Boolean,
    onConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val latestViewport by rememberUpdatedState(AnchorViewport(
        viewModel.chatSessionKeyFor(currentConversation), feedItems, listState, visible,
        currentConversation?.let { viewModel.backendRegistry.rustBackendFor(it)?.currentRunHost()?.scope },
    ))
    val latestPause by rememberUpdatedState(pauseFollowTail)
    val latestConsumed by rememberUpdatedState(onConsumed)
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        // The normal history selection (including cold state) owns opening.
        // Wait only for this explicit selection and require its native snapshot
        // and real message row before positioning; cancel on a different owner.
        var abandoned = false
        val selected = withTimeoutOrNull(15_000) {
            combine(snapshotFlow { latestViewport }, viewModel.focusedRustSnapshots,
                viewModel.isLoadingConversation) { viewport, native, loading ->
                if (!viewport.visible || UnifiedConversationStore.storageScope() != target.scope ||
                    (viewport.key != target.origin && viewport.key != target.key)) {
                    abandoned = true
                    return@combine viewport to -1
                }
                if (loading || viewport.key != target.key || viewport.hostScope != target.scope || native == null || native.key != target.key ||
                    native.messages.none { it.id == target.messageId }) return@combine null
                val index = historyMessageFeedIndex(viewport.feed, target.messageId)
                (viewport to index).takeIf { index >= 0 }
            }.first { it != null }
        }
        if (!abandoned && latestViewport.key == target.key && latestViewport.hostScope == target.scope && UnifiedConversationStore.storageScope() == target.scope) {
            if (selected != null && selected.second >= 0 && latestViewport.listState === selected.first.listState) {
                latestPause()
                // Revalidate this exact feed after asynchronous loading. The
                // usual chat scroll machinery remains active for all other opens.
                val index = historyMessageFeedIndex(latestViewport.feed, target.messageId)
                if (index >= 0) latestViewport.listState.requestScrollToItem(index)
            } else if (selected == null) {
                AppToastHelper.showToast(context.getString(R.string.chat_history_body_search_anchor_unavailable), ChatToastType.INFO)
            }
        }
        latestConsumed()
    }
}
