package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.agent.acp.AgyNativeChildSnapshot
import ai.antigem.data.agent.acp.AcpNativeChildEntry
import ai.antigem.data.agent.acp.AcpNativeChildSession
import ai.antigem.data.agent.acp.AcpSessionMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.ui.components.SubagentActivityCard
import ai.antigem.ui.components.ThinkingAccordion
import ai.antigem.ui.components.PlanProgressCard
import ai.antigem.ui.components.FileDiffCard
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsSpacedColumn

@Composable
internal fun AgyNativeChildHistorySheet(viewModel: ChatViewModel, conversationId: String,
    initialLiveChildId: String? = null, onOpenTasksTerminal: (() -> Unit)? = null, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val sessions by viewModel.acpSessions.collectAsStateWithLifecycle()
    val session = sessions[conversationId]
    val isAgy = session?.transcript?.provider?.id == "agy" && !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
    val liveChildren = session?.nativeChildren.orEmpty()
    var liveChildId by remember(conversationId, initialLiveChildId) { mutableStateOf(initialLiveChildId) }
    var childId by remember(conversationId) { mutableStateOf<String?>(null) }
    var refresh by remember(conversationId) { mutableIntStateOf(0) }
    // Keep list geometry while the detail is open and while revalidating after Back.
    val listScroll = key(conversationId) { rememberScrollState() }
    val expandedTasks = remember(conversationId) { mutableStateMapOf<Pair<String, String>, Boolean>() }
    val expandedRows = remember(conversationId) { mutableStateMapOf<Pair<String?, String>, Boolean>() }
    var listSnapshot by remember(conversationId, isAgy) { mutableStateOf<AgyNativeChildSnapshot?>(null) }
    var detailSnapshot by remember(conversationId, childId, isAgy) { mutableStateOf<AgyNativeChildSnapshot?>(null) }
    var loading by remember(conversationId, childId) { mutableStateOf(true) }
    var failure by remember(conversationId, childId) { mutableStateOf<String?>(null) }
    var taskSnapshot by remember(conversationId) { mutableStateOf<ai.antigem.data.agent.acp.AgyNativeTaskSnapshot?>(null) }
    var taskFailure by remember(conversationId) { mutableStateOf<String?>(null) }
    var taskRefresh by remember(conversationId) { mutableIntStateOf(0) }
    var taskLoading by remember(conversationId) { mutableStateOf(false) }
    LaunchedEffect(conversationId, isAgy, session?.connected, taskRefresh) {
        taskSnapshot = null
        taskFailure = null
        if (!isAgy || session?.connected != true) return@LaunchedEffect
        taskLoading = true
        try { taskSnapshot = viewModel.inspectAgyNativeTasks(conversationId) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { taskFailure = failure.message ?: resources.getString(R.string.agclio_agy_native_history_task_unreadable) }
        finally { taskLoading = false }
    }
    LaunchedEffect(conversationId, isAgy, childId, refresh, liveChildId) {
        if (!isAgy || liveChildId != null) {
            loading = false
            return@LaunchedEffect
        }
        val selectedId = childId
        loading = true
        failure = null
        try {
            val result = viewModel.inspectAgyNativeChildren(conversationId, selectedId)
            if (selectedId == null) listSnapshot = result else detailSnapshot = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (selectedId == null) listSnapshot = null else detailSnapshot = null
            failure = error.message ?: resources.getString(R.string.agclio_agy_native_history_child_read_failed)
        } finally {
            loading = false
        }
    }
    val showingDetail = liveChildId != null || childId != null
    val navigateBack: () -> Unit = {
        if (showingDetail) {
            liveChildId = null
            childId = null
        } else onDismiss()
    }
    val background = dsGroupedCanvasColor()
    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = background,
        dismissOnBackPress = !showingDetail
    ) {
        // Only dismiss the window at the root; a detail back must not animate the host away.
        BackHandler(enabled = showingDetail, onBack = navigateBack)
        DsPageFrame(
            containerColor = background,
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = stringResource(if (isAgy) R.string.agy_native_tasks_title else R.string.acp_child_sessions_title),
                    navigationIcon = if (showingDetail) DsRoundedIcons.Back else DsRoundedIcons.Close,
                    navigationDescription = stringResource(if (showingDetail) R.string.thread_history_back else R.string.accounts_ui_close),
                    onNavigateBack = navigateBack
                ) {
                    if (showingDetail) DsTopBarIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss
                    )
                }
            }
        ) {
            DsMorphingContent(
                targetState = liveChildId to childId,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to ->
                    val fromDepth = if (from.first == null && from.second == null) 0 else 1
                    val toDepth = if (to.first == null && to.second == null) 0 else 1
                    when {
                        toDepth > fromDepth -> 1
                        toDepth < fromDepth -> -1
                        from != to -> 1
                        else -> 0
                    }
                },
                contentKey = { (live, local) ->
                    when {
                        live != null -> "live:$live"
                        local != null -> "local:$local"
                        else -> "list"
                    }
                },
                label = "agy_native_child_sheet_view",
            ) { (targetLiveChildId, targetChildId) ->
            val isList = targetLiveChildId == null && targetChildId == null
            val scroll = if (isList) listScroll else rememberScrollState()
            val snapshot = if (isList) listSnapshot else detailSnapshot
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll)
                    .padding(top = LocalPageHeaderHeight.current)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
            if (isAgy && isList) {
                DsSectionHeader(stringResource(R.string.agclio_agy_native_history_native_tasks))
                Text(stringResource(R.string.agclio_agy_native_history_native_tasks_detail), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onOpenTasksTerminal != null) {
                    DsJoinedActionPair(
                        first = DsAction(
                            label = stringResource(R.string.agclio_agy_native_history_refresh_tasks),
                            leadingIcon = DsRoundedIcons.Refresh,
                            enabled = session?.connected == true && !taskLoading,
                            onClick = { taskRefresh++ }
                        ),
                        second = DsAction(
                            label = stringResource(R.string.agclio_agy_native_history_tasks_terminal),
                            onClick = onOpenTasksTerminal
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsButton(
                        text = stringResource(R.string.agclio_agy_native_history_refresh_tasks),
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Refresh,
                        enabled = session?.connected == true && !taskLoading,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { taskRefresh++ }
                    )
                }
                if (taskLoading) DsLoadingRow(label = stringResource(R.string.agclio_agy_native_history_task_loading))
                taskFailure?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
                taskSnapshot?.takeIf { it.truncated }?.let {
                    Text(stringResource(R.string.agclio_agy_native_history_task_limit), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val tasks = ai.antigem.data.agent.acp.mergeAgyNativeTaskHooks(taskSnapshot?.tasks.orEmpty(), session?.nativeHookEvents.orEmpty())
                if (tasks.isEmpty() && !taskLoading && taskFailure == null) {
                    if (taskSnapshot != null) DsEmptyState(icon = DsRoundedIcons.History,
                        title = stringResource(R.string.agclio_agy_native_history_task_no_confirmed), subtitle = stringResource(R.string.agclio_agy_native_history_task_count_unknown), kind = DsEmptyStateKind.INLINE)
                    else DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_task_not_read), subtitle = stringResource(R.string.agclio_agy_native_history_task_refresh_hint), kind = DsEmptyStateKind.INLINE)
                }
                for (task in tasks) key(task.sessionId, task.taskId) {
                    val taskKey = task.sessionId to task.taskId
                    val expanded = expandedTasks[taskKey] ?: false
                    ai.antigem.ui.components.AgentExecutionGroup(
                        title = stringResource(R.string.agclio_agy_native_history_task_step, task.stepIdx), expanded = expanded, onToggle = { expandedTasks[taskKey] = !expanded },
                        summary = nativeTaskStatusLabel(task.status) + if (session?.connected != true) stringResource(R.string.agclio_agy_native_history_historical_link) else "", compact = true,
                        headerContentColor = if (task.status == "原生命令失败") MaterialTheme.colorScheme.error else null,
                        leading = { androidx.compose.material3.Icon(DsRoundedIcons.History, null) }
                    ) {
                        if (session?.connected != true) Text(stringResource(R.string.agclio_agy_native_history_task_disconnected),
                            style = AgclioDesign.typography.rowSubtitle)
                        SelectionContainer {
                            Text(listOfNotNull(stringResource(R.string.agclio_agy_native_history_task_id, task.taskId), "step ${task.stepIdx}",
                                task.toolId?.let { stringResource(R.string.agclio_agy_native_history_tool_id, it) }, task.action?.let { stringResource(R.string.agclio_agy_native_history_task_action, it) },
                                task.observedAtMs?.let { stringResource(R.string.agclio_agy_native_history_task_time, java.time.Instant.ofEpochMilli(it)) })
                                .joinToString("\n"), style = AgclioDesign.typography.rowSubtitle)
                        }
                        task.diagnostic?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
            if (targetLiveChildId != null) {
                val child = liveChildren.firstOrNull { it.sessionId == targetLiveChildId }
                if (child == null) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_child_missing), kind = DsEmptyStateKind.INLINE)
                else AcpLiveChildDetails(child, liveChildren, onOpenChild = { liveChildId = it }) {
                    viewModel.cancelAcpNativeChild(conversationId, child.sessionId)
                }
                return@Column
            }
            if (targetChildId == null && (liveChildren.isNotEmpty() || session?.nativeSessionMessages?.isNotEmpty() == true)) {
                Text(stringResource(R.string.agclio_agy_native_history_acp_session), style = AgclioDesign.typography.rowTitle)
                for (child in liveChildren) {
                    SubagentActivityCard(child.toActivity(), onOpenChild = { liveChildId = it })
                }
                session?.nativeSessionMessages.orEmpty().forEach { message ->
                    AcpDirectedMessageCard(message, liveChildren, onOpenChild = { liveChildId = it })
                }
                if (isAgy) Text(stringResource(R.string.agclio_agy_native_history_local_records), style = AgclioDesign.typography.rowTitle)
            }
            if (!isAgy) {
                if (liveChildren.isEmpty() && session?.nativeSessionMessages.isNullOrEmpty()) {
                    DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_no_children), kind = DsEmptyStateKind.INLINE)
                }
                return@Column
            }
            Text(stringResource(R.string.agclio_agy_native_history_local_readonly), style = AgclioDesign.typography.rowSubtitle)
            DsButton(
                text = stringResource(R.string.agent_sheet_ui_refresh),
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Refresh,
                enabled = !loading,
                modifier = Modifier.fillMaxWidth(),
                onClick = { refresh++ }
            )
            if (loading && snapshot == null) DsLoadingRow(label = stringResource(R.string.agclio_agy_native_history_record_loading))
            failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            snapshot?.let { data ->
                if (data.unverifiedCount > 0) Text(stringResource(R.string.agclio_agy_native_history_unverified_children, data.unverifiedCount), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!loading && data.children.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_no_confirmed_children), kind = DsEmptyStateKind.INLINE)
                for (child in data.children) {
                    val title = child.role.ifBlank { child.typeName.ifBlank { stringResource(R.string.agclio_agy_native_history_child_default) } }
                    val status = when (child.nativeState) {
                        "SUBAGENT_STATE_KILLED" -> stringResource(R.string.agclio_agy_native_history_killed)
                        "SUBAGENT_STATE_ALIVE" -> stringResource(R.string.agclio_agy_native_history_alive_unknown)
                        else -> child.nativeState ?: stringResource(R.string.agclio_agy_native_history_unknown)
                    }
                    val rowKey = targetChildId to child.sessionId
                    val expanded = expandedRows[rowKey] ?: (targetChildId != null)
                    ai.antigem.ui.components.AgentExecutionGroup(
                        title = title, summary = status, expanded = expanded,
                        onToggle = { expandedRows[rowKey] = !expanded }, compact = true,
                        leading = { androidx.compose.material3.Icon(DsRoundedIcons.Hub, null) }
                    ) {
                        SelectionContainer { Text(child.sessionId, style = AgclioDesign.typography.rowSubtitle) }
                        if (child.prompt.isNotBlank()) SelectionContainer { Text(child.prompt, style = MaterialTheme.typography.bodyMedium) }
                        Text("${child.launchTool} · ${child.launchToolId}", style = AgclioDesign.typography.rowSubtitle)
                        if (targetChildId == null) DsButton(text = stringResource(R.string.agclio_agy_native_history_open_history), kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.fillMaxWidth(), onClick = { childId = child.sessionId })
                    }
                }
                if (targetChildId != null) {
                    val history = data.history
                    if (history == null) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_history_missing), kind = DsEmptyStateKind.INLINE)
                    else if (!loading && history.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_history_empty), kind = DsEmptyStateKind.INLINE)
                    if (data.historyTruncated) Text(stringResource(R.string.agclio_agy_native_history_history_limit), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (data.skippedHistoryRecords > 0) Text(stringResource(R.string.agclio_agy_native_history_skipped_history, data.skippedHistoryRecords), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    history.orEmpty().forEach { entry ->
                        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val type = (entry["type"] as? JsonPrimitive)?.content ?: stringResource(R.string.agclio_agy_native_history_native_step)
                                val status = (entry["status"] as? JsonPrimitive)?.content
                                Text(listOfNotNull(type, status).joinToString(" · "), style = AgclioDesign.typography.rowTitle)
                                val fields = listOf("thinking" to stringResource(R.string.agclio_agy_native_history_step_thinking), "content" to stringResource(R.string.agclio_agy_native_history_step_content), "tool_calls" to stringResource(R.string.agclio_agy_native_history_step_tool), "error" to stringResource(R.string.agclio_agy_native_history_step_error))
                                var displayed = false
                                for ((key, label) in fields) {
                                    val value = entry[key]?.takeUnless { it == JsonNull } ?: continue
                                    val text = if (value is JsonPrimitive) value.content else value.toString()
                                    if (text.isBlank()) continue
                                    displayed = true
                                    Text(label, style = AgclioDesign.typography.rowSubtitle)
                                    Text(text, style = MaterialTheme.typography.bodyMedium)
                                }
                                if (!displayed) Text(entry.toString(), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
            }
            }
        }
    }
}

