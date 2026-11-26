package ai.antigem.ui.settings

import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoAuthMode
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.data.agent.paseo.PaseoConnectionConfig
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoHostInput
import ai.antigem.data.agent.paseo.PaseoStartupPolicy
import ai.antigem.data.agent.paseo.PaseoWorkspace
import ai.antigem.data.agent.paseo.PaseoWorkspaceCreate
import ai.antigem.data.agent.paseo.PaseoWorkspaceSource
import ai.antigem.domain.model.Conversation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

private enum class PaseoSettingsPage(val label: String) {
    CONNECTION("连接"), MODELS("默认配置"), DIAGNOSTICS("诊断")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PaseoSettingsScreen(backend: PaseoChatBackend) {
    val saved by backend.connectionConfig.collectAsState()
    val diagnostic by backend.diagnostic.collectAsState()
    val connectionTest by backend.connectionTest.collectAsState()
    val connected by backend.connected.collectAsState()
    val error by backend.error.collectAsState()
    val hosts by backend.hosts.collectAsState()
    val selection = saved.selection
    val providers by backend.providers.collectAsState()
    val profiles by backend.profiles.collectAsState()

    var mode by remember(saved) { mutableStateOf(saved.mode) }
    var endpoint by remember(saved) { mutableStateOf(saved.endpoint) }
    var auth by remember(saved) { mutableStateOf(saved.authMode) }
    var dataDirectory by remember(saved) { mutableStateOf(saved.dataDirectory) }
    var password by remember { mutableStateOf("") }
    var showLocalEditor by remember { mutableStateOf(false) }
    var localSaveError by remember { mutableStateOf<String?>(null) }

    var showHostDialog by remember { mutableStateOf(false) }
    var editingHostId by remember { mutableStateOf<String?>(null) }
    var hostLabel by remember { mutableStateOf("") }
    var hostConnection by remember { mutableStateOf("") }
    var hostFormError by remember { mutableStateOf<String?>(null) }

    var provider by remember(selection.provider) { mutableStateOf(selection.provider.orEmpty()) }
    var model by remember(selection.model) { mutableStateOf(selection.model.orEmpty()) }
    var profile by remember(selection.profileId, profiles) {
        mutableStateOf(profiles.firstOrNull { it.id == selection.profileId })
    }
    val selectedProviderId = provider.ifBlank { profile?.provider.orEmpty() }
        .ifBlank { providers.firstOrNull { it.available }?.id.orEmpty() }
    val selectedProvider = providers.firstOrNull { it.id == selectedProviderId }

    var page by rememberSaveable { mutableStateOf(PaseoSettingsPage.CONNECTION) }
    val pageScroll = key(page) { rememberScrollState() }
    Column(Modifier.fillMaxSize()) {
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = remember {
                PaseoSettingsPage.entries.map { item ->
                    ai.antigem.ui.designsystem.DsSegmentOption(value = item, label = item.label)
                }
            },
            selected = page,
            onSelect = { page = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            equalWidth = true,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(4.dp),
            itemSpacing = 2.dp,
            itemContentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 9.dp),
            minItemHeight = 38.dp
        )
        Column(
            Modifier.weight(1f).verticalScroll(pageScroll).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            error?.takeIf(String::isNotBlank)?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            if (page == PaseoSettingsPage.CONNECTION) PaseoSection("本机连接与远程 Hosts", "自动发现本机 Daemon，或保存与切换远程 Paseo Host") {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(if (saved.mode == PaseoConnectionMode.AUTO) "当前连接：本机自动发现" else "当前连接：手动 Host", fontWeight = FontWeight.SemiBold)
                            Text(
                                if (connected) "已连接" else "未连接",
                                color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(saved.endpoint, style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { showLocalEditor = !showLocalEditor }) { Text(if (showLocalEditor) "收起配置" else "编辑连接") }
                            OutlinedButton(onClick = backend::testConnection) { Text("测试连接") }
                            OutlinedButton(onClick = backend::reconnect) { Text("重新连接") }
                        }
                    }
                }

                connectionTest?.let { result ->
                    Text(
                        result.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (result.success) {
                            true -> MaterialTheme.colorScheme.primary
                            false -> MaterialTheme.colorScheme.error
                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                if (showLocalEditor) {
                    HorizontalDivider()
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PaseoToggleButton("自动发现", mode == PaseoConnectionMode.AUTO) { mode = PaseoConnectionMode.AUTO }
                        PaseoToggleButton("手动地址", mode == PaseoConnectionMode.MANUAL) { mode = PaseoConnectionMode.MANUAL }
                    }
                    OutlinedTextField(endpoint, { endpoint = it }, Modifier.fillMaxWidth(), label = { Text("Daemon WebSocket 地址") }, singleLine = true)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PaseoToggleButton("Local Credential", auth == PaseoAuthMode.LOCAL_CREDENTIAL) { auth = PaseoAuthMode.LOCAL_CREDENTIAL }
                        PaseoToggleButton("Daemon 密码", auth == PaseoAuthMode.PASSWORD) { auth = PaseoAuthMode.PASSWORD }
                        PaseoToggleButton("本机无认证", auth == PaseoAuthMode.NONE) { auth = PaseoAuthMode.NONE }
                    }
                    if (auth == PaseoAuthMode.PASSWORD) {
                        OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Daemon 密码") }, visualTransformation = PasswordVisualTransformation())
                    }
                    if (auth == PaseoAuthMode.LOCAL_CREDENTIAL) {
                        OutlinedTextField(dataDirectory, { dataDirectory = it }, Modifier.fillMaxWidth(), label = { Text("Paseo 数据目录") })
                    }
                    localSaveError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            localSaveError = if (mode == PaseoConnectionMode.MANUAL && !isValidWsEndpoint(endpoint)) {
                                "地址必须是有效的 ws:// 或 wss:// 地址"
                            } else null
                            if (localSaveError == null) {
                                runCatching {
                                    backend.saveConnectionConfig(
                                        saved.copy(
                                            mode = mode,
                                            endpoint = endpoint.trim(),
                                            authMode = auth,
                                            dataDirectory = dataDirectory.trim(),
                                            password = password.ifBlank { saved.password }
                                        )
                                    )
                                }.onSuccess { showLocalEditor = false }.onFailure { localSaveError = it.message }
                            }
                        }) { Text("保存并连接") }
                        TextButton(onClick = { showLocalEditor = false }) { Text("取消") }
                    }
                }

                if (hosts.isNotEmpty()) {
                    HorizontalDivider()
                    hosts.forEach { host ->
                        val isSelected = selection.hostId == host.registrationId
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(host.label ?: host.targetDescription, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (isSelected) "已选择 · ${host.status}" else host.status,
                                        color = if (host.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(host.targetDescription, style = MaterialTheme.typography.bodySmall)
                                host.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(onClick = {
                                        backend.selectHost(host.registrationId)
                                        backend.refreshHosts()
                                    }) { Text(if (isSelected) "✓ 当前 Host" else "切换") }
                                    TextButton(onClick = {
                                        editingHostId = host.registrationId
                                        hostLabel = host.label.orEmpty()
                                        hostConnection = host.targetDescription
                                        hostFormError = null
                                        showHostDialog = true
                                    }) { Text("编辑") }
                                    TextButton(onClick = { backend.removeHost(host.registrationId) }) { Text("删除") }
                                }
                            }
                        }
                    }
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        editingHostId = null
                        hostLabel = ""
                        hostConnection = ""
                        hostFormError = null
                        showHostDialog = true
                    }) { Text("添加 Host") }
                    TextButton(onClick = backend::refreshHosts) { Text("刷新 Hosts") }
                }
            }

            if (page == PaseoSettingsPage.CONNECTION) PaseoSection("启动策略", "默认按需发现；开启后会在 AntiGem 启动终端环境时自动复用或拉起 Paseo Daemon") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PaseoToggleButton("发现 / 按需连接", saved.startupPolicy == PaseoStartupPolicy.DISCOVERY_ONLY) {
                        backend.setStartupPolicy(PaseoStartupPolicy.DISCOVERY_ONLY)
                    }
                    PaseoToggleButton("随 AntiGem 启动", saved.startupPolicy == PaseoStartupPolicy.MANAGED) {
                        backend.setStartupPolicy(PaseoStartupPolicy.MANAGED)
                    }
                }
                Text(
                    if (saved.startupPolicy == PaseoStartupPolicy.MANAGED) {
                        "已开启：AntiGem 启动时会优先复用已有匹配 Daemon，仅在无运行实例且未被手动停止时启动。"
                    } else {
                        "当前仅在需要时自动发现并连接，不接管或启动本机 Daemon。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (page == PaseoSettingsPage.CONNECTION) {
                key(saved.mode, saved.endpoint, saved.dataDirectory) {
                    PaseoToolsSetting(backend, connected)
                }
            }

            if (page == PaseoSettingsPage.DIAGNOSTICS) PaseoSection("连接与能力诊断", "协议版本、认证状态与 Daemon 特性") {
                Text("模式：${diagnostic?.mode ?: mode} · 地址：${diagnostic?.endpoint ?: endpoint}")
                Text("Daemon：${if (diagnostic?.daemonOnline == true) "在线" else "离线"} · 握手：${if (diagnostic?.handshakeSuccessful == true) "成功" else "未成功"} · 认证：${if (diagnostic?.authenticationSuccessful == true) "成功" else "未确认"}")
                Text("工作区：${diagnostic?.workspaceCount ?: 0} · Agent：${diagnostic?.agentCount ?: 0} · Provider：${diagnostic?.providerCount ?: 0}")
                diagnostic?.serverVersion?.let { ver ->
                    Text("服务端版本：$ver · 协议：v${diagnostic?.protocolVersion ?: "?"}", style = MaterialTheme.typography.bodySmall)
                }
                if (!diagnostic?.serverFeatures.isNullOrEmpty()) {
                    Text("特性：${diagnostic?.serverFeatures?.sorted()?.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!diagnostic?.unsupportedOperations.isNullOrEmpty()) {
                    Text("当前 Daemon 不支持：${diagnostic?.unsupportedOperations?.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                diagnostic?.error?.let { Text("原因：$it", color = MaterialTheme.colorScheme.error) }
            }

            if (page == PaseoSettingsPage.MODELS) PaseoSection("新 Agent 默认配置", "显式选择 Provider、模型和 Agent Profile") {
                PaseoChoice("Provider", providers.filter { it.available }.map { it.id }, selectedProviderId) { value ->
                    provider = value
                    model = ""
                    profile = null
                    backend.setDefaultPaseoSelection(provider, null, null)
                }
                PaseoChoice("模型", selectedProvider?.models.orEmpty().map { it.id }, model.ifBlank { profile?.model.orEmpty() }) { value ->
                    model = value
                    backend.setDefaultPaseoSelection(selectedProviderId, model, profile?.id)
                }
                PaseoChoice("Agent Profile", profiles.map { it.name }, profile?.name.orEmpty()) { name ->
                    profile = profiles.firstOrNull { it.name == name }
                    profile?.let {
                        provider = it.provider
                        model = it.model.orEmpty()
                    }
                    backend.setDefaultPaseoSelection(selectedProviderId, model, profile?.id)
                }
            }
        }
    }

    if (showHostDialog) {
        AlertDialog(
            onDismissRequest = { showHostDialog = false },
            title = { Text(if (editingHostId == null) "添加 Paseo Host" else "编辑 Paseo Host") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(hostLabel, { hostLabel = it }, label = { Text("名称（可选）") }, singleLine = true)
                    OutlinedTextField(hostConnection, { hostConnection = it }, label = { Text("连接字符串 / 地址") }, singleLine = true)
                    hostFormError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val conn = hostConnection.trim()
                    if (conn.isBlank()) {
                        hostFormError = "请输入连接地址"
                        return@TextButton
                    }
                    val targetId = editingHostId
                    if (targetId == null) {
                        backend.addHost(PaseoHostInput(connection = conn, label = hostLabel.trim().ifBlank { null }))
                    } else {
                        backend.updateHost(targetId, label = hostLabel.trim().ifBlank { null }, connection = conn)
                    }
                    showHostDialog = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showHostDialog = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun PaseoToolsSetting(backend: PaseoChatBackend, connected: Boolean) {
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun load(next: Boolean? = null) {
        busy = true
        failure = null
        try {
            enabled = backend.orchestrationEnabled(next)
        } catch (_: TimeoutCancellationException) {
            failure = "读取或保存 Paseo 工具设置超时。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: "无法读取或保存 Paseo 工具设置。"
        } finally {
            busy = false
        }
    }

    LaunchedEffect(connected) {
        enabled = null
        if (connected) load()
    }
    PaseoSection("允许 Agent 使用 Paseo 工具", "允许 Agent 跨 Provider 委派。改动在下次创建、恢复或重载会话时生效。") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (!connected) "请先连接 Daemon" else if (enabled == null) "工具状态未确认" else "注入 Paseo 工具")
            Switch(
                checked = enabled == true,
                enabled = connected && enabled != null && !busy,
                onCheckedChange = { next -> scope.launch { load(next) } }
            )
        }
        failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (connected && failure != null) TextButton(enabled = !busy, onClick = { scope.launch { load() } }) { Text("重新读取") }
    }
}

private fun isValidWsEndpoint(endpoint: String): Boolean {
    val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
    return uri.scheme in setOf("ws", "wss") && !uri.host.isNullOrBlank()
}

@Composable
private fun PaseoSection(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun PaseoToggleButton(label: String, selected: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) { Text(if (selected) "✓ $label" else label) }
}

@Composable
private fun PaseoChoice(label: String, values: List<String>, selected: String, onSelected: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        OutlinedButton(onClick = { expanded = true }, Modifier.fillMaxWidth(), enabled = values.isNotEmpty()) {
            Text("$label：${selected.ifBlank { if (values.isEmpty()) "无可用项" else "未选择" }}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            values.forEach { value ->
                DropdownMenuItem(text = { Text(value) }, onClick = { expanded = false; onSelected(value) })
            }
        }
    }
}
