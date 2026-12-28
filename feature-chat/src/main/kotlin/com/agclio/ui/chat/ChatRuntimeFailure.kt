package com.agclio.ui.chat

import com.agclio.data.preferences.AppBuildConfig
import com.agclio.core.resources.R
import com.agclio.data.agent.AgentRuntimeFailureBackend
import com.agclio.data.agent.RuntimeFailureStage
import com.agclio.domain.model.Conversation
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.ExecutionDiagnosticDetails
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsBottomNoticeCard
import com.agclio.ui.designsystem.DsBottomNoticeAction
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant

/** One live notice; a session-scoped entry stays available after swipe or timeout. */
@Composable
internal fun ChatRuntimeFailure(viewModel: ChatViewModel, conversation: Conversation?, visible: Boolean) {
    val id = conversation?.id ?: return
    val registry = viewModel.backendRegistry
    val native = registry.nativeAgentOf(conversation)
    val owner = registry.ownerOf(conversation)
    val label = native?.let(com.agclio.domain.model.AgentNames::full)
        ?: when (owner) {
            com.agclio.data.agent.AgentBackendRegistry.Owner.ACP -> "ACP"
            com.agclio.data.agent.AgentBackendRegistry.Owner.NATIVE ->
                conversation.agent.let(com.agclio.domain.model.AgentNames::full)
        }
    val backend = native?.let(registry::backendOf) as? AgentRuntimeFailureBackend
    val journal = backend?.runtimeFailures ?: registry.fallbackFailures
    val session = if (backend != null) id else "$label:$id"
    key(journal, session) {
        // Never infer delivery from bubble text, a per-tool error or a failed initial snapshot.
        if (backend == null && id.isNotBlank()) LaunchedEffect(viewModel) {
            var previous: com.agclio.domain.model.AgentRunSnapshot? = null
            viewModel.activeRunState.collect { snapshot ->
                val active = viewModel.currentConversation.value
                val matches = active?.id == id && registry.ownerOf(active) == owner &&
                    active.agent == conversation.agent && snapshot.agent == conversation.agent &&
                    snapshot.conversationId == id
                if (matches) journal.observeTransition(session, previous, snapshot)
                previous = snapshot.takeIf { matches }
            }
        }
        val entries by journal.entries.collectAsStateWithLifecycle()
        entries[session]?.let { failure ->
            val (summary, advice) = when (failure.stage) {
                RuntimeFailureStage.SEND -> R.string.chat_runtime_send to R.string.chat_runtime_send_hint
                RuntimeFailureStage.UNKNOWN -> R.string.chat_runtime_unconfirmed to R.string.chat_runtime_unconfirmed_hint
                RuntimeFailureStage.RUN -> R.string.chat_runtime_run to R.string.chat_runtime_run_hint
                RuntimeFailureStage.SAVE -> R.string.chat_runtime_save to R.string.chat_runtime_save_hint
            }
            val title = stringResource(summary, label)
            val hint = stringResource(advice)
            val details = stringResource(R.string.chat_runtime_details)
            var expanded by remember(failure.id) { mutableStateOf(false) }
            var showTechDetails by remember(failure.id) { mutableStateOf(false) }
            DsHintBanner(
                text = title,
                tone = DsStatusTone.DANGER,
                actionLabel = details,
                onAction = { expanded = true },
                modifier = Modifier.padding(
                    horizontal = AgclioDesign.spacing.md,
                    vertical = AgclioDesign.spacing.xs,
                ),
            )
            if (expanded && visible) {
                key(failure.id) {
                    DsBottomNoticeCard(
                        title = title,
                        summary = hint,
                        onDismiss = { expanded = false },
                        dismissLabel = stringResource(R.string.ds_bottom_notice_not_now),
                        logPreview = if (AppBuildConfig.isDebug) listOf("${failure.stage} / ${failure.source} / ${failure.code}") else emptyList(),
                        detailsLabel = if (AppBuildConfig.isDebug) stringResource(R.string.chat_runtime_technical_details) else null,
                        onDetails = if (AppBuildConfig.isDebug) ({ showTechDetails = true }) else null,
                        actions = listOf(
                            DsBottomNoticeAction(
                                label = stringResource(R.string.chat_runtime_clear),
                                onClick = { journal.dismiss(session, failure) },
                            ),
                            DsBottomNoticeAction(
                                label = stringResource(R.string.chat_screen_reconnect),
                                onClick = {
                                    journal.dismiss(session, failure)
                                    viewModel.onAppForegrounded()
                                    viewModel.retryConnections()
                                },
                            ),
                        ),
                    )
                }
            } else if (showTechDetails && visible) {
                val report = buildString {
                    appendLine(Instant.ofEpochMilli(failure.timestamp))
                    append("${label} / ${failure.stage} / ${failure.source} / ${failure.code}")
                    failure.sequence?.let { append(" / seq=$it") }
                    if (failure.stage == RuntimeFailureStage.SAVE && failure.code == "EXDEV") {
                        append("\nlink: session.v4.jsonl.zstd.*.tmp → session.v4.jsonl.zstd")
                    }
                }
                DsBottomSheet(onDismiss = { showTechDetails = false }) {
                    DsSheetHeader(
                        title = stringResource(R.string.chat_runtime_technical_details),
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
                    )
                    DsSheetScrollColumn(
                        contentPadding = PaddingValues(
                            horizontal = AgclioDesign.spacing.lg,
                            vertical = AgclioDesign.spacing.sm,
                        ),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) { ExecutionDiagnosticDetails(report) }
                }
            }
        }
    }
}
