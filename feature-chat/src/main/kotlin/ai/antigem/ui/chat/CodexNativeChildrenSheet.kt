package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.domain.model.MessageRole
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect

@Composable
private fun nativeChildStatusLabel(status: String): String = when (status) {
    "active" -> stringResource(R.string.agclio_execution_state_running)
    "waitingOnApproval" -> stringResource(R.string.agclio_execution_state_waiting_approval)
    "waitingOnUserInput" -> stringResource(R.string.agclio_execution_state_waiting_input)
    "completed" -> stringResource(R.string.agclio_execution_state_success)
    "failed", "systemError" -> stringResource(R.string.agclio_execution_state_failed)
    "interrupted" -> stringResource(R.string.agclio_chat_run_phase_interrupted)
    "idle" -> stringResource(R.string.agclio_chat_run_phase_idle)
    "notLoaded" -> stringResource(R.string.codex_native_child_not_loaded)
    "unknown" -> stringResource(R.string.agclio_execution_state_unknown)
    else -> status
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CodexNativeChildrenSheet(
    parentId: String,
    revisionFlow: kotlinx.coroutines.flow.Flow<Long>,
    onListChildren: suspend (String) -> Result<CodexSessionFacade.NativeChildInventory>,
    onReadChildHistory: suspend (String, String) -> Result<CodexSessionFacade.NativeChildHistory>,
    initialChildId: String? = null,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    var childId by remember(parentId, initialChildId) { mutableStateOf(initialChildId) }
    var revision by remember(parentId) { mutableIntStateOf(0) }
    var inventory by remember(parentId) { mutableStateOf<CodexSessionFacade.NativeChildInventory?>(null) }
    var history by remember(parentId, childId) { mutableStateOf<CodexSessionFacade.NativeChildHistory?>(null) }
    var loading by remember(parentId, childId) { mutableStateOf(true) }
    var failure by remember(parentId, childId) { mutableStateOf<String?>(null) }
    LaunchedEffect(parentId, childId, revision) {
        val selected = childId
        // Coalesce events while a read is in flight. The panel owns this collection;
        // no background polling or extra child thread subscription when closed.
        revisionFlow.collect {
            loading = true
            failure = null
            try {
                if (selected == null) onListChildren(parentId).onSuccess { inventory = it }
                    .onFailure { failure = it.message ?: resources.getString(R.string.codex_native_children_read_failed) }
                else onReadChildHistory(parentId, selected).onSuccess { history = it }
                    .onFailure { failure = it.message ?: resources.getString(R.string.codex_native_child_history_read_failed) }
            } finally { loading = false }
            delay(1_000)
        }
    }
    val retryLabel = stringResource(R.string.chat_screen_retry)
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.codex_native_children_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.codex_native_children_readonly), style = AgclioDesign.typography.rowSubtitle)
            if (childId == null && failure != null) {
                DsButton(
                    text = retryLabel,
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.Refresh,
                    enabled = !loading,
                    loading = loading,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { revision++ },
                )
                failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            }
            inventory?.let { data ->
                if (data.truncated) DsHintBanner(text = stringResource(R.string.codex_native_children_truncated), tone = DsStatusTone.WARNING)
                if (!loading && data.children.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.codex_native_children_empty), kind = DsEmptyStateKind.INLINE)
                data.children.forEach { entry ->
                    DsCompactRow(
                        title = entry.title,
                        subtitle = listOfNotNull(entry.role, entry.model, nativeChildStatusLabel(entry.status), if (entry.archived) stringResource(R.string.chat_history_drawer_archived_title) else null).joinToString(" · "),
                        leading = { androidx.compose.material3.Icon(DsRoundedIcons.Hub, null) },
                        trailing = { androidx.compose.material3.Icon(DsRoundedIcons.Right, null) },
                        onClick = { childId = entry.id },
                    )
                }
            }
        }
    }
    childId?.let { selected ->
        DsBottomSheet(onDismiss = { childId = null }, skipPartiallyExpanded = true) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    inventory?.children?.firstOrNull { it.id == selected }?.title
                        ?: stringResource(R.string.codex_native_child_session),
                    style = MaterialTheme.typography.titleLarge,
                )
                SelectionContainer { Text(selected, style = AgclioDesign.typography.rowSubtitle) }
                history?.let { observed ->
                    Text(nativeChildStatusLabel(observed.status), style = AgclioDesign.typography.rowSubtitle)
                }
                Text(stringResource(R.string.codex_native_children_readonly), style = AgclioDesign.typography.rowSubtitle)
                val backToListLabel = stringResource(R.string.codex_native_children_back_to_list)
                val topActions = buildList {
                    add(DsAction(backToListLabel, { childId = null }, DsButtonKind.SECONDARY, leadingIcon = DsRoundedIcons.Back))
                    if (failure != null) add(DsAction(retryLabel, { revision++ }, DsButtonKind.SECONDARY, enabled = !loading, loading = loading, leadingIcon = DsRoundedIcons.Refresh))
                }
                if (topActions.size == 2) {
                    DsJoinedActionPair(topActions[0], topActions[1], modifier = Modifier.fillMaxWidth())
                } else {
                    val action = topActions[0]
                    DsButton(
                        text = action.label,
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = action.leadingIcon,
                        enabled = action.enabled,
                        loading = action.loading,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = action.onClick,
                    )
                }
                failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                history?.let { data ->
                    if (data.truncated) DsHintBanner(text = stringResource(R.string.codex_native_child_history_truncated), tone = DsStatusTone.WARNING)
                    if (!loading && data.messages.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.codex_native_child_history_empty), kind = DsEmptyStateKind.INLINE)
                    data.messages.forEach { message ->
                        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (message.role == MessageRole.USER) stringResource(R.string.codex_native_child_task) else "Codex",
                                    style = AgclioDesign.typography.rowTitle,
                                )
                                SelectionContainer {
                                    Text(message.content, style = MaterialTheme.typography.bodyMedium)
                                }
                                message.toolCalls.forEach { call ->
                                    Text(call.name + " · " + call.status, style = AgclioDesign.typography.rowSubtitle)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
