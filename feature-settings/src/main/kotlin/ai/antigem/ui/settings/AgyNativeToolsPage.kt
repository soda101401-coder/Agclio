package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.ui.designsystem.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Native permission management; no model probe or client-defined tool registry. */
@Composable
internal fun AgyNativeToolsPage(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    var showSettings by remember { mutableStateOf(false) }
    key(runtime.id) {
        var acknowledged by remember { mutableStateOf(preferences.agyLegacyToolFilterAcknowledged(runtime.id)) }
        var confirm by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        val legacy = remember(runtime.id) { preferences.agyDisabledTools(runtime.id).sorted() }

        SettingsSubPage(
            title = stringResource(R.string.agy_native_tools_title),
            onBack = onDismiss,
            titleLeading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) }
        ) {
            DsHintBanner(text = "工具定义和执行由 AGY 管理。通过官方权限规则和 MCP 配置控制访问，不发送额外模型请求。")
            DsSettingsGroup(2) { index ->
                if (index == 0) DsSettingsRow(title = "官方权限与执行设置", showChevron = true,
                    onClick = { showSettings = true })
                else DsSettingsRow(title = "官方权限定义", icon = DsRoundedIcons.External,
                    onClick = { uri.openUri("https://antigravity.google/docs/cli-permissions") })
            }
            if (!acknowledged) {
                DsHintBanner(text = "旧版应用工具过滤已停用。若曾使用该功能，请先核对官方权限设置，再确认迁移；旧规则不会自动转换为官方权限。")
                if (legacy.isNotEmpty()) {
                    DsSectionHeader("旧版禁用工具（仅供核对）")
                    DsSettingsGroup(legacy.size) { index -> DsSettingsRow(title = legacy[index]) }
                }
                DsSettingsGroup(1) {
                    DsSettingsRow(title = "确认改用官方权限", showChevron = true,
                        onClick = { confirm = true })
                }
            }
            if (failed) DsHintBanner(text = "无法保存迁移确认，请重试。", tone = DsStatusTone.DANGER)
        }
        if (confirm) DsConfirmDialog(
            title = "确认迁移旧版工具过滤？",
            message = "当前运行环境中所有旧会话的应用自定义禁用列表将不再生效，包括未显示的历史会话规则。请先确认已在 AGY 原生权限中设置所需限制；原始旧配置仍保留供核对。",
            confirmLabel = "确认改用官方权限",
            dismissLabel = "取消",
            onDismiss = { confirm = false },
            onConfirm = {
                confirm = false
                failed = runCatching {
                    check(RuntimeEnvironments.current(context).id == runtime.id)
                    preferences.acknowledgeAgyLegacyToolFilter(runtime.id)
                    acknowledged = true
                }.isFailure
            }
        )
    }
    if (showSettings) SettingsSubPage(title = "官方权限与执行设置",
        onBack = { showSettings = false }, scrollContent = false, titleLeading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) }) {
        AgyNativeConfigScreen(AgyNativeConfigKind.SETTINGS, showAcpControls = usesNativeAgySettings())
    }
}
