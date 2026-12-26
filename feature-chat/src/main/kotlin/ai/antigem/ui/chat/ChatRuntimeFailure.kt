package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentRuntimeFailureBackend
import ai.antigem.data.agent.RuntimeFailureStage
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.ExecutionDiagnosticDetails
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.*
import androidx.activity.compose.BackHandler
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
    val label = native?.let(ai.antigem.domain.model.AgentNames::full)
        ?: when (owner) {
            ai.antigem.data.agent.AgentBackendRegistry.Owner.PASEO -> "Paseo"
            ai.antigem.data.agent.AgentBackendRegistry.Owner.ACP -> "ACP"
            ai.antigem.data.agent.AgentBackendRegistry.Owner.NATIVE ->
                conversation.agent.let(ai.antigem.domain.model.AgentNames::full)
        }
    val backend = native?.let(registry::backendOf) as? AgentRuntimeFailureBackend
    val journal = backend?.runtimeFailures ?: registry.fallbackFailures
    val session = if (backend != null) id else "$label:$id"
    key(journal, session) {
        // Never infer delivery from bubble text, a per-tool error or a failed initial snapshot.
        if (backend == null && id.isNotBlank()) LaunchedEffect(viewModel) {
            var previous: ai.antigem.domain.model.AgentRunSnapshot? = null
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
                val report = buildString {
                    appendLine(Instant.ofEpochMilli(failure.timestamp))
                    append("${label} / ${failure.stage} / ${failure.source} / ${failure.code}")
                    failure.sequence?.let { append(" / seq=$it") }
                    if (failure.stage == RuntimeFailureStage.SAVE && failure.code == "EXDEV") {
                        append("\nlink: session.v4.jsonl.zstd.*.tmp → session.v4.jsonl.zstd")
                    }
                }
                DsBottomSheet(
                    onDismiss = {
                        showTechDetails = false
                        expanded = false
                    },
                ) {
                    BackHandler(enabled = showTechDetails) { showTechDetails = false }
                    DsSheetHeader(
                        title = if (showTechDetails) stringResource(R.string.chat_runtime_technical_details) else title,
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
                        leading = if (showTechDetails) {
                            {
                                DsIconButton(
                                    icon = DsRoundedIcons.Back,
                                    label = stringResource(R.string.agent_approval_panel_back),
                                    onClick = { showTechDetails = false },
                                )
                            }
                        } else null,
                    )
                    DsMorphingContent(
                        targetState = showTechDetails,
                        modifier = Modifier.fillMaxWidth(),
                        direction = { _, technical -> if (technical) 1 else -1 },
                        label = "chat_runtime_failure_detail",
                    ) { technical ->
                        DsSheetScrollColumn(
                            contentPadding = PaddingValues(
                                horizontal = AgclioDesign.spacing.lg,
                                vertical = AgclioDesign.spacing.sm,
                            ),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            if (technical) {
                                ExecutionDiagnosticDetails(report)
                            } else {
                                DsSectionFooter(text = hint)
                                DsSettingsRow(
                                    title = stringResource(R.string.chat_runtime_technical_details),
                                    icon = DsRoundedIcons.Terminal,
                                    showChevron = true,
                                    onClick = { showTechDetails = true },
                                )
                                DsInsetDivider()
                                DsSettingsRow(
                                    title = stringResource(R.string.chat_runtime_clear),
                                    onClick = {
                                        expanded = false
                                        journal.dismiss(session, failure)
                                    },
                                )
                                DsButton(
                                    text = stringResource(R.string.chat_screen_reconnect),
                                    onClick = {
                                        expanded = false
                                        journal.dismiss(session, failure)
                                        viewModel.onAppForegrounded()
                                        viewModel.retryConnections()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    kind = DsButtonKind.PRIMARY,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
