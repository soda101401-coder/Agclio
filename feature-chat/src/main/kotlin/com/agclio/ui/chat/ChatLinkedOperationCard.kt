package com.agclio.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.*
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.Conversation
import com.agclio.ui.components.FileLinkHandler
import com.agclio.ui.components.LocalAgentQuoteHandler
import com.agclio.ui.components.LocalFileLinkHandler
import com.agclio.ui.components.LocalQuestionInteractionEnabled
import com.agclio.ui.components.MessageBubble
import com.agclio.ui.components.TurnExecutionSummaryCard
import com.agclio.ui.designsystem.*
import com.agclio.theme.AgclioDesign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** The same directory WS that already serves history/working state. No per-worker subscription. */
@Composable
internal fun rememberLinkedVoiceOperation(viewModel: ChatViewModel, conversation: Conversation?): LinkedVoiceOperation? {
    val source = viewModel.chatSessionKeyFor(conversation)
    val operationFlow = remember(viewModel, source) {
        combine(viewModel.activeRunStates, viewModel.focusedRustSnapshots) { directory, snapshot ->
            if (snapshot?.key != source || AuthPreferences.isRemoteEndpoint()) null
            else directory.linkedOperation(snapshot)
        }.distinctUntilChanged()
    }
    val current by operationFlow.collectAsStateWithLifecycle(initialValue = null)
    return current?.takeIf { it.source == source }
}

internal fun ChatViewModel.linkedOperationCurrent(operation: LinkedVoiceOperation): Boolean {
    if (AuthPreferences.isRemoteEndpoint() || chatSessionKeyFor(currentConversation.value) != operation.source) return false
    val directory = activeRunStates.value
    if (directory.hosts[ProviderId.CODEX] != backendRegistry.rustBackend(ProviderId.CODEX).currentRunHost() ||
        directory.hosts[operation.source.provider] != backendRegistry.rustBackend(operation.source.provider).currentRunHost()) return false
    return directory.linkedOperation(focusedRustSnapshots.replayCache.lastOrNull())?.let(operation::sameOwner) == true
}

@Composable
private fun phaseLabel(phase: String): String = stringResource(when (phase) {
    "submitting", "accepted" -> R.string.agclio_execution_state_queued
    "running" -> R.string.agclio_execution_state_running
    "cancelling" -> R.string.linked_operation_cancelling
    "unconfirmed" -> R.string.linked_operation_unconfirmed
    "waitingApproval" -> R.string.agclio_execution_state_waiting_approval
    "completed" -> R.string.agclio_execution_state_success
    "failed" -> R.string.agclio_execution_state_failed
    "cancelled" -> R.string.agclio_execution_state_canceled
    else -> R.string.agclio_execution_state_unknown
})

private fun LinkedVoiceOperation.uiPhase(): AgentRunPhase = when (phase) {
    "submitting", "accepted" -> AgentRunPhase.QUEUED
    "running", "cancelling" -> AgentRunPhase.RUNNING_COMMAND
    "waitingApproval" -> AgentRunPhase.WAITING_APPROVAL
    "completed" -> AgentRunPhase.COMPLETED
    "failed" -> AgentRunPhase.FAILED
    "cancelled" -> AgentRunPhase.CANCELED
    else -> AgentRunPhase.IDLE
}

