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
import com.agclio.data.session.SessionSnapshot
import com.agclio.domain.model.Conversation
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.MarkdownBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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

/** The initial settled window deliberately omits older messages. Only an
 * explicit matching-message selection may ask the existing owner to hydrate
 * omitted history, once. A complete snapshot without the ID is not a reason
 * to fetch again or to position a different message. */
internal fun historyMessageNeedsRestore(
    target: HistoryMessageTarget,
    snapshot: SessionSnapshot?,
    focusedKey: SessionKey?,
    hostScope: String?,
    loading: Boolean,
    alreadyRequested: Boolean,
): Boolean = !alreadyRequested && !loading && focusedKey == target.key && hostScope == target.scope &&
    snapshot?.key == target.key && snapshot.historyWindow != null &&
    snapshot.messages.none { it.id == target.messageId }

/** The origin is allowed only while the explicit history navigation is
 * still selecting its destination. Returning to it after selection is a
 * different user navigation, and must cancel the pending restore. */
internal fun historyMessageSelectionAbandoned(
    target: HistoryMessageTarget,
    focusedKey: SessionKey?,
    hostScope: String?,
    storageScope: String,
    visible: Boolean,
    reachedTarget: Boolean,
): Boolean = !visible || storageScope != target.scope ||
    (focusedKey != target.origin && focusedKey != target.key) ||
    (focusedKey == target.key && hostScope != null && hostScope != target.scope) ||
    (reachedTarget && (focusedKey != target.key || hostScope != target.scope))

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
        var restoreRequested = false
        var reachedTarget = false
        val selected = withTimeoutOrNull(15_000) {
            var restoreJob: Job? = null
            try {
                combine(snapshotFlow { latestViewport }, viewModel.focusedRustSnapshots,
                    viewModel.isLoadingConversation) { viewport, native, loading ->
                    if (historyMessageSelectionAbandoned(target, viewport.key, viewport.hostScope,
                            UnifiedConversationStore.storageScope(), viewport.visible, reachedTarget)) {
                        abandoned = true
                        return@combine viewport to -1
                    }
                    reachedTarget = reachedTarget || (viewport.key == target.key && viewport.hostScope == target.scope)
                    if (historyMessageNeedsRestore(target, native, viewport.key, viewport.hostScope, loading, restoreRequested)) {
                        // Reuse the existing full-history fallback (also used by
                        // saved non-tail scroll positions and send). Do not page
                        // through every preceding window or start a CLI again.
                        restoreRequested = true
                        val backend = viewModel.backendRegistry.rustBackend(target.key.provider)
                        if (backend.currentRunHost().scope == target.scope &&
                            UnifiedConversationStore.storageScope() == target.scope) {
                            // Keep the viewport/owner collector active during the
                            // cancellable read; navigation immediately abandons it.
                            restoreJob = launch {
                                try {
                                    backend.restoreCurrentHistory(target.key.conversationId)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    // No receipt: the existing unavailable result
                                    // is shown unless the real message arrives.
                                }
                            }
                        }
                        return@combine null
                    }
                    if (loading || viewport.key != target.key || viewport.hostScope != target.scope || native == null || native.key != target.key ||
                        native.messages.none { it.id == target.messageId }) return@combine null
                    val index = historyMessageFeedIndex(viewport.feed, target.messageId)
                    (viewport to index).takeIf { index >= 0 }
                }.first { it != null }
            } finally {
                restoreJob?.cancel()
            }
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
