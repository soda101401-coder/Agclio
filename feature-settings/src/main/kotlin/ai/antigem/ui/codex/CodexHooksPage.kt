package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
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
    var inventory by remember { mutableStateOf<CodexChatBackend.NativeHooks?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var review by remember { mutableStateOf<CodexChatBackend.NativeHook?>(null) }

    suspend fun reload() {
        busy = true
        error = null
        try {
            backend.nativeHooks().onSuccess { inventory = it }.onFailure {
                inventory = null
                error = it.message ?: "无法读取原生 Hooks"
            }
        } finally { busy = false }
    }
    fun mutate(action: suspend () -> Result<Unit>) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action().onSuccess { reload() }.onFailure { error = it.message ?: "修改失败" }
            } finally { busy = false }
        }
    }
    LaunchedEffect(backend) { reload() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("原生 Hooks", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy,
                    loading = busy, onClick = { scope.launch { reload() } })
            }
            Text("由 Codex 发现、执行和验证。启用不等于信任，修改后的 Hook 需要重新审核。",
                style = AntiGemDesign.typography.rowSubtitle)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = AntiGemDesign.typography.rowSubtitle) }
            inventory?.diagnostics?.forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
            if (!busy && inventory?.hooks?.isEmpty() == true) {
                Text("当前工作区未配置 Hooks", style = AntiGemDesign.typography.rowSubtitle)
            }
        }
        inventory?.hooks?.forEach { hook ->
            SettingsContentCard {
                Text(hook.event, style = AntiGemDesign.typography.rowTitle)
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
                        kind = DsButtonKind.OUTLINE, enabled = !busy && mutable && enabled != null,
                        modifier = Modifier.weight(1f), onClick = {
                            if (enabled != null) mutate { backend.setNativeHookEnabled(hook, !enabled) }
                        })
                    if (mutable && hook.source != "plugin" && hook.handlerType == "command" &&
                        !hook.handler.isNullOrBlank() && hook.trustStatus in setOf("untrusted", "modified")) {
                        DsButton(text = "审核", kind = DsButtonKind.OUTLINE, enabled = !busy,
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
