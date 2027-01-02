package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.domain.model.MessageRole
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
    val pageState = rememberSaveableStateHolder()
    val onShowList: () -> Unit = { childId = null }
    val selectedEntry = childId?.let { id -> inventory?.children?.firstOrNull { it.id == id } }
    DsBottomSheet(onDismiss = onDismiss) {
        BackHandler(enabled = childId != null, onBack = onShowList)
        DsSheetHeader(
            title = if (childId == null) stringResource(R.string.codex_native_children_title)
                else selectedEntry?.title ?: stringResource(R.string.codex_native_child_session),
            subtitle = if (childId != null) history?.let { nativeChildStatusLabel(it.status) } else null,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
            leading = if (childId != null) {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Back,
                        label = stringResource(R.string.codex_native_children_back_to_list),
                        onClick = onShowList,
                    )
                }
            } else null,

        )
        DsMorphingContent(
            targetState = childId,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to == null) -1 else 1 },
            contentKey = { id -> id?.let { "child:$it" } ?: "list" },
            label = "codex_native_children_route",
        ) { shown ->
            pageState.SaveableStateProvider(shown?.let { "child:$it" } ?: "list") {
                DsSheetScrollColumn(
                    modifier = Modifier.dsSheetHeightCap(0.76f),
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.lg,
                        vertical = AgclioDesign.spacing.md,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    if (shown == childId) {
                        failure?.let {
                            DsHintBanner(
                                text = it,
                                tone = DsStatusTone.DANGER,
                                actionLabel = stringResource(R.string.chat_screen_retry),
                                onAction = { revision++ },
                            )
                        }
                    }
                    if (shown == null) {
                        inventory?.let { data ->
                            if (data.truncated) DsHintBanner(
                                text = stringResource(R.string.codex_native_children_truncated),
                                tone = DsStatusTone.WARNING,
                            )
                            if (!loading && data.children.isEmpty()) DsEmptyState(
                                icon = DsRoundedIcons.History,
                                title = stringResource(R.string.codex_native_children_empty),
                                kind = DsEmptyStateKind.INLINE,
                            )
                            if (data.children.isNotEmpty()) {
                                DsSheetCardGroup(count = data.children.size, dividerStartIndent = 54.dp) { index ->
                                    val entry = data.children[index]
                                    DsSettingsRow(
                                        title = entry.title,
                                        subtitle = listOfNotNull(
                                            entry.role, entry.model, nativeChildStatusLabel(entry.status),
                                            if (entry.archived) stringResource(R.string.chat_history_drawer_archived_title) else null,
                                        ).joinToString(" · "),
                                        icon = DsRoundedIcons.Hub,
                                        showChevron = true,
                                        onClick = { if (childId == null) childId = entry.id },
                                    )
                                }
                            }
                        }
                    } else {
                        SelectionContainer {
                            Text(shown, style = AgclioDesign.typography.rowSubtitle)
                        }
                        // An outgoing animated page must never show another native child's history.
                        if (shown == childId) history?.let { data ->
                            if (data.truncated) DsHintBanner(
                                text = stringResource(R.string.codex_native_child_history_truncated),
                                tone = DsStatusTone.WARNING,
                            )
                            if (!loading && data.messages.isEmpty()) DsEmptyState(
                                icon = DsRoundedIcons.History,
                                title = stringResource(R.string.codex_native_child_history_empty),
                                kind = DsEmptyStateKind.INLINE,
                            )
                            data.messages.forEachIndexed { index, message ->
                                if (index > 0) DsHairlineDivider()
                                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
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
                    DsSectionFooter(text = stringResource(R.string.codex_native_children_readonly))
                }
            }
        }
    }
}
