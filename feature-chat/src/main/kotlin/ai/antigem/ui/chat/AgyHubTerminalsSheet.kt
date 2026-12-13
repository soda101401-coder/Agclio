package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyHubTerminals
import ai.antigem.ui.designsystem.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyHubTerminalsSheet(conversationId: String, onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsState()
    key(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision) {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var snapshot by remember { mutableStateOf<AgyHubTerminals.Snapshot?>(null) }
        var selected by remember { mutableStateOf<AgyHubTerminals.Terminal?>(null) }
        var busy by remember { mutableStateOf(false) }
        var notice by remember { mutableStateOf<String?>(null) }
        var noticeTone by remember { mutableStateOf(DsStatusTone.WARNING) }
        suspend fun reload() {
            snapshot = null
            try { snapshot = AgyHubTerminals.list(conversationId, endpoint).getOrThrow() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { noticeTone = DsStatusTone.WARNING; notice = context.getString(R.string.agy_native_terminals_unavailable) }
        }
        fun operation(action: suspend () -> Unit) {
            if (busy) return
            busy = true
            scope.launch {
                try { notice = null; action() }
                finally { busy = false }
            }
        }
        LaunchedEffect(Unit) { operation { reload() } }
        DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.agy_native_terminals_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), enabled = !busy,
                        onClick = { operation { reload() } })
                }
                Text("仅显示 Hub 明确归属于当前会话的终端，不管理 Android 独立终端及其他 Agent。",
                    style = AgclioDesign.typography.rowSubtitle)
                if (busy) DsLoadingRow(label = "等待原生终端确认…")
                notice?.let { DsHintBanner(text = it, tone = noticeTone) }
                if (!busy && snapshot?.terminals?.isEmpty() == true) {
                    DsEmptyState(icon = DsRoundedIcons.Terminal, title = stringResource(R.string.agy_native_terminals_empty), kind = DsEmptyStateKind.INLINE)
                }
                snapshot?.let { state ->
                    if (state.omitted > 0) DsHintBanner(text = "另有 "+state.omitted+" 项归属不明确或超限，未列入管理。", tone = DsStatusTone.WARNING)
                    state.terminals.forEach { terminal ->
                        val validIdentity = terminal.pid != null && terminal.createdAt != null
                        var expanded by remember(terminal.pid, terminal.createdAt, terminal.title) { mutableStateOf(false) }
                        ai.antigem.ui.components.AgentExecutionGroup(
                            title = terminal.title.ifBlank { "原生终端" },
                            summary = if (validIdentity) "PID ${terminal.pid}" else "身份不完整",
                            expanded = expanded, onToggle = { expanded = !expanded }, compact = true,
                            headerContentColor = if (!validIdentity) MaterialTheme.colorScheme.onSurfaceVariant else null,
                            leading = { androidx.compose.material3.Icon(DsRoundedIcons.Terminal, null) }
                        ) {
                            SelectionContainer { Text(terminal.cwd, style = AgclioDesign.typography.rowSubtitle) }
                            Text(terminal.pid?.let { "PID: $it" } ?: "PID 未提供", style = AgclioDesign.typography.rowSubtitle)
                            DsDangerRow(
                                label = "关闭终端", detail = stringResource(R.string.choice_questionnaire_card_request_title),
                                enabled = !busy && validIdentity, onClick = { selected = terminal }
                            )
                        }
                        DsExpandableContent(expanded = expanded && !validIdentity) {
                            DsSectionFooter(text = "原生终端身份不完整，无法安全关闭。")
                        }
                    }
                }
            }
        }
        selected?.let { terminal ->
            DsConfirmDialog(title = "关闭原生终端",
                message = "将请求 AGY 关闭 "+terminal.title.ifBlank { "此终端" }+"，其中运行的任务可能停止。",
                confirmLabel = "关闭", dismissLabel = "取消", destructive = true,
                confirmEnabled = !busy, onDismiss = { selected = null }, onConfirm = {
                    selected = null
                    val current = snapshot
                    if (current != null) operation {
                        try {
                            val result = AgyHubTerminals.close(current, terminal).getOrThrow()
                            snapshot = result.snapshot
                            noticeTone = if (result.stillListed) DsStatusTone.WARNING else DsStatusTone.SUCCESS
                            notice = if (result.stillListed) "关闭请求已返回，终端仍在原生列表中，请刷新确认。"
                                else "已重新核对原生列表，目标终端不再列出。"
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            // Close may already have committed. Refresh, never retry automatically.
                            reload()
                            noticeTone = DsStatusTone.WARNING
                            notice = "关闭结果未确认，请核对原生列表。"
                        }
                    }
                })
        }
    }
}
