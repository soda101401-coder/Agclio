package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexSessionMcpStatus
import ai.antigem.data.agent.codex.readSessionMcpStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource

@Composable
internal fun ChatMcpSummaryDialog(
    conversation: Conversation?,
    backend: CodexChatBackend,
    onDismiss: () -> Unit,
    onManage: () -> Unit,
) {
    val threadId = conversation?.takeIf {
        it.agent == AgentKind.CODEX && it.acpProvider == null && !it.isCloud && !it.id.startsWith("codex-new-")
    }?.id
    var loading by remember(threadId) { mutableStateOf(threadId != null) }
    var status by remember(threadId) { mutableStateOf<CodexSessionMcpStatus?>(null) }
    LaunchedEffect(threadId) {
        status = threadId?.let { backend.readSessionMcpStatus(it) }
        loading = false
    }
    val snapshot = status
    DsConfirmDialog(
        title = stringResource(R.string.chat_mcp_session_title),
        confirmLabel = stringResource(R.string.chat_mcp_session_manage),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = onManage,
        onDismiss = onDismiss,
        message = when {
            loading -> stringResource(R.string.chat_mcp_session_loading)
            snapshot == null -> stringResource(R.string.chat_mcp_session_unreported)
            else -> stringResource(
                R.string.chat_mcp_session_counts,
                snapshot.connected, snapshot.failed, snapshot.disabled, snapshot.unreported,
            )
        },
    )
}
