package ai.antigem.ui.dsh

import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshConnectorButton
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DshPluginMarketTab(
    marketQuery: String,
    onMarketQueryChange: (String) -> Unit,
    marketLoading: Boolean,
    marketIndexes: List<DshMarketIndexSummary>,
    marketPlugins: List<DshMarketPlugin>,
    busyName: String?,
    onSearch: () -> Unit,
    onInstallPlugin: (DshMarketPlugin) -> Unit,
    onUpdatePlugin: (DshMarketPlugin, String) -> Unit
) {
    // Official Plugin Market tab
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsTextField(
            value = marketQuery,
            onValueChange = onMarketQueryChange,
            placeholder = "搜索插件名称或关键词",
            modifier = Modifier.weight(1f)
        )
        DsButton(
            text = "搜索",
            leadingIcon = DsRoundedIcons.Search,
            enabled = !marketLoading,
            onClick = onSearch
        )
    }

    if (marketLoading) {
        DsLoadingRow("正在加载官方插件市场…")
    } else if (marketPlugins.isEmpty()) {
        DsEmptyState(
            icon = DsRoundedIcons.Store,
            title = if (marketIndexes.isEmpty()) "未配置市场索引源" else "未找到匹配插件",
            subtitle = if (marketIndexes.isEmpty()) "仍可通过「已安装 › 安装插件」直接输入 npm 包名或 Git 地址安装。" else "换个关键词试试，或直接输入包名安装。"
        )
    } else {
        marketPlugins.forEach { plugin ->
            val isBusy = busyName == plugin.name
            val isInstalled = plugin.installationStatus == "installed" || plugin.installationStatus == "provided"
            val latestVersion = plugin.latestVersion?.takeIf { it.isNotBlank() }
            val installedVersion = plugin.installedVersion?.takeIf { it.isNotBlank() }
            val updateTarget = latestVersion?.takeIf { isInstalled && it != installedVersion }
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                plugin.displayTitle,
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            plugin.latestVersion?.takeIf { it.isNotBlank() }?.let { v ->
                                DsStatusPill(label = "v$v", tone = DsStatusTone.NEUTRAL)
                            }
                            if (isInstalled) {
                                val installedLabel = installedVersion?.let { "已安装 v$it" } ?: "已安装"
                                DsStatusPill(label = installedLabel, tone = DsStatusTone.SUCCESS)
                            }
                            if (updateTarget != null) {
                                DsStatusPill(label = "可更新", tone = DsStatusTone.WARNING)
                            }
                        }
                        Text(
                            plugin.name,
                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        plugin.description?.takeIf { it.isNotBlank() }?.let { desc ->
                            Text(desc, style = AgclioDesign.typography.rowSubtitle)
                        }
                    }
                    if (!isInstalled) {
                        DsButton(
                            text = if (isBusy) "安装中…" else "安装",
                            leadingIcon = DsRoundedIcons.Download,
                            enabled = !isBusy && plugin.compatible,
                            onClick = { onInstallPlugin(plugin) }
                        )
                    } else if (updateTarget != null) {
                        DsButton(
                            text = if (isBusy) "更新中…" else "更新到 v$updateTarget",
                            leadingIcon = DsRoundedIcons.Refresh,
                            enabled = !isBusy && plugin.compatible,
                            onClick = { onUpdatePlugin(plugin, updateTarget) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DshBundleCard(
    bundle: DshPluginBundle,
    busy: Boolean,
    connectorAccount: DshConnectorAccount? = null,
    connectorBusy: Boolean = false,
    onConnectorButton: (DshConnectorAccount, DshConnectorButton) -> Unit = { _, _ -> },
    onToggle: (Boolean) -> Unit,
    onRemove: (() -> Unit)?,
    latestVersion: String? = null,
    onUpdate: ((String) -> Unit)? = null
) {
    val readableError = bundle.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
        when (err) {
            "unsupported-platform" -> "当前平台不支持此插件"
            "missing-dependency" -> "缺少运行依赖"
            else -> err
        }
    }
    val account = connectorAccount
    val hasMenuActions = !account?.buttons.isNullOrEmpty() ||
        (latestVersion != null && onUpdate != null) ||
        onRemove != null
    ai.antigem.ui.designsystem.DsObjectCard(
        title = bundle.displayTitle,
        meta = buildString {
            append(bundle.name)
            bundle.version?.takeIf { it.isNotBlank() }?.let { append(" · v").append(it) }
            if (bundle.official) append(" · 官方")
            if (bundle.enabled) append(" · 已启用") else append(" · 已停用")
        },
        menuLabel = "插件操作",
        checked = bundle.enabled,
        onCheckedChange = { next -> if (!busy && bundle.readOnlyReason == null) onToggle(next) },
        menu = if (hasMenuActions) {
            {
                account?.buttons?.forEach { button ->
                    val buttonEnabled = !connectorBusy && when (button.commandKind) {
                        "open" -> !account.operation?.authorizationUrl.isNullOrBlank()
                        "cancel" -> account.operation != null
                        else -> true
                    }
                    val leading = when (button.commandKind) {
                        "open" -> DsRoundedIcons.External
                        "cancel" -> DsRoundedIcons.Close
                        "start" -> DsRoundedIcons.Link
                        else -> null
                    }
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text(button.label) },
                        leadingIcon = leading?.let { icon -> { Icon(icon, null) } },
                        enabled = buttonEnabled,
                        onClick = { onConnectorButton(account, button) },
                    )
                }
                if (latestVersion != null && onUpdate != null) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text("更新到 v$latestVersion") },
                        leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                        enabled = !busy,
                        onClick = { onUpdate.invoke(latestVersion) },
                    )
                }
                if (onRemove != null) {
                    ai.antigem.ui.designsystem.DsActionItem(
                        text = { Text("卸载") },
                        leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                        destructive = true,
                        enabled = !busy,
                        onClick = onRemove,
                    )
                }
            }
        } else null,
        footer = {
            readableError?.let { err ->
                Text(err, style = AgclioDesign.typography.rowSubtitle, color = AppColors.danger)
            }
            bundle.readOnlyReason?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            bundle.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = AgclioDesign.typography.rowSubtitle)
            }
            account?.let { acc ->
                Text(
                    text = "连接器账号 · " + (acc.badge?.takeIf { it.isNotBlank() } ?: connectorPhaseLabel(acc.phase)),
                    style = MaterialTheme.typography.labelLarge,
                )
                listOfNotNull(acc.statusText, acc.detail, acc.noticeText, acc.failureText)
                    .filter { it.isNotBlank() }
                    .forEach { line ->
                        Text(
                            text = line,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = if (line == acc.failureText) AppColors.danger else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
            }
        },
    )
}