// Render known app projector descriptions without rewriting their stored status or diagnostic values.
@Composable
private fun nativeTaskStatusLabel(status: String): String = when (status) {
    "启动记录 · 当前状态未知" -> stringResource(R.string.agclio_agy_native_history_task_started)
    "原生记录：已取消" -> stringResource(R.string.agclio_agy_native_history_task_cancelled)
    "原生记录：已结束（结果未采集）" -> stringResource(R.string.agclio_agy_native_history_task_finished)
    "原生命令结束" -> stringResource(R.string.agclio_agy_native_history_command_finished)
    "原生命令失败" -> stringResource(R.string.agclio_agy_native_history_command_failed)
    "原生终止操作已返回" -> stringResource(R.string.agclio_agy_native_history_stop_reported)
    "原生任务操作记录 · 当前状态未知" -> stringResource(R.string.agclio_agy_native_history_task_action_unknown)
    else -> status
}

private fun JsonObject.field(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

@Composable
private fun AcpNativeChildSession.stateLabel(): String {
    if (!connected) return stringResource(R.string.agclio_agy_native_history_child_disconnected)
    val state = metadata["state"] as? JsonObject
    return when (state?.field("state")) {
        "running" -> stringResource(R.string.agclio_agy_native_history_child_running)
        "requires_action" -> stringResource(R.string.agclio_agy_native_history_child_wait)
        "idle" -> listOfNotNull(stringResource(R.string.agclio_agy_native_history_child_idle), state?.field("stopReason")).joinToString(" · ")
        else -> stringResource(R.string.agclio_agy_native_history_child_activity_unknown)
    }
}

@Composable
internal fun AcpNativeChildSession.toActivity(): StructuredBlock.SubagentActivity {
    val state = metadata["state"] as? JsonObject
    val status = if (!connected) ExecutionState.UNKNOWN else when (state?.field("state")) {
        "running" -> ExecutionState.RUNNING
        "requires_action" -> ExecutionState.WAITING_INPUT
        "idle" -> when (state?.field("stopReason")) {
            "cancelled" -> ExecutionState.CANCELED
            "error" -> ExecutionState.FAILED
            else -> ExecutionState.UNKNOWN
        }
        else -> ExecutionState.UNKNOWN
    }
    return StructuredBlock.SubagentActivity(id = sessionId, nativeEventId = sessionId,
        childConversationId = sessionId, parentTaskId = parentId, status = status,
        role = metadata.field("title").orEmpty().ifBlank { stringResource(R.string.agclio_agy_native_history_child_default) },
        agentType = stateLabel(), resultSummary = metadata.field("description").orEmpty())
}

@Composable
private fun AcpLiveChildDetails(child: AcpNativeChildSession, children: List<AcpNativeChildSession>,
    onOpenChild: (String) -> Unit, onCancel: suspend () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var sending by remember(child.sessionId) { mutableStateOf(false) }
    var confirmCancel by remember(child.sessionId) { mutableStateOf(false) }
    var selectedHistory by remember(child.sessionId) { mutableStateOf<Int?>(null) }
    SubagentActivityCard(child.toActivity())
    val canCancel = child.connected && (child.metadata["capabilities"] as? JsonObject)?.get("cancel") is JsonObject
    if (canCancel) DsButton(
        text = stringResource(R.string.agclio_agy_native_history_cancel_current_work),
        kind = DsButtonKind.SECONDARY,
        modifier = Modifier.fillMaxWidth(),
        enabled = !sending,
        onClick = { confirmCancel = true }
    )
    if (confirmCancel) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_agy_native_history_cancel_current_work),
            message = stringResource(R.string.agclio_agy_native_history_cancel_current_warning),
            confirmLabel = stringResource(R.string.agclio_agy_native_history_cancel_work),
            dismissLabel = stringResource(R.string.agclio_agy_native_history_back),
            destructive = true,
            confirmEnabled = !sending,
            onDismiss = { confirmCancel = false },
            onConfirm = {
                confirmCancel = false
                scope.launch {
                    sending = true
                    try {
                        onCancel()
                        ai.antigem.ui.components.AppToastHelper.showNotice(
                            message = resources.getString(R.string.agclio_agy_native_history_cancel_sent),
                            type = ai.antigem.ui.components.ChatToastType.INFO
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        ai.antigem.ui.components.AppToastHelper.showNotice(
                            message = failure.message ?: resources.getString(R.string.agclio_agy_native_history_cancel_failed),
                            type = ai.antigem.ui.components.ChatToastType.ERROR,
                            longDuration = true
                        )
                    } finally {
                        sending = false
                    }
                }
            }
        )
    }
    Text(stringResource(R.string.agclio_agy_native_history_child_session, child.sessionId), style = AgclioDesign.typography.rowSubtitle)
    Text(stringResource(R.string.agclio_agy_native_history_parent_session, child.parentId), style = AgclioDesign.typography.rowSubtitle)
    Text(stringResource(R.string.agclio_agy_native_history_work_dir, child.metadata.field("cwd") ?: stringResource(R.string.agclio_agy_native_history_scope_inherited)), style = AgclioDesign.typography.rowSubtitle)
    val dirs = child.metadata["additionalDirectories"] as? JsonArray
    Text(stringResource(R.string.agclio_agy_native_history_additional_dirs, dirs?.let { if (it.isEmpty()) stringResource(R.string.agclio_agy_native_history_scope_none) else it.joinToString("\n") { value -> (value as? JsonPrimitive)?.contentOrNull.orEmpty() } } ?: stringResource(R.string.agclio_agy_native_history_scope_inherited)),
        style = AgclioDesign.typography.rowSubtitle)
    ((child.metadata["state"] as? JsonObject)?.get("error") as? JsonObject)?.let { error ->
        DsHintBanner(text = error.field("message") ?: error.toString(), tone = DsStatusTone.DANGER)
    }
    if (child.currentUpdates.isNotEmpty() || child.historicalUpdates.isNotEmpty()) {
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (child.currentUpdates.isNotEmpty()) {
                    Text(stringResource(R.string.agclio_agy_native_history_current_config), style = AgclioDesign.typography.rowTitle)
                    child.currentUpdates.values.forEach { Text(it.toString(), style = AgclioDesign.typography.rowSubtitle) }
                }
                if (child.historicalUpdates.isNotEmpty()) {
                    Text(stringResource(R.string.agclio_agy_native_history_historical_config), style = AgclioDesign.typography.rowTitle)
                    child.historicalUpdates.values.forEach { Text(it.toString(), style = AgclioDesign.typography.rowSubtitle) }
                }
            }
        }
    }
    if (child.priorTranscripts.isNotEmpty()) {
        Text(stringResource(R.string.agclio_agy_native_history_snapshots), style = AgclioDesign.typography.rowSubtitle)
        for (index in child.priorTranscripts.indices) {
            DsButton(text = if (selectedHistory == index) stringResource(R.string.agclio_agy_native_history_collapse_snapshot, index + 1) else stringResource(R.string.agclio_agy_native_history_show_snapshot, index + 1),
                kind = DsButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth(),
                onClick = { selectedHistory = if (selectedHistory == index) null else index })
        }
        selectedHistory?.let {
            DsButton(text = stringResource(R.string.agclio_agy_native_history_current_connection), kind = DsButtonKind.TEXT,
                modifier = Modifier.fillMaxWidth(), onClick = { selectedHistory = null })
        }
    }
    DsMorphingContent(
        targetState = selectedHistory,
        modifier = Modifier.fillMaxWidth(),
        direction = { from, to ->
            when {
                from == null && to != null -> 1
                from != null && to == null -> -1
                from != null && to != null -> to.compareTo(from)
                else -> 0
            }
        },
        label = "acp_live_child_transcript",
    ) { targetHistory ->
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    val archived = targetHistory?.let { child.priorTranscripts.getOrNull(it) }
    val entries = archived ?: child.entries
    val historical = archived != null || !child.connected
    val state = (child.metadata["state"] as? JsonObject)?.field("state")
    val confirmedActive = !historical && state in setOf("running", "requires_action")
    Text(if (historical) stringResource(R.string.agclio_agy_native_history_historical_not_live) else stringResource(R.string.agclio_agy_native_history_current_from_native),
        style = AgclioDesign.typography.rowTitle)
    if (entries.isEmpty()) DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.agclio_agy_native_history_record_steps_empty), kind = DsEmptyStateKind.INLINE)
    entries.forEach { entry ->
        when (entry) {
            is AcpNativeChildEntry.Directed -> AcpDirectedMessageCard(entry.message, children, onOpenChild)
            is AcpNativeChildEntry.Message -> {
                val message = entry.message
                key(message.id) {
                    val hasOrderedContentBlocks = message.structuredBlocks.any {
                        it is StructuredBlock.Thinking || it is StructuredBlock.Text || it is StructuredBlock.ToolExecution
                    }
                    if (hasOrderedContentBlocks) {
                        message.structuredBlocks.sortedBy { it.sequence }.forEach { block ->
                            key(block.id) {
                                when (block) {
                                    is StructuredBlock.Thinking -> {
                                        block.text.takeIf { it.isNotBlank() }?.let {
                                            ThinkingAccordion(thoughtText = it, durationMs = block.durationMs, isStreaming = false)
                                        }
                                    }
                                    is StructuredBlock.Text -> {
                                        if (block.markdown.isNotBlank()) DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(message.role.name, style = AgclioDesign.typography.rowSubtitle)
                                                SelectionContainer { Text(block.markdown, style = MaterialTheme.typography.bodyMedium) }
                                            }
                                        }
                                    }
                                    is StructuredBlock.ToolExecution -> {
                                        val tool = block.toolCall
                                        var expanded by remember(child.sessionId, targetHistory, message.id, block.id) { mutableStateOf(false) }
                                        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                                            DsSpacedColumn(Modifier.padding(12.dp), verticalSpacing = 4.dp) {
                                                val summary = stringResource(R.string.agclio_agy_native_history_native_report, tool.status, tool.id)
                                                if (tool.command.isBlank() && tool.output.isBlank()) {
                                                    Text(tool.name, style = AgclioDesign.typography.rowTitle)
                                                    Text(summary, style = AgclioDesign.typography.rowSubtitle)
                                                } else {
                                                    DsDisclosureHeader(title = tool.name, summary = summary, expanded = expanded,
                                                        onToggle = { expanded = !expanded })
                                                    DsExpandableContent(expanded = expanded) {
                                                        SelectionContainer {
                                                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                                if (tool.command.isNotBlank()) Text(tool.command, style = MaterialTheme.typography.bodyMedium)
                                                                if (tool.output.isNotBlank()) Text(tool.output, style = MaterialTheme.typography.bodyMedium)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    is StructuredBlock.PlanProgress -> PlanProgressCard(block.copy(
                                        status = if (!block.status.isActive || confirmedActive) block.status else ExecutionState.UNKNOWN))
                                    is StructuredBlock.FileDiff -> FileDiffCard(block.copy(
                                        status = if (!block.status.isActive || confirmedActive) block.status else ExecutionState.UNKNOWN))
                                    is StructuredBlock.SubagentActivity -> {
                                        val linked = children.firstOrNull { it.sessionId == block.childConversationId }
                                        val display = linked?.toActivity() ?: block.copy(status = ExecutionState.UNKNOWN)
                                        SubagentActivityCard(display, onOpenChild = onOpenChild.takeIf { linked != null })
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    } else {
                        message.thoughtText?.takeIf { it.isNotBlank() }?.let {
                            ThinkingAccordion(thoughtText = it, durationMs = null, isStreaming = false)
                        }
                        if (message.content.isNotBlank()) DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(message.role.name, style = AgclioDesign.typography.rowSubtitle)
                                SelectionContainer { Text(message.content, style = MaterialTheme.typography.bodyMedium) }
                            }
                        }
                        for (tool in message.toolCalls) {
                            key(tool.id) {
                                var expanded by remember(child.sessionId, targetHistory, message.id, tool.id) { mutableStateOf(false) }
                                DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                                    DsSpacedColumn(Modifier.padding(12.dp), verticalSpacing = 4.dp) {
                                        val summary = stringResource(R.string.agclio_agy_native_history_native_report, tool.status, tool.id)
                                        if (tool.command.isBlank() && tool.output.isBlank()) {
                                            Text(tool.name, style = AgclioDesign.typography.rowTitle)
                                            Text(summary, style = AgclioDesign.typography.rowSubtitle)
                                        } else {
                                            DsDisclosureHeader(title = tool.name, summary = summary, expanded = expanded,
                                                onToggle = { expanded = !expanded })
                                            DsExpandableContent(expanded = expanded) {
                                                SelectionContainer {
                                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        if (tool.command.isNotBlank()) Text(tool.command, style = MaterialTheme.typography.bodyMedium)
                                                        if (tool.output.isNotBlank()) Text(tool.output, style = MaterialTheme.typography.bodyMedium)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        message.structuredBlocks.forEach { block ->
                            when (block) {
                                is StructuredBlock.PlanProgress -> PlanProgressCard(block.copy(
                                    status = if (!block.status.isActive || confirmedActive) block.status else ExecutionState.UNKNOWN))
                                is StructuredBlock.FileDiff -> FileDiffCard(block.copy(
                                    status = if (!block.status.isActive || confirmedActive) block.status else ExecutionState.UNKNOWN))
                                is StructuredBlock.SubagentActivity -> {
                                    val linked = children.firstOrNull { it.sessionId == block.childConversationId }
                                    val display = linked?.toActivity() ?: block.copy(status = ExecutionState.UNKNOWN)
                                    SubagentActivityCard(display, onOpenChild = onOpenChild.takeIf { linked != null })
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
    }
    }
}

@Composable
private fun AcpDirectedMessageCard(message: AcpSessionMessage, children: List<AcpNativeChildSession>,
    onOpenChild: (String) -> Unit) {
    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.agclio_agy_native_history_directed_message), style = AgclioDesign.typography.rowTitle)
            val sender = message.fields.field("senderSessionId")
            val recipient = message.fields.field("recipientSessionId")
            Text(stringResource(R.string.agclio_agy_native_history_message_direction, sender ?: stringResource(R.string.agclio_agy_native_history_sender_unknown), recipient ?: stringResource(R.string.agclio_agy_native_history_recipient_unknown)), style = AgclioDesign.typography.rowSubtitle)
            for ((label, id) in listOf(stringResource(R.string.agclio_agy_native_history_sender) to sender, stringResource(R.string.agclio_agy_native_history_recipient) to recipient)) {
                val participant = children.firstOrNull { it.sessionId == id }
                if (participant != null) DsButton(text = "$label · ${participant.metadata.field("title") ?: participant.sessionId}",
                    kind = DsButtonKind.TEXT, modifier = Modifier.fillMaxWidth(),
                    onClick = { onOpenChild(participant.sessionId) })
            }
            (message.fields["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().forEach { content ->
                val type = content.field("type") ?: "unknown"
                val resource = content["resource"] as? JsonObject
                val text = when (type) {
                    "text" -> content.field("text").orEmpty()
                    "resource" -> listOfNotNull(resource?.field("uri"), resource?.field("mimeType"),
                        resource?.field("text")).joinToString("\n").ifBlank { stringResource(R.string.agclio_agy_native_history_embedded_resource) }
                    "resource_link" -> listOfNotNull(content.field("name"), content.field("uri"),
                        content.field("description"), content.field("mimeType")).joinToString("\n").ifBlank { stringResource(R.string.agclio_agy_native_history_resource_link) }
                    "image" -> stringResource(R.string.agclio_agy_native_history_image, content.field("mimeType") ?: stringResource(R.string.agclio_agy_native_history_mime_unknown))
                    "audio" -> stringResource(R.string.agclio_agy_native_history_audio, content.field("mimeType") ?: stringResource(R.string.agclio_agy_native_history_mime_unknown))
                    else -> stringResource(R.string.agclio_agy_native_history_raw_content_type, type)
                }
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