@Composable
internal fun ChatLinkedOperationCard(viewModel: ChatViewModel, operation: LinkedVoiceOperation, modifier: Modifier = Modifier) {
    // Replacing source, owner or transaction discards the old disclosure immediately.
    val identity = listOf(operation.worker, operation.source, operation.workerRuntimeId,
        operation.generation, operation.bridgeEpoch, operation.accountEpoch, operation.transactionId)
    var expanded by remember(identity) { mutableStateOf(false) }
    var history by remember(identity) { mutableStateOf<SessionSnapshot?>(null) }
    var readFailure by remember(identity) { mutableStateOf<String?>(null) }
    var retry by remember(identity) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(operation)
    val unavailable = stringResource(R.string.linked_operation_unavailable)
    val openWorker: () -> Unit = { if (!viewModel.openLinkedVoiceOperation(latest)) readFailure = unavailable }

    LaunchedEffect(identity, expanded, operation.phase, operation.lastStep, operation.workerTurnId, operation.result, operation.artifacts, retry) {
        // The collapsed projection stays compact; read full history only on explicit expansion.
        if (!expanded || !viewModel.linkedOperationCurrent(operation)) return@LaunchedEffect
        readFailure = null
        try {
            val snapshot = viewModel.rustSessionHub.client.snapshot(operation.worker).getOrThrow()
            if (viewModel.linkedOperationCurrent(operation) && operation.owns(snapshot)) history = snapshot
            else readFailure = unavailable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (viewModel.linkedOperationCurrent(operation)) readFailure = failure.message ?: unavailable
        }
    }

    TurnExecutionSummaryCard(
        summaryText = operation.operationName + " · " + phaseLabel(operation.phase),
        stepCount = 0, categoryCounts = emptyList(), expanded = expanded, isRunning = operation.active,
        onToggle = { expanded = !expanded }, modifier = modifier,
        activePhase = operation.uiPhase(), hasDetails = true, showRecent = true, showRecentCount = false,
        failureCount = if (operation.phase == "failed") 1 else 0,
        recentContent = {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                modifier = Modifier.padding(start = AgclioDesign.spacing.lg)) {
                operation.lastStep?.let {
                    Text(it.name + " · " + phaseLabel(when (val status = it.status.lowercase()) {
                        "success" -> "completed"
                        "pending_approval" -> "waitingApproval"
                        "canceled" -> "cancelled"
                        else -> status
                    }),
                        style = AgclioDesign.typography.rowSubtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    it.result?.let { result -> Text(result, style = AgclioDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                operation.result?.let { result -> Text(result, style = AgclioDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                if (operation.artifacts.isNotEmpty()) {
                    Text(operation.artifacts.joinToString(" · ") { it.name }, style = AgclioDesign.typography.rowSubtitle,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        },
    ) {
        if (expanded) {
            DsSettingsRow(title = stringResource(R.string.linked_operation_open_session),
                icon = DsRoundedIcons.History, showChevron = true, onClick = openWorker)
            if (operation.active) {
                DsSettingsRow(title = stringResource(R.string.linked_operation_cancel), showChevron = false,
                    onClick = {
                        scope.launch {
                            val selected = latest
                            if (!viewModel.linkedOperationCurrent(selected)) return@launch
                            viewModel.rustSessionHub.client.finishVoiceTurn(selected.worker.profile, selected.transactionId,
                                cancel = true, isCurrent = { viewModel.linkedOperationCurrent(selected) })
                                .onFailure { if (viewModel.linkedOperationCurrent(selected)) readFailure = it.message ?: unavailable }
                        }
                    })
            }
            readFailure?.let { error ->
                DsHintBanner(text = error, tone = DsStatusTone.DANGER)
                DsSettingsRow(title = stringResource(R.string.chat_screen_retry_loading), showChevron = false, onClick = { retry++ })
            }
            operation.artifacts.forEach { artifact ->
                // An artifact DTO is not a capability. Open the exact worker history where
                // the existing delivery card validates the workspace and native message resource.
                DsSettingsRow(title = artifact.name, subtitle = stringResource(R.string.linked_operation_open_artifact),
                    showChevron = true, onClick = openWorker)
            }
            val snapshot = history
            val turn = operation.workerTurnId
            if (snapshot != null && turn != null && operation.owns(snapshot)) {
                val records = remember(snapshot, turn) {
                    snapshot.projectChatMessagesForTurn(turn)
                }
                // Use public records read-only. A main-chat link handler would resolve the
                // wrong runtime/workspace; detailed file actions belong to the actual worker view.
                CompositionLocalProvider(
                    LocalFileLinkHandler provides FileLinkHandler(onOpenFile = { openWorker() }, onShowDetails = { openWorker() }),
                    LocalAgentQuoteHandler provides null, LocalQuestionInteractionEnabled provides false,
                ) {
                    records.forEach { record ->
                        key(record.id) {
                            if (record.role == com.agclio.domain.model.MessageRole.USER) {
                                SelectionContainer { Text(record.content, style = MaterialTheme.typography.bodyMedium) }
                            } else {
                                val blocks = remember(record) { linkedCanonicalMarkdownBlocks(record) }
                                MessageBubble(record, canRetry = false, linkedReadOnlyBlocks = blocks)
                            }
                        }
                    }
                }
            }
        }
    }
}
