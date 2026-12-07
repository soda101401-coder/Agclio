package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.rememberSettingsOperation
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun CodexHooksPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    var inventory by remember(backend) { mutableStateOf<CodexChatBackend.NativeHooks?>(null) }
    val pageOperation = rememberSettingsOperation(backend)
    val busy by pageOperation.busy
    var error by remember(backend) { mutableStateOf<String?>(null) }
    var review by remember(backend) { mutableStateOf<CodexChatBackend.NativeHook?>(null) }

    suspend fun reload() {
        error = null
        backend.nativeHooks().onSuccess { inventory = it }.onFailure {
            inventory = null
            error = it.message ?: "无法读取原生 Hooks"
        }
    }
    fun mutate(action: suspend () -> Result<Unit>) {
        scope.launch {
            pageOperation.run {
                action().onSuccess { reload() }.onFailure { error = it.message ?: "修改失败" }
            }
        }
    }
    LaunchedEffect(backend) { pageOperation.run { reload() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hooks", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy,
                    loading = busy, onClick = { scope.launch { pageOperation.run { reload() } } })
            }
            Text("修改后的 Hook 需重新信任后才会生效。",
                style = AntiGemDesign.typography.rowSubtitle)
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            inventory?.diagnostics?.forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
            if (!busy && inventory?.hooks?.isEmpty() == true) {
                DsEmptyState(icon = DsRoundedIcons.Code, title = "当前工作区未配置 Hooks", kind = DsEmptyStateKind.INLINE)
            }
        }
        inventory?.hooks?.forEach { hook ->
            SettingsContentCard {
                Text(when (hook.event) {
                    "PreToolUse" -> "工具执行前（PreToolUse）"
                    "PostToolUse" -> "工具执行后（PostToolUse）"
                    "SessionStart" -> "会话开始（SessionStart）"
                    "Stop" -> "任务结束（Stop）"
                    "PreInvocation" -> "模型调用前（PreInvocation）"
                    "PostInvocation" -> "模型调用后（PostInvocation）"
                    else -> hook.event
                }, style = AntiGemDesign.typography.rowTitle)
                Text(listOf(hook.source, hook.handlerType, when (hook.trustStatus) {
                    "trusted" -> "已信任"
                    "managed" -> "受管理"
                    "modified" -> "已修改，待审核"
                    "untrusted" -> "待审核"
                    else -> hook.trustStatus
                }).filter { it.isNotBlank() }.joinToString(" · "), style = AntiGemDesign.typography.rowSubtitle)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(hook.sourcePath, style = AntiGemDesign.typography.rowSubtitle)
                        if (hook.cwd.isNotBlank()) Text(hook.cwd, style = AntiGemDesign.typography.rowSubtitle)
                        hook.matcher?.let { Text("匹配：$it", style = AntiGemDesign.typography.rowSubtitle) }
                        hook.timeoutSec?.let { Text("超时：$it 秒", style = AntiGemDesign.typography.rowSubtitle) }
                        hook.handler?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                val enabled = hook.enabled
                val mutable = !hook.managed && !hook.currentHash.isNullOrBlank()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DsButton(text = when (enabled) { true -> "停用"; false -> "启用"; null -> "状态未知" },
                        kind = DsButtonKind.SECONDARY, enabled = !busy && mutable && enabled != null,
                        modifier = Modifier.weight(1f), onClick = {
                            if (enabled != null) mutate { backend.setNativeHookEnabled(hook, !enabled) }
                        })
                    if (mutable && hook.source != "plugin" && hook.handlerType == "command" &&
                        !hook.handler.isNullOrBlank() && hook.trustStatus in setOf("untrusted", "modified")) {
                        DsButton(text = "审核", kind = DsButtonKind.SECONDARY, enabled = !busy,
                            modifier = Modifier.weight(1f), onClick = { review = hook })
                    }
                }
                if (hook.trustStatus in setOf("untrusted", "modified") &&
                    (hook.source == "plugin" || hook.handlerType != "command")) {
                    Text("此类型需要在官方 TUI 中审核完整内容。", style = AntiGemDesign.typography.rowSubtitle)
                }
            }
        }
    }
    review?.let { hook ->
        DsConfirmDialog(title = "信任此 Hook", confirmLabel = "信任当前版本", dismissLabel = "取消",
            message = "确认后 Codex 可在对应生命周期执行此命令。仅信任当前定义的哈希。",
            confirmEnabled = !busy, onConfirm = {
                review = null
                mutate { backend.trustNativeHook(hook) }
            }, onDismiss = { review = null }) {
            SelectionContainer {
                Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    Text(hook.sourcePath, style = AntiGemDesign.typography.rowSubtitle)
                    Text(hook.handler.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
