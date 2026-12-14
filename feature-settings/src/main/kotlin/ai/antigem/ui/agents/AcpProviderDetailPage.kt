package ai.antigem.ui.agents

import ai.antigem.data.agent.acp.AcpAgentInstaller
import ai.antigem.data.agent.acp.AcpCatalogEntry
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpInstallState
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private data class AcpDetailRowItem(
    val title: String,
    val subtitle: String? = null,
    val icon: ImageVector,
    val enabled: Boolean = true,
    val showChevron: Boolean = true,
    val onClick: () -> Unit,
)

@Composable
internal fun AcpProviderDetailPage(
    provider: AcpProvider,
    catalogEntry: AcpCatalogEntry?,
    runningSessions: Int,
    installState: AcpInstallState?,
    cachedProbe: AcpChatBackend.Probe?,
    currentRuntime: RuntimeEnvironment,
    preferences: AcpPreferences,
    backend: AcpChatBackend,
    onBack: () -> Unit,
    onOpenAccount: (AcpProvider) -> Unit,
    onEdit: (AcpProvider) -> Unit,
    onDelete: (AcpProvider) -> Unit,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val busy = installState?.running == true
    val hasUpdate = catalogEntry != null &&
        catalogEntry.version.isNotBlank() &&
        !provider.version.isNullOrBlank() &&
        catalogEntry.version != provider.version
    var probing by remember(provider.id) { mutableStateOf(false) }
    var probeMessage by remember(provider.id) { mutableStateOf<String?>(null) }
    var probeError by remember(provider.id) { mutableStateOf<String?>(null) }

    val authSummary = when {
        cachedProbe?.authState.equals("authenticated", ignoreCase = true) ->
            cachedProbe?.accountLabel?.let { "已登录 ($it)" } ?: "已登录"
        cachedProbe?.authState.equals("unauthenticated", ignoreCase = true) -> "未登录"
        cachedProbe?.offersLogin == true -> "支持登录（当前状态未知）"
        else -> "未检测登录状态"
    }
    val versionSummary = buildList {
        when {
            hasUpdate && catalogEntry != null -> add("v${provider.version} → v${catalogEntry.version}")
            !provider.version.isNullOrBlank() -> add("v${provider.version}")
        }
        add(if (provider.managedInstallDir != null) "一键托管" else "本地 CLI")
        if (runningSessions > 0) add("$runningSessions 个活跃会话")
    }.joinToString(" · ")

    val sessions by backend.sessions.collectAsState()
    val capabilitySummary = remember(sessions, provider.id) {
        val init = sessions.values
            .filter { it.transcript.provider.id == provider.id }
            .sortedByDescending { it.connected }
            .firstNotNullOfOrNull { it.transcript.initialization }
        formatAcpCapabilitiesSummary(init)
    }

    SettingsSubPage(
        title = provider.name,
        onBack = onBack,
    ) {
        SettingsContentCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AcpAgentIcon(
                        registryId = provider.registryId,
                        name = provider.name,
                        iconUrl = provider.iconUrl ?: catalogEntry?.iconUrl,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (provider.enabled) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(QuotaGreen)
                                )
                            }
                            Text(
                                text = provider.name,
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = versionSummary,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    DsSwitch(
                        checked = provider.enabled,
                        onCheckedChange = { preferences.save(provider.copy(enabled = it)) },
                    )
                }
                DsHairlineDivider()
                Text(
                    text = "认证状态：$authSummary · 环境：${currentRuntime.id.substringAfterLast(':')}",
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (capabilitySummary != null) {
                    Text(
                        text = "协议能力：$capabilitySummary",
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (busy && installState != null) {
                    AcpInstallProgressBar(installState)
                }
                installState?.error?.let { err ->
                    DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                }
                probeMessage?.let { msg ->
                    DsHintBanner(text = msg, tone = DsStatusTone.NEUTRAL)
                }
                probeError?.let { err ->
                    DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                }
            }
        }

        DsSectionHeader("连接与账号")
        val connectionRows = buildList {
            add(
                AcpDetailRowItem(
                    title = "账号与登录",
                    subtitle = authSummary,
                    icon = DsRoundedIcons.External,
                    enabled = !busy,
                    onClick = { onOpenAccount(provider) },
                )
            )
            add(
                AcpDetailRowItem(
                    title = if (probing) "正在验证连接…" else "验证连接",
                    subtitle = "检测可执行文件、ACP 协议握手与登录状态",
                    icon = DsRoundedIcons.Refresh,
                    enabled = !probing && !busy,
                    onClick = {
                        probing = true
                        probeMessage = null
                        probeError = null
                        scope.launch {
                            try {
                                val result = backend.probe(provider)
                                val auth = result.authState
                                    ?: if (result.offersLogin) "提供登录方式，当前账号未知" else "未报告登录状态"
                                probeMessage = listOfNotNull(
                                    provider.name,
                                    result.version,
                                    "ACP v${result.protocol}",
                                    auth,
                                ).joinToString(" · ")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                probeError = failure.message ?: "ACP 连接验证失败"
                            } finally {
                                probing = false
                            }
                        }
                    },
                )
            )
            if (runningSessions > 0) {
                add(
                    AcpDetailRowItem(
                        title = "断开活跃会话",
                        subtitle = "当前有 $runningSessions 个连接中的会话",
                        icon = DsRoundedIcons.Stop,
                        showChevron = false,
                        onClick = { backend.disconnectProvider(provider.id) },
                    )
                )
            }
        }
        DsSettingsGroup(connectionRows.size) { idx ->
            val row = connectionRows[idx]
            DsSettingsRow(
                title = row.title,
                subtitle = row.subtitle,
                icon = row.icon,
                showChevron = row.showChevron,
                enabled = row.enabled,
                onClick = row.onClick,
            )
        }

        DsSectionHeader("配置与安装")
        val commandLine = provider.command.joinToString(" ").ifBlank { "未设置启动命令" }
        val envSummary = if (provider.env.isEmpty()) "未配置自定义环境变量" else "已配置 ${provider.env.size} 项环境变量"
        val configRows = buildList {
            add(
                AcpDetailRowItem(
                    title = "编辑启动命令与环境变量",
                    subtitle = "$commandLine · $envSummary",
                    icon = DsRoundedIcons.Edit,
                    onClick = { onEdit(provider) },
                )
            )
            if (catalogEntry != null && catalogEntry.supportedOnArm64) {
                add(
                    AcpDetailRowItem(
                        title = if (hasUpdate) "更新至 v${catalogEntry.version}" else "重新下载安装",
                        subtitle = if (hasUpdate) "官方目录已有新版本" else "覆盖修复当前托管安装",
                        icon = DsRoundedIcons.Download,
                        enabled = !busy,
                        onClick = { AcpAgentInstaller.install(context, catalogEntry) },
                    )
                )
            }
            catalogEntry?.website?.let { url ->
                add(
                    AcpDetailRowItem(
                        title = "打开项目主页",
                        subtitle = url,
                        icon = DsRoundedIcons.External,
                        onClick = { runCatching { uriHandler.openUri(url) } },
                    )
                )
            }
        }
        DsSettingsGroup(configRows.size) { idx ->
            val row = configRows[idx]
            DsSettingsRow(
                title = row.title,
                subtitle = row.subtitle,
                icon = row.icon,
                showChevron = row.showChevron,
                enabled = row.enabled,
                onClick = row.onClick,
            )
        }

        DsSectionHeader("管理")
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = if (provider.managedInstallDir != null) "卸载并移除" else "移除智能体",
                subtitle = if (provider.managedInstallDir != null) "删除托管文件并从列表中移除" else "仅从配置列表中移除，不删除本机 CLI",
                icon = DsRoundedIcons.Delete,
                destructive = true,
                showChevron = false,
                enabled = !busy,
                onClick = { onDelete(provider) },
            )
        }
    }
}

private fun formatAcpCapabilitiesSummary(initialization: JsonObject?): String? {
    val caps = initialization?.get("agentCapabilities") as? JsonObject ?: return null
    val sessionCaps = caps["sessionCapabilities"] as? JsonObject
    val promptCaps = caps["promptCapabilities"] as? JsonObject
    val mcpCaps = caps["mcpCapabilities"] as? JsonObject
    fun flag(obj: JsonObject?, key: String): Boolean =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull == true
    val tags = buildList {
        if (flag(caps, "loadSession") || sessionCaps?.get("resume") is JsonObject) add("会话恢复")
        if (sessionCaps?.get("fork") is JsonObject) add("分叉")
        if (sessionCaps?.get("list") is JsonObject) add("历史列表")
        if (flag(promptCaps, "image")) add("图片")
        if (flag(promptCaps, "audio")) add("音频")
        if (flag(promptCaps, "embeddedContext")) add("嵌入文本")
        if (flag(mcpCaps, "http")) add("HTTP MCP")
        if (flag(mcpCaps, "sse")) add("SSE MCP")
    }
    return tags.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
