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
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch

@Composable
internal fun CodexRulesPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    var inventory by remember(backend) { mutableStateOf<CodexChatBackend.NativeRuleInventory?>(null) }
    var selected by remember(backend) { mutableStateOf<CodexChatBackend.NativeRuleFile?>(null) }
    var content by remember(backend) { mutableStateOf<String?>(null) }
    var arguments by remember(backend) { mutableStateOf("") }
    var result by remember(backend) { mutableStateOf<CodexChatBackend.NativeRuleEvaluation?>(null) }
    val pageOperation = rememberSettingsOperation(backend)
    val busy by pageOperation.busy
    var error by remember(backend) { mutableStateOf<String?>(null) }

    fun operation(action: suspend () -> Unit) {
        scope.launch { pageOperation.run { error = null; action() } }
    }
    suspend fun refresh() {
        selected = null
        content = null
        result = null
        backend.nativeRuleFiles().onSuccess { inventory = it }
            .onFailure { inventory = null; error = it.message ?: "规则发现失败" }
    }
    LaunchedEffect(backend) { pageOperation.run { error = null; refresh() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("执行规则", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy, loading = busy,
                    onClick = { operation { refresh() } })
            }
            Text("查看本地 Codex 规则文件（只读）。",
                style = AntiGemDesign.typography.rowSubtitle)
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            inventory?.let { snapshot ->
                if (snapshot.truncated) Text("达到目录或规则文件查询上限，结果可能不完整。", style = AntiGemDesign.typography.rowSubtitle)
                if (!busy && snapshot.files.isEmpty()) DsEmptyState(icon = DsRoundedIcons.File, title = "未发现可查看的规则文件。", kind = DsEmptyStateKind.INLINE)
                snapshot.diagnostics.forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
            }
        }
        val ruleFiles = inventory?.files.orEmpty()
        if (ruleFiles.isNotEmpty()) {
            ai.antigem.ui.designsystem.DsSettingsGroup(ruleFiles.size) { idx ->
                val file = ruleFiles[idx]
                ai.antigem.ui.designsystem.DsSettingsRow(
                    title = file.path.substringAfterLast('/'),
                    subtitle = when (file.layer.lowercase()) {
                        "user" -> "用户规则"
                        "project" -> "项目规则"
                        "managed" -> "管理策略"
                        else -> file.layer
                    } + " · " + file.path,
                    showChevron = true,
                    enabled = !busy,
                    onClick = {
                        operation {
                            selected = file; content = null; result = null
                            backend.nativeRuleText(file).onSuccess { content = it }
                                .onFailure { error = it.message ?: "无法读取规则文件" }
                        }
                    }
                )
            }
        }
        selected?.let { file ->
            SettingsContentCard {
                Text(file.path, style = AntiGemDesign.typography.rowTitle)
                content?.let { value -> SelectionContainer { Text(value) } }
                DsTextField(value = arguments, onValueChange = { arguments = it; result = null },
                    label = "命令参数（每行一个参数）", placeholder = "git\nstatus",
                    singleLine = false, minLines = 3, enabled = !busy)
                DsButton(text = "官方规则校验", kind = DsButtonKind.PRIMARY, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && content != null &&
                    arguments.lineSequence().any { it.isNotBlank() }, onClick = { operation {
                        result = null
                        val snapshot = content ?: return@operation
                        backend.evaluateNativeRule(file, snapshot, arguments.lines().filter { it.isNotEmpty() })
                            .onSuccess { result = it }.onFailure { error = it.message ?: "校验失败" }
                    } })
                result?.let {
                    Text(when (it.decision) {
                        "allow" -> "规则匹配：允许"
                        "prompt" -> "规则匹配：需审批"
                        "forbidden" -> "规则匹配：禁止"
                        null -> "没有匹配规则"
                        else -> it.decision.orEmpty()
                    }, style = AntiGemDesign.typography.rowTitle)
                    SelectionContainer { Text(it.matches, style = AntiGemDesign.typography.rowSubtitle) }
                }
            }
        }
    }
}
