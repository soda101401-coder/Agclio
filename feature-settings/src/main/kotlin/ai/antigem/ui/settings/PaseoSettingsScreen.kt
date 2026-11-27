package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.data.agent.paseo.PaseoStartupPhase
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalUriHandler

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.material3.Icon
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Hub
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.theme.AntiGemDesign

import ai.antigem.data.agent.paseo.PaseoAuthMode
import ai.antigem.data.agent.paseo.PaseoChatBackend
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoHostInput
import ai.antigem.data.agent.paseo.PaseoStartupPolicy
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.ui.Modifier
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
    val localService by backend.localService.collectAsState()
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(backend) { backend.refreshLocalService() }
    val diagnostic by backend.diagnostic.collectAsState()
    val connectionTest by backend.connectionTest.collectAsState()
    val connected by backend.connected.collectAsState()
    val startupPhase by backend.startupPhase.collectAsState()
    val startupError by backend.startupError.collectAsState()
    val toolsInjected by backend.toolsInjected.collectAsState()
    val error by backend.error.collectAsState()
    val hosts by backend.hosts.collectAsState()
    val selection = saved.selection
    val providers by backend.providers.collectAsState()
    val profiles by backend.profiles.collectAsState()
    val startupLabel = when (startupPhase) {
        PaseoStartupPhase.IDLE -> "未连接"
        PaseoStartupPhase.STARTING -> "启动中"
        PaseoStartupPhase.CONNECTING -> "连接中"
        PaseoStartupPhase.INITIALIZING -> "初始化中"
        PaseoStartupPhase.READY -> when {
            providers.none { it.available } -> "无可用 Provider"
            toolsInjected == false -> "协作工具未启用"
            toolsInjected == null -> "工具状态未确认"
            else -> "已就绪"
        }
        PaseoStartupPhase.FAILED -> "初始化失败"
    }
    val startupTone = when {
        startupPhase == PaseoStartupPhase.FAILED -> DsStatusTone.DANGER
        startupPhase == PaseoStartupPhase.READY && providers.any { it.available } && toolsInjected == true -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }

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

    var page by rememberSaveable { mutableStateOf<PaseoSettingsPage?>(null) }
    var expandedHosts by remember { mutableStateOf(emptySet<String>()) }
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = "Paseo",
                subtitle = saved.endpoint.takeIf { it.isNotBlank() },
                icon = DsRoundedIcons.Hub,
                trailing = {
                    DsStatusPill(startupLabel, tone = startupTone)
                }
            )
        }
        (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
            DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        }
        if (saved.mode == PaseoConnectionMode.AUTO) {
            DsSectionHeader(stringResource(R.string.paseo_local_service_title))
            DsSettingsGroup(2) { index ->
                if (index == 0) {
                    val version = localService.version
                    DsSettingsRow(
                        title = stringResource(when {
                            localService.installing -> R.string.paseo_local_service_installing
                            version != null -> R.string.paseo_local_service_installed
                            else -> R.string.paseo_local_service_install
                        }),
                        subtitle = when {
                            localService.installing -> localService.progress.ifBlank { localService.compatibleVersion }
                            version != null -> version
                            !localService.prerequisitesReady -> stringResource(R.string.paseo_local_service_prerequisites)
                            localService.legacyInstalled -> stringResource(R.string.paseo_local_service_legacy)
                            else -> localService.compatibleVersion
                        },
                        enabled = localService.prerequisitesReady && !localService.installing && version == null,
                        showChevron = version == null && !localService.installing,
                        onClick = backend::installLocalService
                    )
                } else {
                    DsSettingsRow(title = stringResource(R.string.paseo_local_service_source),
                        subtitle = "@getpaseo/cli", showChevron = true,
                        onClick = { uriHandler.openUri("https://www.npmjs.com/package/@getpaseo/cli") })
                }
            }
            if (localService.installing) DsLoadingRow(stringResource(R.string.paseo_local_service_installing))
            localService.error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
        DsSettingsGroup(PaseoSettingsPage.entries.size) { index ->
            val item = PaseoSettingsPage.entries[index]
            DsSettingsRow(
                title = item.label,
                icon = when (item) {
                    PaseoSettingsPage.CONNECTION -> DsRoundedIcons.Link
                    PaseoSettingsPage.MODELS -> DsRoundedIcons.Model
                    PaseoSettingsPage.DIAGNOSTICS -> DsRoundedIcons.About
                },
                showChevron = true,
                onClick = { page = item }
            )
        }
        FeatureGuideRow(title = "Paseo 使用指南", subtitle = "连接、启动与工具委派", onClick = { showGuide = true })
    }

    page?.let { currentPage ->
        SettingsSubPage(title = currentPage.label, onBack = { page = null }) {
            (startupError ?: error)?.takeIf(String::isNotBlank)?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }

            if (currentPage == PaseoSettingsPage.CONNECTION) {
                DsSectionHeader("Daemon 连接")
                DsGroupedCard {
                    DsSettingsRow(
                        title = if (saved.mode == PaseoConnectionMode.AUTO) "本机自动发现" else "手动 Host",
                        subtitle = saved.endpoint,
                        icon = DsRoundedIcons.Link,
                        trailing = {
                            DsStatusPill(startupLabel, tone = startupTone)
                        }
                    )
                    DsHairlineDivider()
                    DsSettingsRow(title = "编辑连接", icon = DsRoundedIcons.Edit, showChevron = true, onClick = {
                        mode = saved.mode
                        endpoint = saved.endpoint
                        auth = saved.authMode
                        dataDirectory = saved.dataDirectory
                        password = ""
                        localSaveError = null
                        showLocalEditor = true
                    })
                    DsHairlineDivider()
                    DsSettingsRow(title = "测试连接", icon = DsRoundedIcons.About, onClick = backend::testConnection)
                    DsHairlineDivider()
                    DsSettingsRow(title = "重新连接", icon = DsRoundedIcons.Refresh, onClick = backend::reconnect)
                }
                connectionTest?.let { result ->
                    DsHintBanner(text = result.message, tone = when (result.success) {
                        true -> DsStatusTone.SUCCESS
                        false -> DsStatusTone.DANGER
                        null -> DsStatusTone.NEUTRAL
                    })
                }

                DsSectionHeader("远程 Hosts")
                if (hosts.isEmpty()) {
                    DsEmptyState(icon = DsRoundedIcons.Hub, title = "暂无远程 Host")
                } else {
                    DsGroupedCard {
                        hosts.forEachIndexed { index, host ->
                            if (index > 0) DsHairlineDivider()
                            val isSelected = selection.hostId == host.registrationId
                            val expanded = host.registrationId in expandedHosts
                            DsDisclosureHeader(
                                title = host.label ?: host.targetDescription,
                                expanded = expanded,
                                onToggle = {
                                    expandedHosts = if (expanded) expandedHosts - host.registrationId else expandedHosts + host.registrationId
                                },
                                summary = if (isSelected) "当前 · ${host.status}" else host.status,
                                leading = { Icon(DsRoundedIcons.Hub, contentDescription = null) }
                            )
                            DsExpandableContent(expanded = expanded) {
                                Column(Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                                    Mono(host.targetDescription)
                                    host.error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                                }
                                DsSettingsRow(
                                    title = if (isSelected) "当前 Host" else "切换 Host",
                                    icon = DsRoundedIcons.Hub,
                                    trailing = if (isSelected) { { DsSelectionCheck() } } else null,
                                    enabled = !isSelected,
                                    onClick = {
                                        backend.selectHost(host.registrationId)
                                        backend.refreshHosts()
                                    }
                                )
                                DsSettingsRow(title = "编辑", icon = DsRoundedIcons.Edit, showChevron = true, onClick = {
                                    editingHostId = host.registrationId
                                    hostLabel = host.label.orEmpty()
                                    hostConnection = host.targetDescription
                                    hostFormError = null
                                    showHostDialog = true
                                })
                                DsSettingsRow(title = "删除", icon = DsRoundedIcons.Delete, destructive = true, onClick = {
                                    hostToDelete = host.registrationId to (host.label ?: host.targetDescription)
                                })
                            }
                        }
                    }
                }
                DsSettingsGroup(2) { index ->
                    if (index == 0) DsSettingsRow(title = "添加 Host", icon = DsRoundedIcons.Add, showChevron = true, onClick = {
                        editingHostId = null
                        hostLabel = ""
                        hostConnection = ""
                        hostFormError = null
                        showHostDialog = true
                    })
                    else DsSettingsRow(title = "刷新 Hosts", icon = DsRoundedIcons.Refresh, onClick = backend::refreshHosts)
                }

                DsSectionHeader("启动策略")
                SettingsContentCard {
                    SettingsSegments(
                        listOf(PaseoStartupPolicy.DISCOVERY_ONLY to "按需", PaseoStartupPolicy.MANAGED to "随应用"),
                        saved.startupPolicy, backend::setStartupPolicy
                    )
                    Text(
                        if (saved.startupPolicy == PaseoStartupPolicy.MANAGED)
                            "打开应用时启动或连接 Daemon，并提前初始化 Provider 与协作工具。"
                        else "首次使用 Paseo 时启动或连接服务；已有本机实例可直接复用。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                key(saved.mode, saved.endpoint, saved.dataDirectory) {
                    PaseoToolsSetting(backend, connected)
                }
            }

            if (currentPage == PaseoSettingsPage.DIAGNOSTICS) {
                DsSectionHeader("连接与能力诊断")
                SettingsContentCard {
                    if (diagnostic == null) {
                        DsEmptyState(icon = DsRoundedIcons.About, title = "暂无诊断信息")
                    } else {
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
            }

            if (currentPage == PaseoSettingsPage.MODELS) {
                DsSectionHeader("新 Agent 默认配置")
                DsGroupedCard {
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

    if (showLocalEditor) {
        SettingsEditor(
            title = "编辑连接",
            onBack = { showLocalEditor = false },
            canSave = mode == PaseoConnectionMode.AUTO || endpoint.isNotBlank(),
            onSave = {
                localSaveError = if (mode == PaseoConnectionMode.MANUAL && !isValidWsEndpoint(endpoint)) {
                    "地址必须是有效的 ws:// 或 wss:// 地址"
                } else null
                if (localSaveError == null) {
                    runCatching {
                        backend.saveConnectionConfig(saved.copy(
                            mode = mode,
                            endpoint = endpoint.trim(),
                            authMode = auth,
                            dataDirectory = dataDirectory.trim(),
                            password = password.ifBlank { saved.password }
                        ))
                    }.onSuccess { showLocalEditor = false }.onFailure { localSaveError = it.message }
                }
            }
        ) {
            DsSectionHeader("连接模式")
            SettingsSegments(listOf(PaseoConnectionMode.AUTO to "自动", PaseoConnectionMode.MANUAL to "手动"), mode, { mode = it })
            DsTextField(value = endpoint, onValueChange = { endpoint = it }, label = "Daemon WebSocket 地址", singleLine = true)
            DsSectionHeader("认证方式")
            SettingsSegments(listOf(
                PaseoAuthMode.LOCAL_CREDENTIAL to "本地凭据",
                PaseoAuthMode.PASSWORD to "密码",
                PaseoAuthMode.NONE to "无认证"
            ), auth, { auth = it })
            if (auth == PaseoAuthMode.PASSWORD) {
                DsPasswordField(value = password, onValueChange = { password = it }, label = "Daemon 密码",
                    showDescription = "显示密码", hideDescription = "隐藏密码")
            }
            if (auth == PaseoAuthMode.LOCAL_CREDENTIAL) {
                DsTextField(value = dataDirectory, onValueChange = { dataDirectory = it }, label = "Paseo 数据目录", singleLine = true)
            }
            localSaveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        }
    }

    if (showHostDialog) {
        SettingsEditor(
            title = if (editingHostId == null) "添加 Paseo Host" else "编辑 Paseo Host",
            onBack = { showHostDialog = false },
            canSave = hostConnection.isNotBlank(),
            onSave = {
                val conn = hostConnection.trim()
                if (conn.isBlank()) {
                    hostFormError = "请输入连接地址"
                    return@SettingsEditor
                }
                val targetId = editingHostId
                if (targetId == null) {
                    backend.addHost(PaseoHostInput(connection = conn, label = hostLabel.trim().ifBlank { null }))
                } else {
                    backend.updateHost(targetId, label = hostLabel.trim().ifBlank { null }, connection = conn)
                }
                showHostDialog = false
            }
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
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = "注入 Paseo 工具",
            subtitle = if (!connected) "请先连接 Daemon" else if (busy) "正在读取或保存" else if (enabled == null) "工具状态未确认" else "跨 Provider 委派，下次创建、恢复或重载会话生效",
            trailing = {
                DsSwitch(checked = enabled == true, enabled = connected && enabled != null && !busy,
                    onCheckedChange = { next -> scope.launch { load(next) } })
            }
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

private fun isValidWsEndpoint(endpoint: String): Boolean {
    val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
    return uri.scheme in setOf("ws", "wss") && !uri.host.isNullOrBlank()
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
