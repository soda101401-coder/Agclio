package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.codex.CodexSessionMcpStatus
import ai.antigem.data.agent.codex.readSessionMcpStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsLoadingRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource

internal fun Conversation?.hasCodexMcpSessionSummary(): Boolean =
    this != null &&
        agent == AgentKind.CODEX &&
        acpProvider == null &&
        !isCloud &&
        !id.startsWith("codex-new-")

@Composable
internal fun ChatMcpSummaryDialog(
    conversation: Conversation?,
    backend: CodexSessionFacade,
    onDismiss: () -> Unit,
    onManage: () -> Unit,
) {
    val threadId = conversation?.takeIf { it.hasCodexMcpSessionSummary() }?.id
    if (threadId == null) {
        LaunchedEffect(Unit) { onManage() }
        return
    }
    var loading by remember(threadId) { mutableStateOf(threadId != null) }
    var status by remember(threadId) { mutableStateOf<CodexSessionMcpStatus?>(null) }
    LaunchedEffect(threadId) {
        status = threadId?.let { backend.readSessionMcpStatus(it) }
        loading = false
    }
    val snapshot = status
    val messageText = when {
        loading -> null
        snapshot == null -> stringResource(R.string.chat_mcp_session_unreported)
        else -> stringResource(
            R.string.chat_mcp_session_counts,
            snapshot.connected, snapshot.failed, snapshot.disabled, snapshot.unreported,
        )
    }
    DsConfirmDialog(
        title = stringResource(R.string.chat_mcp_session_title),
        message = messageText,
        confirmLabel = stringResource(R.string.chat_mcp_session_manage),
        dismissLabel = stringResource(R.string.accounts_ui_close),
        onConfirm = onManage,
        onDismiss = onDismiss,
        content = if (loading) {
            { DsLoadingRow(stringResource(R.string.chat_mcp_session_loading)) }
        } else null,
    )
}