private fun connectorPhaseLabel(phase: String): String = when (phase) {
    "connected" -> "已连接"
    "connecting" -> "连接中"
    "checking" -> "检查中"
    "unavailable" -> "不可用"
    "disconnected" -> "未连接"
    else -> phase
}

private val CONNECTOR_LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

internal fun openConnectorAuthorizationUrl(context: Context, rawUrl: String): String? {
    val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return "授权链接格式无效"
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val allowed = scheme == "https" || (scheme == "http" && host != null && host in CONNECTOR_LOOPBACK_HOSTS)
    if (!allowed) return "不支持的授权链接协议"
    return runCatching {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        null
    }.getOrElse { err ->
        err.message ?: "无法打开系统浏览器完成授权"
    }
}

@Composable
internal fun DshInstallPluginDialog(
    registries: DshPluginRegistries,
    onDismiss: () -> Unit,
    onInstall: (spec: String, registry: String?) -> Unit
) {
    var spec by remember { mutableStateOf("") }
    var regTab by remember { mutableIntStateOf(0) } // 0: mirror, 1: official, 2: default

    DsConfirmDialog(
        title = "安装 DSH 插件",
        confirmLabel = "安装",
        dismissLabel = "取消",
        confirmEnabled = spec.trim().isNotEmpty(),
        onConfirm = {
            val reg = when (regTab) {
                0 -> registries.mirror
                1 -> registries.official
                else -> null
            }
            onInstall(spec.trim(), reg)
        },
        onDismiss = onDismiss
    ) {
        DsTextField(
            value = spec,
            onValueChange = { spec = it },
            label = "npm 包名或 Git 地址",
            placeholder = "例如 @scope/dsh-plugin 或 github:user/repo"
        )
        Text("安装源", style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(0, "国内镜像"),
                DsSegmentOption(1, "npm 官方"),
                DsSegmentOption(2, "引擎默认")
            ),
            selected = regTab,
            onSelect = { regTab = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
    }
}
