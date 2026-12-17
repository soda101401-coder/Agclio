package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexSessionMcpStatus
import ai.antigem.data.agent.codex.readSessionMcpStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatMcpSummaryDialog(
    conversation: Conversation?,
    backend: CodexChatBackend,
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
    DsBottomSheet(onDismiss = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Text(stringResource(R.string.chat_mcp_session_title), style = MaterialTheme.typography.titleMedium)
            if (loading) {
                DsLoadingRow(stringResource(R.string.chat_mcp_session_loading))
            } else {
                Text(
                    if (snapshot == null) stringResource(R.string.chat_mcp_session_unreported)
                    else stringResource(
                        R.string.chat_mcp_session_counts,
                        snapshot.connected, snapshot.failed, snapshot.disabled, snapshot.unreported,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            DsButton(stringResource(R.string.chat_mcp_session_manage), onManage,
                modifier = Modifier.fillMaxWidth())
        }
    }
}
