package ai.antigem.ui.drawer

import ai.antigem.core.resources.R
import ai.antigem.ui.components.DrawerEngineWarmingUpView
import ai.antigem.ui.components.SidebarChatListSkeleton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

@Composable
internal fun ChatHistoryDrawerStatusView(
    state: String,
    searchQuery: String,
    showArchived: Boolean,
    errorMessage: String? = null,
    onRetry: (() -> Unit)? = null
) {
    DsMorphingContent(
        targetState = Triple(state, showArchived, searchQuery.isNotBlank()),
        modifier = Modifier.fillMaxWidth(),
        label = "drawer_status_view"
    ) { (targetState, targetArchived, hasQuery) ->
        when (targetState) {
            "engine_warming" -> {
                DrawerEngineWarmingUpView()
            }

            "loading" -> {
                SidebarChatListSkeleton()
            }

            "error" -> {
                DsEmptyState(
                    icon = DsRoundedIcons.Warning,
                    title = errorMessage.orEmpty().ifBlank { stringResource(R.string.chat_history_drawer_no_recent_chats) },
                    actionLabel = if (onRetry != null) stringResource(R.string.agclio_connection_retry) else null,
                    onAction = onRetry
                )
            }

            "empty" -> {
                DsEmptyState(
                    icon = if (targetArchived && !hasQuery) DsRoundedIcons.Archive else DsIconKind.Chat.vector,
                    title = if (hasQuery && targetArchived) stringResource(R.string.chat_search_no_archived_result, searchQuery.toString())
                        else if (hasQuery) stringResource(R.string.chat_history_drawer_no_chats_found_matching, "", searchQuery.toString())
                        else if (targetArchived) stringResource(R.string.chat_history_drawer_no_archived_chats_archive_a_chat_from)
                        else stringResource(R.string.chat_history_drawer_no_recent_chats)
                )
            }
            else -> Unit
        }
    }
}
