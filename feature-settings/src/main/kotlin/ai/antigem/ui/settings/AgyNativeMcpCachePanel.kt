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
    AgyNativeMcpUsePanel(snapshot, server)
    detail?.let { tool ->
        AgyMcpReadOnlyDialog(title = tool.name, notice = "历史缓存 · 当前连接及权限未知", onDismiss = { detail = null }) {
            SelectionContainer { Text(tool.description ?: "未返回说明", style = MaterialTheme.typography.bodyMedium) }
            DsSectionHeader("参数 Schema")
            val schema = tool.parameters
            if (schema == null) DsHintBanner(text = "未返回参数 Schema")
            else DsTextField(value = schema.toString(), onValueChange = {}, label = "Schema", readOnly = true,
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

/** Reuse the native MCP page; these are bounded usage observations, never connection badges. */
@Composable
internal fun AgyNativeMcpUsePanel(snapshot: AgyNativeConfigSnapshot, server: String?,
    configuredServers: Set<String> = emptySet()) {
    val context = LocalContext.current
    val backend = remember(context) { ai.antigem.data.agent.acp.AcpChatBackend.get(context.applicationContext as android.app.Application) }
    val sessions by backend.sessions.collectAsState()
    val account by backend.agyAcpAccount.collectAsState()
    val records = remember(sessions, account, snapshot, server, configuredServers) {
        backend.mcpUseObservations(snapshot.runtimeId, snapshot.target.workspace).filter {
            if (server == null) it.call.server !in configuredServers || it.call.tool == null
            else it.call.server == server && it.call.tool != null
        }.take(24)
    }
    DsSectionHeader(if (server == null) "其他来源或归属未确认的 MCP 调用" else "实际工具调用观测",
        subtitle = "按账号、环境及会话区分 · 连接和当前可调用状态未知")
    if (records.isEmpty()) {
        DsEmptyState(icon = DsRoundedIcons.Mcp, title = "暂无可确认的调用记录",
            subtitle = "不代表工具未使用或服务器未连接。", kind = DsEmptyStateKind.INLINE)
        return
    }
    DsSettingsGroup(records.size) { index ->
        val observation = records[index]
        val call = observation.call
        val status = when (call.status) {
            "pending" -> "原生待执行"
            "in_progress" -> if (observation.connected) "最近报告运行中" else "历史运行记录 · 当前未知"
            "completed" -> "原生已完成"
            "failed" -> "原生失败"
            "cancelled", "canceled" -> "原生取消"
            else -> "状态未知"
        }
        key(observation.rootSessionId, call.nativeSessionId, call.toolId, call.stepIdx, call.nativeName,
            call.observedAtMs.takeIf { call.toolId == null }, call.source) {
            var expanded by remember { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(title = if (server == null && call.server != null && call.tool != null)
                    call.server + "/" + call.tool else call.tool ?: call.nativeName,
                    subtitle = listOf(status, call.source).joinToString(" · "),
                    expanded = expanded, onClick = { expanded = !expanded })
                DsExpandableContent(expanded = expanded) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectionContainer {
                            Text(listOfNotNull(observation.conversationTitle,
                                "原生会话：${call.nativeSessionId}", call.toolId?.let { "工具 ID：$it" },
                                call.stepIdx?.let { "step $it" },
                                "观测时间：${java.time.Instant.ofEpochMilli(call.observedAtMs)}",
                                if (observation.connected) "所属 ACP 连接有效" else "已断开 · 仅历史")
                                .joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                        }
                        call.diagnostic?.let {
                            DsHintBanner(text = it, tone = if (call.status == "failed") DsStatusTone.DANGER else DsStatusTone.NEUTRAL)
                        }
                    }
                }
            }
        }
    }
}

/** The official CLI list includes plugin-provided MCP servers absent from the editable JSON file. */
@Composable
internal fun AgyNativeMcpCliPanel(snapshot: AgyNativeConfigSnapshot, enabled: Boolean, onChanged: () -> Unit) {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativePluginManager(context) }
    val scope = rememberCoroutineScope()
    var open by remember(snapshot.runtimeId) { mutableStateOf(false) }
    var loading by remember(snapshot.runtimeId) { mutableStateOf(false) }
    var output by remember(snapshot.runtimeId) { mutableStateOf<String?>(null) }
    var error by remember(snapshot.runtimeId) { mutableStateOf<String?>(null) }
    var server by remember(snapshot.runtimeId) { mutableStateOf("") }
    fun read(change: Boolean? = null) {
        if (loading) return
        loading = true
        error = null
        val name = server.trim()
        scope.launch {
            try {
                output = if (change == null) manager.inspectMcp(snapshot.runtimeId)
                    else manager.setMcpEnabled(snapshot.runtimeId, name, change)
                if (change != null) onChanged()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                error = failure.message ?: "AGY MCP 原生命令失败。"
                if (change != null) onChanged()
            } finally { loading = false }
        }
    }
    DsSettingsGroup(1) {
        DsSettingsRow(title = "CLI MCP 列表（含插件）", subtitle = "原生全局列表 · 启用与停用",
            icon = DsRoundedIcons.Mcp, enabled = enabled && !loading, showChevron = true,
            onClick = { open = true; output = null; server = ""; read() })
    }
    if (open) DsContentDialog(onDismiss = { if (!loading) open = false }) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("AGY 原生 MCP", style = MaterialTheme.typography.titleLarge)
            DsHintBanner(text = "来源：agy mcp list。使用列表中的原生名称，不将插件服务器复制到配置文件。现有会话是否刷新由 CLI 确认。")
            if (loading) DsLoadingRow(label = "正在执行 AGY 原生命令…")
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            output?.let { raw ->
                Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer { Text(raw.ifBlank { "CLI 未返回列表内容" }, style = MaterialTheme.typography.bodySmall) }
                }
                DsTextField(value = server, onValueChange = { server = it }, label = "列表中的 MCP 原生名称",
                    enabled = !loading, singleLine = true,
                        placeholder = "例如 github",
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                val valid = !loading && enabled && AgyNativePluginManager.validName(server.trim())
                DsActionPair(secondaryLabel = "停用", primaryLabel = "启用",
                    onSecondary = { read(false) }, onPrimary = { read(true) },
                    primaryEnabled = valid, secondaryEnabled = valid)
            }
            DsActionPair(secondaryLabel = "关闭", primaryLabel = "刷新列表",
                onSecondary = { open = false }, onPrimary = { read() },
                primaryEnabled = !loading, secondaryEnabled = !loading)
        }
    }
}
