package com.agclio.ui.settings

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyAccounts
import com.agclio.data.remote.services.AgyHubDiscovery
import com.agclio.core.resources.R
import com.agclio.ui.designsystem.*
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
private fun discoveryScope(): AgyHubDiscovery.Scope {
    val context = LocalContext.current.applicationContext
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val endpoints by remember(auth) { auth.observeBridgeEndpoints() }.collectAsStateWithLifecycle(initialValue = null)
    val requestHeaders by remember(auth) { auth.observeRemoteRequestHeaders() }.collectAsStateWithLifecycle(initialValue = null)
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = null)
    val profile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }
        .collectAsStateWithLifecycle(initialValue = null)
    val host by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val hubs by LocalServerManager.agyHubStatuses.collectAsStateWithLifecycle()
    val accounts by AgyAccounts.state.collectAsStateWithLifecycle()
    return remember(context, endpoints, requestHeaders, runtime, profile, host, hubs, accounts) {
        AgyHubDiscovery.scope(context)
    }
}

@Composable
internal fun AgyHubTemplatesDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val owner = discoveryScope()
    var catalog by remember(owner) { mutableStateOf<AgyHubDiscovery.Catalog?>(null) }
    var error by remember(owner) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var expanded by remember(owner) { mutableStateOf<String?>(null) }
    val browser = LocalUriHandler.current
    LaunchedEffect(owner, revision) {
        catalog = null
        expanded = null
        error = false
        try { catalog = AgyHubDiscovery.templates(context, owner) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
    }
    val loading = catalog == null && !error
    SettingsSubPage(
        title = "原生 MCP 模板",
        onBack = onDismiss,
        actions = {
            if (error) {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Refresh,
                    contentDescription = stringResource(R.string.shared_tools_retry),
                    enabled = !loading,
                    onClick = { catalog = null; error = false; revision++ }
                )
            }
        }
    ) {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = "输入关键词搜索模板",
            clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            modifier = Modifier.fillMaxWidth()
        )
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error) DsHintBanner(text = "无法读取原生模板；当前版本或连接可能不支持。", tone = DsStatusTone.WARNING)
                else if (catalog == null) DsLoadingRow(label = "读取模板…")
                catalog?.let { result ->
                    val shown = result.templates.filter {
                        query.isBlank() || it.title.contains(query, true) || it.description.contains(query, true) || it.id.contains(query, true)
                    }
                    if (shown.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp,
                        title = if (query.isBlank()) "Hub 未返回模板" else "没有匹配的模板", kind = DsEmptyStateKind.INLINE)
                    if (shown.isNotEmpty()) DsSettingsGroup(shown.size, dividerStartIndent = 54.dp) { index ->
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
        SettingsSectionFooter("读取当前 Hub 返回的模板。只读浏览，不会自动安装、运行命令或写入配置。")
    }
}

/** Remote Control is distinct from cloud projects, SSH and app connection mode. */
@Composable
internal fun AgyRemoteControlStatus() {
    val context = LocalContext.current.applicationContext
    val owner = discoveryScope()
    var result by remember(owner) { mutableStateOf<AgyHubDiscovery.RemoteControl?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }
    var error by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner) {
        // This settings row is passive. It never starts the local shared host.
        if (owner.runtimeId != null && owner.bridgeGeneration == null) return@LaunchedEffect
        busy = true
        try { result = AgyHubDiscovery.remoteControl(context, owner) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = true }
        finally { busy = false }
    }
    DsHairlineDivider()
    DsSettingsRow(title = "远程控制", subtitle = when {
        busy -> "正在读取原生状态"
        error -> "未确认 · 此版本可能不支持"
        result?.enabled == true -> if (result?.hasInstance == true) "已启用 · 已就绪" else "已启用 · 实例未确认"
        result?.enabled == false -> "当前未启用"
        else -> "连接后可查询"
    })
    SettingsSectionFooter("与云端 Agent 不同。此处只读取状态；开启或停止请使用官方终端 /remote-control 或服务管理命令。")
}
