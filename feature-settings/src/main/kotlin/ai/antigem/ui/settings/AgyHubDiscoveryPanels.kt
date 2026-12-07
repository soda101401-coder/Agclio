package ai.antigem.ui.settings

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyHubDiscovery
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun AgyHubTemplatesDialog(onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsState()
    val account by ai.antigem.data.remote.AgyBridgeService.instance.hubStatus.collectAsState()
    var catalog by remember(endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, account.status) {
        mutableStateOf<AgyHubDiscovery.Catalog?>(null)
    }
    var error by remember(endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, account.status) {
        mutableStateOf(false)
    }
    var revision by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var expanded by remember(endpoint, owner.hostGeneration, owner.generation, owner.accountRevision) {
        mutableStateOf<String?>(null)
    }
    val browser = LocalUriHandler.current
    LaunchedEffect(endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, account.status, revision) {
        catalog = null
        expanded = null
        error = false
        if (account.status != "online") { error = true; return@LaunchedEffect }
        try { catalog = AgyHubDiscovery.templates(endpoint).getOrThrow() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
    }
    val loading = catalog == null && !error
    DsContentDialog(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("原生 MCP 模板", style = MaterialTheme.typography.titleLarge)
            DsHintBanner(text = "读取当前 Hub 返回的模板。只读浏览，不会自动安装、运行命令或写入配置。")
            DsTextField(value = query, onValueChange = { query = it }, label = "搜索模板", singleLine = true, placeholder = "输入关键词搜索模板")
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error) DsHintBanner(text = "无法读取原生模板；当前版本或连接可能不支持。", tone = DsStatusTone.WARNING)
                else if (catalog == null) DsLoadingRow(label = "读取模板…")
                catalog?.let { result ->
                    val shown = result.templates.filter {
                        query.isBlank() || it.title.contains(query, true) || it.description.contains(query, true) || it.id.contains(query, true)
                    }
                    if (shown.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp,
                        title = if (query.isBlank()) "Hub 未返回模板" else "没有匹配的模板", kind = DsEmptyStateKind.INLINE)
                    if (shown.isNotEmpty()) DsSettingsGroup(shown.size) { index ->
                        val item = shown[index]
                        Column(Modifier.fillMaxWidth()) {
                            DsSettingsRow(title = item.title, subtitle = item.description.take(160),
                                icon = DsRoundedIcons.Mcp, expanded = expanded == item.id,
                                onClick = { expanded = if (expanded == item.id) null else item.id })
                            DsExpandableContent(expanded = expanded == item.id) {
                                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    SelectionContainer { Text(item.description, style = MaterialTheme.typography.bodySmall) }
                                    item.variants.forEach { variant ->
                                        Text(variant.platform, style = MaterialTheme.typography.labelMedium)
                                        // Exact arguments are separate: never generate a shell command by joining them.
                                        SelectionContainer { Text("程序："+variant.executable, style = MaterialTheme.typography.bodySmall) }
                                        variant.arguments.forEachIndexed { index, arg ->
                                            SelectionContainer { Text("参数 "+(index+1)+"： "+arg, style = MaterialTheme.typography.bodySmall) }
                                        }
                                        if (variant.environmentKeys.isNotEmpty())
                                            Text("环境变量名称："+variant.environmentKeys.joinToString(), style = MaterialTheme.typography.bodySmall)
                                        variant.variables.forEach { variable ->
                                            Text(variable.title.ifBlank { variable.name }+" · "+variable.description,
                                                style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                    item.documentation?.let { link ->
                                        Text(link, style = MaterialTheme.typography.bodySmall)
                                        DsButton(text = "打开模板说明", kind = DsButtonKind.TEXT, onClick = {
                                            browser.openUri(link)
                                        })
                                    }
                                }
                            }
                        }
                    }
                    if (result.omitted > 0) DsHintBanner(text = "另有 "+result.omitted+" 项超限或身份不明确。", tone = DsStatusTone.WARNING)
                }
            }
            DsActionGroup(actions = listOf(
                DsAction("刷新", { catalog = null; error = false; revision++ }, DsButtonKind.TEXT,
                    enabled = !loading && account.status == "online", leadingIcon = DsRoundedIcons.Refresh),
                DsAction("关闭", onDismiss, DsButtonKind.PRIMARY)
            ))
        }
    }
}

/** Remote Control is distinct from cloud projects, SSH and app connection mode. */
@Composable
internal fun AgyRemoteControlStatus(online: Boolean) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsState()
    var result by remember(endpoint, online, owner.hostGeneration, owner.generation, owner.accountRevision) {
        mutableStateOf<AgyHubDiscovery.RemoteControl?>(null)
    }
    var busy by remember(endpoint, online, owner.hostGeneration, owner.generation, owner.accountRevision) { mutableStateOf(false) }
    var error by remember(endpoint, online, owner.hostGeneration, owner.generation, owner.accountRevision) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(endpoint, online, owner.hostGeneration, owner.generation, owner.accountRevision, revision) {
        result = null; busy = false; error = false
        if (!online) return@LaunchedEffect
        busy = true
        try { result = AgyHubDiscovery.remoteControl(endpoint).getOrThrow() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
        finally { busy = false }
    }
    DsHairlineDivider()
    DsSettingsRow(title = "官方 Remote Control", subtitle = when {
        busy -> "正在读取原生状态"
        error -> "未确认 · 此版本可能不支持"
        result?.enabled == true -> if (result?.hasInstance == true) "已启用 · 原生实例已分配" else "已启用 · 实例未确认"
        result?.enabled == false -> "原生报告未启用"
        else -> "连接后可查询"
    }, trailing = {
        DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新原生状态", enabled = online && !busy, loading = busy,
            onClick = { revision++ })
    })
    Text("与云端 Agent 不同。此处只读取状态；开启或停止请使用官方终端 /remote-control 或服务管理命令。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
