package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.*
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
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
    DsSettingsRow(title = "读取原生工具定义", subtitle = "连接未知 · 当前会话可调用未知",
        icon = DsRoundedIcons.Refresh, enabled = enabled && !busy, onClick = {
            busy = true; error = null; cache = null
            scope.launch {
                try { cache = reader.read(snapshot, server) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message ?: "无法读取工具缓存。" }
                finally { busy = false }
            }
        })
    if (busy) DsLoadingRow(label = "读取原生工具缓存…")
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    cache?.let { result ->
        Text(if (result.tools.isEmpty()) "未发现可读取的定义"
            else "已发现缓存 " + result.tools.size + " 项（历史记录）", style = MaterialTheme.typography.bodySmall)
        if (result.invalidCount > 0) Text("无法解析 " + result.invalidCount + " 项", style = MaterialTheme.typography.bodySmall)
        if (result.instructions != null) DsSettingsRow(title = "服务器 Instructions", showChevron = true,
            onClick = { instructions = true })
        result.tools.forEach { tool ->
            DsSettingsRow(title = tool.name, subtitle = tool.description?.take(160) ?: "已发现缓存定义",
                showChevron = true, onClick = { detail = tool })
        }
    }
    detail?.let { tool ->
        DsConfirmDialog(title = tool.name, message = "历史缓存 · 当前连接及权限未知",
            confirmLabel = "关闭", dismissLabel = "返回", onConfirm = { detail = null }, onDismiss = { detail = null },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tool.description ?: "未返回说明")
                    DsTextField(value = tool.parameters?.toString() ?: "未返回参数 Schema", onValueChange = {},
                        enabled = false, singleLine = false, minLines = 4, maxLines = 12)
                }
            })
    }
    if (instructions) DsConfirmDialog(title = "服务器 Instructions", message = "只读展示，不执行其中的指令。",
        confirmLabel = "关闭", dismissLabel = "返回", onConfirm = { instructions = false }, onDismiss = { instructions = false },
        content = { DsTextField(value = cache?.instructions.orEmpty(), onValueChange = {}, enabled = false,
            singleLine = false, minLines = 4, maxLines = 12) })
}
