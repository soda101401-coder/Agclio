package ai.antigem.ui.settings

import ai.antigem.theme.AntiGemDesign

import ai.antigem.data.agent.paseo.PaseoAuthMode
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoHostInput
import ai.antigem.data.agent.paseo.PaseoStartupPolicy
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    var hostToDelete by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showGuide by remember { mutableStateOf(false) }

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
        DsSlidingSelector(
            options = remember {
                PaseoSettingsPage.entries.map { item ->
                    DsSegmentOption(value = item, label = item.label)
                }
            },
            selected = page,
            onSelect = { page = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            equalWidth = true,
            contentPadding = PaddingValues(4.dp),
            itemSpacing = 2.dp,
            itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
            minItemHeight = 38.dp
        )
        Column(
            Modifier.weight(1f).bouncyVerticalScroll(pageScroll).padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            error?.takeIf(String::isNotBlank)?.let {
                DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER)
            }

            if (page == PaseoSettingsPage.CONNECTION) {
                PaseoSection("本机连接与远程 Hosts", "自动发现本机 Daemon，或保存与切换远程 Paseo Host") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (saved.mode == PaseoConnectionMode.AUTO) "本机自动发现" else "手动 Host",
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        DsStatusPill(
                            label = if (connected) "已连接" else "未连接",
                            tone = if (connected) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                        )
                    }
                    Mono(saved.endpoint)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = if (showLocalEditor) "收起配置" else "编辑连接",
                            onClick = { showLocalEditor = !showLocalEditor },
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 38.dp
                        )
                        DsButton(
                            text = "测试连接",
                            onClick = backend::testConnection,
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 38.dp
                        )
                        DsButton(
                            text = "重新连接",
                            onClick = backend::reconnect,
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 38.dp
                        )
                    }

                    connectionTest?.let { result ->
                        DsHintBanner(
                            text = result.message,
                            icon = Icons.Outlined.Info,
                            tone = when (result.success) {
                                true -> DsStatusTone.SUCCESS
                                false -> DsStatusTone.DANGER
                                null -> DsStatusTone.NEUTRAL
                            }
                        )
                    }

                    if (showLocalEditor) {
                        DsHairlineDivider()
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DsPresetChip("自动发现", mode == PaseoConnectionMode.AUTO, onClick = { mode = PaseoConnectionMode.AUTO })
                            DsPresetChip("手动地址", mode == PaseoConnectionMode.MANUAL, onClick = { mode = PaseoConnectionMode.MANUAL })
                        }
                        DsTextField(
                            value = endpoint,
                            onValueChange = { endpoint = it },
                            label = "Daemon WebSocket 地址",
                            singleLine = true
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DsPresetChip("Local Credential", auth == PaseoAuthMode.LOCAL_CREDENTIAL, onClick = { auth = PaseoAuthMode.LOCAL_CREDENTIAL })
                            DsPresetChip("Daemon 密码", auth == PaseoAuthMode.PASSWORD, onClick = { auth = PaseoAuthMode.PASSWORD })
                            DsPresetChip("本机无认证", auth == PaseoAuthMode.NONE, onClick = { auth = PaseoAuthMode.NONE })
                        }
                        if (auth == PaseoAuthMode.PASSWORD) {
                            DsPasswordField(
                                value = password,
                                onValueChange = { password = it },
                                label = "Daemon 密码",
                                showDescription = "显示密码",
                                hideDescription = "隐藏密码"
                            )
                        }
                        if (auth == PaseoAuthMode.LOCAL_CREDENTIAL) {
                            DsTextField(
                                value = dataDirectory,
                                onValueChange = { dataDirectory = it },
                                label = "Paseo 数据目录",
                                singleLine = true
                            )
                        }
                        localSaveError?.let {
                            DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DsButton(
                                text = "保存并连接",
                                onClick = {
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
                                }
                            )
                            DsButton(
                                text = "取消",
                                onClick = { showLocalEditor = false },
                                kind = DsButtonKind.TEXT
                            )
                        }
                    }

                    if (hosts.isNotEmpty()) {
                        DsHairlineDivider()
                        hosts.forEach { host ->
                            val isSelected = selection.hostId == host.registrationId
                            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(host.label ?: host.targetDescription, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    DsStatusPill(
                                        label = if (isSelected) "已选择 · ${host.status}" else host.status,
                                        tone = if (isSelected) DsStatusTone.SUCCESS else if (host.enabled) DsStatusTone.NEUTRAL else DsStatusTone.WARNING
                                    )
                                }
                                Text(host.targetDescription, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                host.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    DsButton(
                                        text = if (isSelected) "当前 Host" else "切换",
                                        kind = if (isSelected) DsButtonKind.SECONDARY else DsButtonKind.OUTLINE,
                                        minHeight = 36.dp,
                                        onClick = {
                                            backend.selectHost(host.registrationId)
                                            backend.refreshHosts()
                                        }
                                    )
                                    DsButton(
                                        text = "编辑",
                                        kind = DsButtonKind.TEXT,
                                        minHeight = 36.dp,
                                        onClick = {
                                            editingHostId = host.registrationId
                                            hostLabel = host.label.orEmpty()
                                            hostConnection = host.targetDescription
                                            hostFormError = null
                                            showHostDialog = true
                                        }
                                    )
                                    DsButton(
                                        text = "删除",
                                        kind = DsButtonKind.TEXT,
                                        contentColor = MaterialTheme.colorScheme.error,
                                        minHeight = 36.dp,
                                        onClick = { hostToDelete = host.registrationId to (host.label ?: host.targetDescription) }
                                    )
                                }
                            }
                            DsHairlineDivider()
                        }
                    }

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DsButton(
                            text = "添加 Host",
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 38.dp,
                            onClick = {
                                editingHostId = null
                                hostLabel = ""
                                hostConnection = ""
                                hostFormError = null
                                showHostDialog = true
                            }
                        )
                        DsButton(
                            text = "刷新 Hosts",
                            kind = DsButtonKind.TEXT,
                            minHeight = 38.dp,
                            onClick = backend::refreshHosts
                        )
                    }
                }

                PaseoSection("启动策略", "控制 Agclio 是否自动拉起本机 Paseo Daemon") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DsPresetChip("发现 / 按需连接", saved.startupPolicy == PaseoStartupPolicy.DISCOVERY_ONLY, onClick = {
                            backend.setStartupPolicy(PaseoStartupPolicy.DISCOVERY_ONLY)
                        })
                        DsPresetChip("随 Agclio 启动", saved.startupPolicy == PaseoStartupPolicy.MANAGED, onClick = {
                            backend.setStartupPolicy(PaseoStartupPolicy.MANAGED)
                        })
                    }
                    if (saved.startupPolicy == PaseoStartupPolicy.MANAGED) {
                        DsHintBanner(
                            text = "已开启托管启动：Agclio 启动终端环境时将优先复用匹配 Daemon，无运行实例且未被手动停止时自动拉起后台进程。",
                            icon = Icons.Outlined.WarningAmber,
                            tone = DsStatusTone.WARNING
                        )
                    } else {
                        Hint("仅在需要时自动发现并连接已有 Daemon，不会接管或自动启动本机进程。")
                    }
                }

                key(saved.mode, saved.endpoint, saved.dataDirectory) {
                    PaseoToolsSetting(backend, connected)
                }

                FeatureGuideRow(
                    title = "Paseo 使用指南",
                    subtitle = "连接模式、启动策略与跨 Provider 工具委派说明",
                    onClick = { showGuide = true }
                )
            }

            if (page == PaseoSettingsPage.DIAGNOSTICS) {
                PaseoSection("连接与能力诊断", "协议版本、认证状态与 Daemon 特性") {
                    Text("模式：${diagnostic?.mode ?: mode} · 地址：${diagnostic?.endpoint ?: endpoint}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Daemon：${if (diagnostic?.daemonOnline == true) "在线" else "离线"} · 握手：${if (diagnostic?.handshakeSuccessful == true) "成功" else "未成功"} · 认证：${if (diagnostic?.authenticationSuccessful == true) "成功" else "未确认"}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text("工作区：${diagnostic?.workspaceCount ?: 0} · Agent：${diagnostic?.agentCount ?: 0} · Provider：${diagnostic?.providerCount ?: 0}", style = MaterialTheme.typography.bodyMedium)
                    diagnostic?.serverVersion?.let { ver ->
                        Text("服务端版本：$ver · 协议：v${diagnostic?.protocolVersion ?: "?"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!diagnostic?.serverFeatures.isNullOrEmpty()) {
                        Text("特性：${diagnostic?.serverFeatures?.sorted()?.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!diagnostic?.unsupportedOperations.isNullOrEmpty()) {
                        DsHintBanner(
                            text = "当前 Daemon 不支持：${diagnostic?.unsupportedOperations?.joinToString(", ")}",
                            icon = Icons.Outlined.WarningAmber,
                            tone = DsStatusTone.WARNING
                        )
                    }
                    diagnostic?.error?.let {
                        DsHintBanner(text = "原因：$it", icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER)
                    }
                }
            }

            if (page == PaseoSettingsPage.MODELS) {
                PaseoSection("新 Agent 默认配置", "显式选择 Provider、模型和 Agent Profile") {
                    PaseoChoice("Provider", providers.filter { it.available }.map { it.id }, selectedProviderId) { value ->
                        provider = value
                        model = ""
                        profile = null
                        backend.setDefaultPaseoSelection(provider, null, null)
                    }
                    DsHairlineDivider()
                    PaseoChoice("模型", selectedProvider?.models.orEmpty().map { it.id }, model.ifBlank { profile?.model.orEmpty() }) { value ->
                        model = value
                        backend.setDefaultPaseoSelection(selectedProviderId, model, profile?.id)
                    }
                    DsHairlineDivider()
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
    }

    if (showHostDialog) {
        DsConfirmDialog(
            title = if (editingHostId == null) "添加 Paseo Host" else "编辑 Paseo Host",
            confirmLabel = "保存",
            dismissLabel = "取消",
            onConfirm = {
                val conn = hostConnection.trim()
                if (conn.isBlank()) {
                    hostFormError = "请输入连接地址"
                    return@DsConfirmDialog
                }
                val targetId = editingHostId
                if (targetId == null) {
                    backend.addHost(PaseoHostInput(connection = conn, label = hostLabel.trim().ifBlank { null }))
                } else {
                    backend.updateHost(targetId, label = hostLabel.trim().ifBlank { null }, connection = conn)
                }
                showHostDialog = false
            },
            onDismiss = { showHostDialog = false }
        ) {
            DsTextField(value = hostLabel, onValueChange = { hostLabel = it }, label = "名称（可选）", singleLine = true)
            DsTextField(value = hostConnection, onValueChange = { hostConnection = it; hostFormError = null }, label = "连接字符串 / 地址", singleLine = true, isError = hostFormError != null, supportingText = hostFormError)
        }
    }

    hostToDelete?.let { (id, label) ->
        DsConfirmDialog(
            title = "删除 Paseo Host？",
            message = "将从本机移除「$label」。此操作不会停止远程 Daemon。",
            confirmLabel = "删除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                backend.removeHost(id)
                hostToDelete = null
            },
            onDismiss = { hostToDelete = null }
        )
    }

    if (showGuide) {
        FeatureGuideDialog(title = "Paseo 使用指南", onDismiss = { showGuide = false }) {
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("连接与认证", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("• 本机自动发现会读取 Paseo 数据目录中的本地凭据并连接本机 Daemon。")
                    Hint("• 手动地址支持 ws:// 或 wss://，可配合 Daemon 密码连接远程主机，也可在 Hosts 列表中保存多个目标。")
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("启动策略差异", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("• 发现 / 按需连接（默认）：只检测并连接已经运行的 Daemon，不主动拉起进程。")
                    Hint("• 随 Agclio 启动：在终端环境启动时自动复用匹配 Daemon；若无运行实例且未被手动停止，则自动启动。")
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Paseo 工具委派", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("开启「注入 Paseo 工具」后，Agent 可以跨 Provider 委派任务。修改将在下次新建、恢复或重载会话时生效。")
                }
            }
        }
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (!connected) "请先连接 Daemon" else if (enabled == null) "工具状态未确认" else "注入 Paseo 工具")
            DsSwitch(
                checked = enabled == true,
                enabled = connected && enabled != null && !busy,
                onCheckedChange = { next -> scope.launch { load(next) } }
            )
        }
        failure?.let {
            DsHintBanner(
                text = it,
                icon = Icons.Outlined.ErrorOutline,
                tone = DsStatusTone.DANGER,
                actionLabel = if (connected && !busy) "重新读取" else null,
                onAction = if (connected && !busy) { { scope.launch { load() } } } else null
            )
        }
    }
}

private fun isValidWsEndpoint(endpoint: String): Boolean {
    val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
    return uri.scheme in setOf("ws", "wss") && !uri.host.isNullOrBlank()
}

@Composable
private fun PaseoSection(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    DsGroupedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = AntiGemDesign.typography.rowTitle)
            if (subtitle.isNotBlank()) Text(subtitle, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun PaseoChoice(label: String, values: List<String>, selected: String, onSelected: (String) -> Unit) {
    val options = remember(values) { values.map { DsSegmentOption(value = it, label = it) } }
    DsAnchoredChoiceRow(
        title = label,
        options = options,
        selected = selected,
        onSelect = onSelected
    )
}
