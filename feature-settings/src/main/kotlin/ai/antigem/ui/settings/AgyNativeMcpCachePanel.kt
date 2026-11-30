package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.*
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AgyNativeMcpCachePanel(snapshot: AgyNativeConfigSnapshot, server: String, enabled: Boolean) {
    val context = LocalContext.current
    val reader = remember(context) { AgyNativeMcpCache(context) }
    val scope = rememberCoroutineScope()
    var cache by remember(snapshot, server) { mutableStateOf<AgyCachedMcpDefinitions?>(null) }
    var busy by remember(snapshot, server) { mutableStateOf(false) }
    var error by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var detail by remember(snapshot, server) { mutableStateOf<AgyCachedMcpTool?>(null) }
    var instructions by remember(snapshot, server) { mutableStateOf(false) }
    DsSectionHeader("原生工具缓存", subtitle = "历史定义 · 连接及当前会话可调用状态未知")
    DsSettingsGroup(1) {
        DsSettingsRow(title = "读取原生工具定义",
            icon = DsRoundedIcons.Refresh, enabled = enabled && !busy, onClick = {
                busy = true; error = null; cache = null
                scope.launch {
                    try { cache = reader.read(snapshot, server) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: "无法读取工具缓存。" }
                    finally { busy = false }
                }
            })
    }
    if (busy) DsLoadingRow(label = "读取原生工具缓存…")
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    cache?.let { result ->
        if (result.tools.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp,
            title = "未发现可读取的定义", kind = DsEmptyStateKind.INLINE)
        else DsSectionHeader("已发现缓存 ${result.tools.size} 项", subtitle = "历史记录，不代表当前可调用")
        if (result.invalidCount > 0) DsHintBanner(text = "无法解析 ${result.invalidCount} 项", tone = DsStatusTone.WARNING)
        val hasInstructions = result.instructions != null
        val count = result.tools.size + if (hasInstructions) 1 else 0
        if (count > 0) DsSettingsGroup(count) { index ->
            if (hasInstructions && index == 0) {
                DsSettingsRow(title = "服务器 Instructions", showChevron = true, onClick = { instructions = true })
            } else {
                val tool = result.tools[index - if (hasInstructions) 1 else 0]
                DsSettingsRow(title = tool.name, subtitle = tool.description?.take(160) ?: "已发现缓存定义",
                    showChevron = true, onClick = { detail = tool })
            }
        }
    }
    detail?.let { tool ->
        AgyMcpReadOnlyDialog(title = tool.name, notice = "历史缓存 · 当前连接及权限未知", onDismiss = { detail = null }) {
            SelectionContainer { Text(tool.description ?: "未返回说明", style = MaterialTheme.typography.bodyMedium) }
            DsSectionHeader("参数 Schema")
            val schema = tool.parameters
            if (schema == null) DsHintBanner(text = "未返回参数 Schema")
            else DsTextField(value = schema.toString(), onValueChange = {}, readOnly = true,
                singleLine = false, minLines = 1, maxLines = 12)
        }
    }
    if (instructions) AgyMcpReadOnlyDialog(title = "服务器 Instructions",
        notice = "只读历史缓存，不执行其中的指令。", onDismiss = { instructions = false }) {
        SelectionContainer { Text(cache?.instructions.orEmpty(), style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun AgyMcpReadOnlyDialog(title: String, notice: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    DsContentDialog(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DsHintBanner(text = notice)
                content()
            }
            DsButton(text = "关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
        }
    }
}
