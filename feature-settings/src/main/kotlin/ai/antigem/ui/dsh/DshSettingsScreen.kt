package ai.antigem.ui.dsh
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import ai.antigem.ui.settings.SettingsFormDialog
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.settings.AgentSettingsDetails
import ai.antigem.ui.settings.AgentSettingsStatusHeader
import ai.antigem.core.resources.R
import ai.antigem.ui.settings.ComponentTransferProgress
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsJoinedActionPair

/** The pages of Settings → DeepSeek DSH (each opens from the DSH row list). */
enum class DshSettingsPage(@StringRes val titleRes: Int, val subtitle: String) {
    ACCOUNT(R.string.agclio_settings_dsh_page_account, "DeepSeek 官方账号 OAuth 登录、余额与 API Key"),
    SERVER(R.string.agclio_settings_dsh_page_server, "本机 dsh 安装、运行状态与远程端点"),
    MODELS(R.string.agclio_settings_dsh_page_models, "接入 OpenAI、Anthropic、Gemini 或自定义兼容 API"),
    ENGINE(R.string.agclio_settings_dsh_page_engine, "联网搜索、子 Agent、终端与并发上限"),
    MCP(R.string.agclio_settings_dsh_page_mcp, "热管理 DSH MCP 服务器、实时状态与测试连接"),
    PLUGINS(R.string.agclio_settings_dsh_page_plugins, "管理官方/第三方插件、实验性开关与官方插件市场"),
    SKILLS(R.string.agclio_settings_dsh_page_skills, "查看 DSH 引擎提供的原生技能"),
    SCHEDULES(R.string.agclio_settings_dsh_page_schedules, "创建与管理每天、周期、单次或 Cron 定时执行任务"),
    INSTRUCTIONS(R.string.agclio_settings_dsh_page_instructions, "DSH 自己的 AGENTS.md 指令文件，属于 DSH，其他引擎读不到")
}

/** Settings → DeepSeek DSH: overview rows for account, local engine, and skills. */
@Composable
fun DshSettingsGroup(
    backend: DshChatBackend,
    cardBg: Color,
    header: (@Composable () -> Unit)? = null,
    onOpen: (DshSettingsPage) -> Unit
) {
    val runtimeStatus by backend.runtimeStatus.collectAsState()
    val accountState by backend.accountState.collectAsState()
    val connected by backend.connected.collectAsState()
    val models by backend.availableModels.collectAsState()
    val mcpServers by backend.mcpServers.collectAsState()
    val runtimeSkills by backend.runtimeSkills.collectAsState()
    val schedules by backend.schedules.collectAsState()
    val defaultPerm by backend.defaultPermissionPreset.collectAsState()

    LaunchedEffect(backend) {
        backend.refreshAccountInfo()
    }

    val accountValue: String = when (accountState.phase) {
        DshAccountManager.Phase.SIGNED_IN -> accountState.profile?.displayName ?: stringResource(R.string.agclio_settings_dsh_signed_in)
        DshAccountManager.Phase.SIGNING_IN -> stringResource(R.string.agclio_settings_dsh_signing_in)
        DshAccountManager.Phase.UNSUPPORTED -> stringResource(R.string.agclio_settings_dsh_manual_api_key)
        DshAccountManager.Phase.SIGNED_OUT -> stringResource(R.string.agclio_settings_dsh_signed_out)
        DshAccountManager.Phase.UNKNOWN -> if (connected) stringResource(R.string.agclio_settings_dsh_signed_out) else stringResource(R.string.agclio_settings_not_connected)
    }
    val accountColor: Color? = when (accountState.phase) {
        DshAccountManager.Phase.SIGNED_IN -> QuotaGreen
        DshAccountManager.Phase.SIGNING_IN -> AppColors.warning
        else -> null
    }
    val engineValue: String = when (runtimeStatus.phase) {
        DshLocalRuntime.Phase.RUNNING -> if (models.isNotEmpty()) pluralStringResource(R.plurals.agclio_settings_dsh_running_models, models.size, models.size) else stringResource(R.string.agclio_settings_dsh_running)
        DshLocalRuntime.Phase.INSTALLING -> stringResource(R.string.agclio_settings_dsh_installing)
        DshLocalRuntime.Phase.STARTING -> stringResource(R.string.agclio_settings_dsh_starting)
        DshLocalRuntime.Phase.ERROR -> stringResource(R.string.agclio_settings_dsh_start_failed)
        DshLocalRuntime.Phase.STOPPED -> if (runtimeStatus.installed) stringResource(R.string.agclio_settings_dsh_installed_stopped) else stringResource(R.string.agclio_settings_dsh_not_installed)
    }
    val engineColor: Color? = when (runtimeStatus.phase) {
        DshLocalRuntime.Phase.RUNNING -> QuotaGreen
        DshLocalRuntime.Phase.ERROR -> AppColors.danger
        DshLocalRuntime.Phase.INSTALLING, DshLocalRuntime.Phase.STARTING -> AppColors.warning
        DshLocalRuntime.Phase.STOPPED -> null
    }

    @Composable
    fun row(
        page: DshSettingsPage,
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        value: String? = null,
        valueColor: Color? = null
    ) = SettingsRowItem(
        icon = icon,
        tint = AppColors.primary,
        title = stringResource(page.titleRes),
        value = value,
        valueColor = valueColor,
        leading = if (page == DshSettingsPage.ACCOUNT) {
            @Composable {
                AgentBrandLogo(
                    agent = AgentKind.DSH,
                    size = BrandLogoSizes.Settings,
                    tone = BrandLogoTone.BrandColor
                )
            }
        } else null
    ) { onOpen(page) }

    SettingsRowList(
        cardBg = cardBg,
        header = header,
        groupLabels = listOf(stringResource(R.string.agclio_settings_dsh_account_engine_group), stringResource(R.string.agclio_settings_dsh_extensions_group)),
        groups = listOf(
            listOf(
                row(DshSettingsPage.ACCOUNT, DsRoundedIcons.Account, accountValue, accountColor),
                row(DshSettingsPage.SERVER, DsRoundedIcons.Server, engineValue, engineColor),
                row(DshSettingsPage.MODELS, DsRoundedIcons.Model),
                row(
                    DshSettingsPage.ENGINE,
                    DsRoundedIcons.Runtime,
                    value = when (defaultPerm.lowercase()) {
                        "danger-full-access" -> stringResource(R.string.agclio_settings_dsh_default_full_access)
                        "workspace-write" -> stringResource(R.string.agclio_settings_dsh_default_workspace)
                        "read-only" -> stringResource(R.string.agclio_settings_dsh_default_readonly)
                        else -> null
                    }
                ),
                row(DshSettingsPage.INSTRUCTIONS, DsRoundedIcons.File)
            ),
            listOf(
                row(
                    DshSettingsPage.MCP,
                    DsRoundedIcons.Mcp,
                    value = if (mcpServers.isNotEmpty()) stringResource(R.string.agclio_settings_dsh_mcp_connected_count, mcpServers.count { it.isConnected }, mcpServers.size) else null,
                    valueColor = if (mcpServers.any { it.isConnected }) QuotaGreen else null
                ),
                row(DshSettingsPage.PLUGINS, DsRoundedIcons.Extensions),
                row(
                    DshSettingsPage.SKILLS,
                    DsRoundedIcons.Skills,
                    value = if (runtimeSkills.isNotEmpty()) pluralStringResource(R.plurals.agclio_settings_dsh_skill_count, runtimeSkills.size, runtimeSkills.size) else null
                ),
                row(
                    DshSettingsPage.SCHEDULES,
                    DsRoundedIcons.Notifications,
                    value = when {
                        schedules.any { it.isActive } -> stringResource(R.string.agclio_settings_dsh_schedules_active, schedules.count { it.isActive })
                        schedules.isNotEmpty() -> pluralStringResource(R.plurals.agclio_settings_dsh_schedule_count, schedules.size, schedules.size)
                        else -> null
                    },
                    valueColor = if (schedules.any { it.isActive }) QuotaGreen else null
                )
            )
        )
    )
}

/** One page of Settings → DeepSeek DSH. */
@Composable
fun DshSettingsScreen(
    backend: DshChatBackend,
    page: DshSettingsPage = DshSettingsPage.ACCOUNT,
    onBack: () -> Unit = {}
) {
    when (page) {
        DshSettingsPage.ACCOUNT -> DshAccountPage(backend)
        DshSettingsPage.SERVER -> DshServerPage(backend)
        DshSettingsPage.MODELS -> DshModelsSettingsPage(backend, onBack)
        DshSettingsPage.ENGINE -> DshEngineSettingsPage(backend, onBack)
        DshSettingsPage.MCP -> DshMcpPage(backend)
        DshSettingsPage.PLUGINS -> DshPluginsPage(backend)
        DshSettingsPage.SKILLS -> DshSkillsPage(backend)
        DshSettingsPage.SCHEDULES -> DshSchedulePage(backend)
        DshSettingsPage.INSTRUCTIONS -> DshInstructionsPage(
            workspace = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
        )
    }
}

@Composable
private fun DshAccountPage(backend: DshChatBackend) {
    val context = LocalContext.current
    val runtimeStatus by backend.runtimeStatus.collectAsState()
    val accountState by backend.accountState.collectAsState()
    val connected by backend.connected.collectAsState()
    val serviceError by backend.conversationError.collectAsState()
    val models by backend.availableModels.collectAsState()
    val accountNotifications by backend.accountNotifications.collectAsState()

    var confirmSignOut by remember { mutableStateOf(false) }
    var apiKeyInput by remember { mutableStateOf("") }
    var apiKeyBusy by remember { mutableStateOf(false) }
    var apiKeyFeedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var confirmClearApiKey by remember { mutableStateOf(false) }

    LaunchedEffect(backend) {
        backend.refreshAccountInfo()
    }

    OnAppResume {
        backend.refreshAccountInfo()
    }

    AutoOpenAgentSignIn(
        attempt = accountState.attemptId,
        url = accountState.authorizeUrl,
        enabled = accountState.signingIn
    )

    val engineBusy = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING ||
        runtimeStatus.phase == DshLocalRuntime.Phase.STARTING

    SettingsPageBody {
        // 1. Official DeepSeek Account OAuth Card
        SettingsContentCard {
            AgentSettingsStatusHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agent_secondary_dsh_account),
                status = when {
                    accountState.signedIn -> listOfNotNull(
                        accountState.profile?.displayName,
                        accountState.profile?.contact?.takeIf { it != accountState.profile?.displayName }
                    ).joinToString(" · ").ifBlank { stringResource(R.string.agent_secondary_signed_in) }
                    accountState.signingIn -> stringResource(R.string.agent_secondary_dsh_waiting)
                    accountState.phase == DshAccountManager.Phase.UNSUPPORTED -> stringResource(R.string.agent_secondary_dsh_unsupported)
                    !connected && !runtimeStatus.installed -> stringResource(R.string.agent_secondary_dsh_first_login)
                    !connected -> stringResource(R.string.agent_secondary_dsh_auto_connect)
                    else -> stringResource(R.string.agent_secondary_signed_out)
                },
                statusColor = if (accountState.signedIn) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(14.dp))

            when {
                engineBusy -> {
                    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
                    if (installing) {
                        ComponentTransferProgress(label = stringResource(R.string.component_transfer_dsh))
                    } else {
                        DsLoadingRow(label = "正在启动本地 dsh 引擎…")
                    }
                    val tailLogs = runtimeStatus.recentLogs.takeLast(6)
                    if (tailLogs.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        AgentSettingsDetails("查看引擎启动日志", DsRoundedIcons.Terminal) {
                            SelectionContainer {
                                Text(
                                    text = tailLogs.joinToString("\n"),
                                    style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 8,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                accountState.signingIn -> {
                    val stageText = when (accountState.stage) {
                        DshAccountManager.SignInStage.PREPARING -> "正在向 DeepSeek 申请授权链接…"
                        DshAccountManager.SignInStage.WAITING_BROWSER -> "请在浏览器中完成 DeepSeek 登录（支持微信 / 手机号 / 密码）；若浏览器回调刷新提示授权失败，切回此处点「刷新状态」即可同步。"
                        DshAccountManager.SignInStage.FINISHING -> "正在交换授权凭据并初始化默认模型…"
                        null -> "正在登录 DeepSeek 账号…"
                    }
                    DsLoadingRow(label = stageText)
                    accountState.authorizeUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        Spacer(Modifier.height(10.dp))
                        SelectionContainer {
                            Text(
                                text = url,
                                style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    DsButton(
                        text = "刷新登录状态",
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = DsRoundedIcons.Refresh,
                        onClick = { backend.refreshAccountInfo() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    DsJoinedActionPair(
                        first = DsAction(
                            label = "重新打开授权页",
                            leadingIcon = DsRoundedIcons.External,
                            enabled = !accountState.authorizeUrl.isNullOrBlank(),
                            onClick = {
                                accountState.authorizeUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                    openAgentSignInBrowser(context, url)
                                }
                            }
                        ),
                        second = DsAction(
                            label = "取消登录",
                            leadingIcon = DsRoundedIcons.Close,
                            onClick = { backend.cancelOfficialSignIn() }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                accountState.signedIn -> {
                    val balanceSummary = formatDshBalance(accountState.balance)
                    if (balanceSummary != null) {
                        ai.antigem.ui.designsystem.DsStatusPill(
                            label = "账号余额：$balanceSummary" +
                                if (models.isNotEmpty()) " · ${models.size} 个可用模型" else "",
                            tone = DsStatusTone.SUCCESS
                        )
                        Spacer(Modifier.height(12.dp))
                    } else if (models.isNotEmpty()) {
                        ai.antigem.ui.designsystem.DsStatusPill(
                            label = "已连接 DeepSeek 官方账号 · ${models.size} 个可用模型",
                            tone = DsStatusTone.SUCCESS
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                }

                accountState.phase == DshAccountManager.Phase.UNSUPPORTED -> {
                    DsHintBanner(
                        text = "当前连接的远程 DSH 端点不支持本机回环 OAuth 登录。请在下方配置 API Key，或切回本机 DSH 引擎。",
                        tone = DsStatusTone.WARNING
                    )
                }

                else -> {
                    DsButton(
                        text = if (runtimeStatus.installed) "使用 DeepSeek 官方账号登录" else "安装引擎并登录 DeepSeek",
                        kind = DsButtonKind.PRIMARY,
                        onClick = { backend.startOfficialSignIn(autoInstallIfMissing = true) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            val errorText = accountState.error ?: serviceError.takeIf {
                runtimeStatus.installed || runtimeStatus.phase == DshLocalRuntime.Phase.ERROR
            }
            if (!errorText.isNullOrBlank() && !engineBusy) {
                Spacer(Modifier.height(12.dp))
                DsHintBanner(text = errorText, tone = DsStatusTone.DANGER)
            }
        }

        if (accountState.signedIn) {
            accountState.links?.let { links ->
                DsSettingsGroup(count = 2) { idx ->
                    if (idx == 0) {
                        DsSettingsRow(
                            title = "查看用量",
                            subtitle = "打开 DeepSeek 控制台用量页",
                            icon = DsRoundedIcons.External,
                            onClick = { openAgentSignInBrowser(context, links.usageUrl) }
                        )
                    } else {
                        DsSettingsRow(
                            title = "前往充值",
                            subtitle = "管理账号余额与账单",
                            icon = DsRoundedIcons.External,
                            onClick = { openAgentSignInBrowser(context, links.topUpUrl) }
                        )
                    }
                }
            }
        }

        // 1.5 Official DeepSeek Account Notifications (`account/getNotifications`)
        accountNotifications.forEach { notice ->
            val actionButtons = notice.actions.filter { it.targetType != "dismiss" }
            DsGroupedCard {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = notice.title.ifBlank { "DeepSeek 官方通知" },
                            style = AgclioDesign.typography.rowTitle,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = "关闭通知",
                            onClick = { backend.dismissAccountNotification(notice.id) }
                        )
                    }
                    if (notice.body.isNotBlank()) {
                        Text(
                            text = notice.body,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (actionButtons.isNotEmpty()) {
                    DsHairlineDivider()
                    actionButtons.forEachIndexed { idx, act ->
                        if (idx > 0) DsInsetDivider()
                        DsSettingsRow(
                            title = act.label,
                            icon = DsRoundedIcons.External,
                            onClick = {
                                val links = accountState.links
                                val url = act.targetUrl?.takeIf { it.isNotBlank() } ?: if (
                                    act.label.contains("充") || act.label.contains("top", ignoreCase = true)
                                ) {
                                    links?.topUpUrl
                                } else {
                                    links?.usageUrl ?: links?.topUpUrl
                                }
                                if (!url.isNullOrBlank()) {
                                    openAgentSignInBrowser(context, url)
                                }
                                backend.dismissAccountNotification(notice.id)
                            }
                        )
                    }
                }
            }
        }

        AgentSettingsDetails(
            title = stringResource(R.string.agent_secondary_dsh_key),
            subtitle = stringResource(if (connected) R.string.agent_secondary_dsh_key_optional else R.string.agent_secondary_dsh_key_connect),
            icon = DsRoundedIcons.Key
        ) {
            DsPasswordField(
                value = apiKeyInput,
                onValueChange = {
                    apiKeyInput = it
                    apiKeyFeedback = null
                },
                label = "DEEPSEEK_API_KEY",
                enabled = !apiKeyBusy,
                showDescription = stringResource(R.string.memory_manage_api_key_show),
                hideDescription = stringResource(R.string.memory_manage_api_key_hide)
            )
            Spacer(Modifier.height(12.dp))
            DsActionPair(
                secondaryLabel = "清除",
                primaryLabel = if (apiKeyBusy) "保存中…" else "保存 API Key",
                secondaryEnabled = !apiKeyBusy && connected,
                primaryEnabled = !apiKeyBusy && apiKeyInput.isNotBlank() && connected,
                onSecondary = { confirmClearApiKey = true },
                onPrimary = {
                    val key = apiKeyInput.trim()
                    apiKeyBusy = true
                    apiKeyFeedback = null
                    backend.setManualApiKey(key) { result ->
                        apiKeyBusy = false
                        apiKeyFeedback = result.fold(
                            onSuccess = {
                                apiKeyInput = ""
                                "已保存 API Key 并刷新模型目录" to true
                            },
                            onFailure = { err -> (err.message ?: "保存 API Key 失败") to false }
                        )
                    }
                }
            )
            if (!connected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.agent_secondary_dsh_key_connect),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            apiKeyFeedback?.let { (msg, ok) ->
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = msg, tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
            }
        }

        if (accountState.signedIn) {
            ai.antigem.ui.designsystem.DsDangerRow(
                label = "退出登录",
                detail = "需确认",
                onClick = { confirmSignOut = true },
            )
        }
    }

    if (confirmClearApiKey) {
        DsConfirmDialog(
            title = "清除手动 API Key？",
            message = "清除后将不再使用此处保存的 DEEPSEEK_API_KEY。",
            confirmLabel = "清除",
            dismissLabel = "取消",
            destructive = true,
            onDismiss = { confirmClearApiKey = false },
            onConfirm = {
                confirmClearApiKey = false
                apiKeyBusy = true
                apiKeyFeedback = null
                backend.clearManualApiKey { result ->
                    apiKeyBusy = false
                    apiKeyFeedback = result.fold(
                        onSuccess = { "已清除手动 API Key" to true },
                        onFailure = { err -> (err.message ?: "清除失败") to false }
                    )
                }
            }
        )
    }
    if (confirmSignOut) {
        DsConfirmDialog(
            title = "退出 DeepSeek 账号",
            message = "将清除本地 DSH 保存的 DeepSeek 官方 OAuth 凭据，之后需要重新授权登录。",
            confirmLabel = "退出登录",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                confirmSignOut = false
                backend.signOutOfficialAccount()
            },
            onDismiss = { confirmSignOut = false }
        )
    }
}

@Composable
private fun DshServerPage(backend: DshChatBackend) {
    val context = LocalContext.current
    val runtimeStatus by backend.runtimeStatus.collectAsState()
    val connected by backend.connected.collectAsState()
    val models by backend.availableModels.collectAsState()
    val remoteBaseUrl by backend.remoteBaseUrl.collectAsState()
    val remoteHostHeader by backend.remoteHostHeader.collectAsState()
    val serviceError by backend.conversationError.collectAsState()

    var showRemoteForm by remember { mutableStateOf(false) }
    var remoteUrlInput by remember(remoteBaseUrl) { mutableStateOf(remoteBaseUrl) }
    var remoteHostInput by remember(remoteHostHeader) { mutableStateOf(remoteHostHeader) }
    var headlessFastBoot by remember { mutableStateOf(DshLocalRuntime.isHeadlessFastBootEnabled(context)) }
    var disabledModules by remember { mutableStateOf(DshLocalRuntime.disabledOptionalModules(context)) }
    var startupOptionsDirty by remember { mutableStateOf(false) }

    LaunchedEffect(backend) {
        backend.probeLocalEngine()
    }

    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
    val starting = runtimeStatus.phase == DshLocalRuntime.Phase.STARTING
    val busy = installing || starting

    SettingsPageBody {
        // 1. Local Engine Status Card
        SettingsContentCard {
            AgentSettingsStatusHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agent_secondary_dsh_engine),
                status = when (runtimeStatus.phase) {
                    DshLocalRuntime.Phase.RUNNING -> stringResource(
                        if (connected) R.string.agent_secondary_dsh_connected else R.string.agent_secondary_dsh_waiting_connection
                    )
                    DshLocalRuntime.Phase.INSTALLING -> stringResource(R.string.component_transfer_dsh)
                    DshLocalRuntime.Phase.STARTING -> stringResource(R.string.agent_secondary_dsh_starting)
                    DshLocalRuntime.Phase.ERROR -> stringResource(R.string.agent_secondary_dsh_error)
                    DshLocalRuntime.Phase.STOPPED -> stringResource(
                        if (runtimeStatus.installed) R.string.agent_secondary_dsh_stopped else R.string.agent_secondary_not_installed
                    )
                },
                statusColor = when (runtimeStatus.phase) {
                    DshLocalRuntime.Phase.RUNNING -> if (connected) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
                    DshLocalRuntime.Phase.ERROR -> AppColors.danger
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            if (busy) {
                Spacer(Modifier.height(10.dp))
                if (installing) {
                    ComponentTransferProgress(label = stringResource(R.string.component_transfer_dsh))
                } else {
                    DsLoadingRow(label = "正在启动本地引擎…")
                }
                if (installing) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        runtimeStatus.recentLogs.lastOrNull()
                            ?: stringResource(R.string.component_transfer_waiting_packages),
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            val err = runtimeStatus.error ?: serviceError
            if (!err.isNullOrBlank() && !busy) {
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = err, tone = DsStatusTone.DANGER)
            }
        }

        DsSectionHeader(stringResource(R.string.agent_secondary_service_actions))
        var confirmStopEngine by remember { mutableStateOf(false) }
        DsSettingsGroup(count = 3) { index ->
            when (index) {
                0 -> AgentSettingAction(
                    title = if (runtimeStatus.installed) "更新 @deepseek-ai/dsh" else "安装 @deepseek-ai/dsh",
                    icon = DsRoundedIcons.Download,
                    enabled = !busy,
                    busy = installing,
                    onClick = { backend.installLocalEngine() }
                )
                1 -> AgentSettingAction(
                    title = if (runtimeStatus.isRunning && connected) "重启本地引擎" else "启动并连接本地引擎",
                    icon = if (runtimeStatus.isRunning && connected)
                        DsRoundedIcons.Refresh
                    else
                        DsRoundedIcons.Play,
                    enabled = !busy,
                    busy = starting,
                    onClick = {
                        if (runtimeStatus.isRunning && connected) backend.restartLocalEngine()
                        else backend.start(autoInstallIfMissing = true)
                    }
                )
                else -> AgentSettingAction(
                    title = "刷新状态与模型目录",
                    icon = DsRoundedIcons.Refresh,
                    enabled = !busy,
                    onClick = {
                        backend.probeLocalEngine()
                        backend.refreshModels()
                    }
                )
            }
        }
        DsDangerRow(
            label = "停止本地引擎",
            detail = "需确认",
            icon = DsRoundedIcons.Stop,
            enabled = !busy && (runtimeStatus.isRunning || connected),
            onClick = { confirmStopEngine = true }
        )
        if (confirmStopEngine) {
            DsConfirmDialog(
                title = "停止本地引擎？",
                message = "将断开当前本地 dsh 进程，进行中的任务会中断。",
                confirmLabel = "停止",
                dismissLabel = "取消",
                destructive = true,
                onDismiss = { confirmStopEngine = false },
                onConfirm = {
                    confirmStopEngine = false
                    backend.stop(stopLocalEngine = true)
                }
            )
        }

        val metaLines = buildList {
            runtimeStatus.runtimeId?.let { add("运行环境：$it") }
            runtimeStatus.binaryPath?.let { add("可执行文件：$it") }
            runtimeStatus.baseUrl?.let { add("回环地址：$it") }
            if (models.isNotEmpty()) add("可用模型：${models.size} 个")
        }
        if (metaLines.isNotEmpty()) {
            AgentSettingsDetails(stringResource(R.string.agclio_agent_cli_details), DsRoundedIcons.Terminal) {
                SelectionContainer {
                    Text(metaLines.joinToString("\n"), style = AgclioDesign.typography.codeInline)
                }
            }
        }

        DsSectionHeader(stringResource(R.string.agent_secondary_advanced))
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.agent_secondary_dsh_fast_boot),
                subtitle = stringResource(R.string.agent_secondary_dsh_fast_boot_detail),
                trailing = {
                    DsSwitch(
                        checked = headlessFastBoot,
                        onCheckedChange = { enabled ->
                            headlessFastBoot = enabled
                            DshLocalRuntime.setHeadlessFastBootEnabled(context, enabled)
                            if (runtimeStatus.isRunning || connected) startupOptionsDirty = true
                        }
                    )
                }
            )
        }
        AgentSettingsDetails(
            title = stringResource(R.string.agent_secondary_dsh_modules),
            subtitle = if (disabledModules.isEmpty()) stringResource(R.string.agent_secondary_dsh_modules_all)
                else stringResource(R.string.agent_secondary_dsh_modules_disabled, disabledModules.size),
            icon = DsRoundedIcons.Extensions
        ) {
            val modules = DshLocalRuntime.OptionalModule.entries
            DsSettingsGroup(modules.size) { index ->
                val module = modules[index]
                DsSettingsRow(
                    title = module.label,
                    subtitle = module.description,
                    trailing = {
                        DsSwitch(
                            checked = module !in disabledModules,
                            onCheckedChange = { enabled ->
                                DshLocalRuntime.setOptionalModuleDisabled(context, module, disabled = !enabled)
                                disabledModules = DshLocalRuntime.disabledOptionalModules(context)
                                if (runtimeStatus.isRunning || connected) startupOptionsDirty = true
                            }
                        )
                    }
                )
            }
        }

        if (startupOptionsDirty && (runtimeStatus.isRunning || connected)) {
            DsHintBanner(
                text = "启动裁剪配置已更新，重启本地 DSH 引擎后生效。",
                tone = DsStatusTone.WARNING
            )
            DsSettingsGroup(1) {
                AgentSettingAction(
                    title = "立即重启本地引擎",
                    icon = DsRoundedIcons.Refresh,
                    enabled = !busy,
                    busy = starting,
                    onClick = {
                        startupOptionsDirty = false
                        backend.restartLocalEngine()
                    }
                )
            }
        }

        DsSettingsGroup(if (remoteBaseUrl.isNotBlank()) 2 else 1) { index ->
            if (index == 0) DsSettingsRow(
                title = stringResource(R.string.settings_form_dsh_remote),
                subtitle = stringResource(
                    if (remoteBaseUrl.isNotBlank()) R.string.settings_form_dsh_remote_configured else R.string.settings_form_dsh_remote_optional
                ),
                icon = DsRoundedIcons.Network,
                showChevron = true,
                onClick = {
                    remoteUrlInput = remoteBaseUrl
                    remoteHostInput = remoteHostHeader
                    showRemoteForm = true
                }
            ) else DsSettingsRow(
                title = stringResource(R.string.settings_form_dsh_use_local),
                icon = DsRoundedIcons.Refresh,
                onClick = {
                    remoteUrlInput = ""
                    remoteHostInput = ""
                    backend.disconnectRemoteAndUseLocal()
                }
            )
        }
        if (showRemoteForm) SettingsFormDialog(
            title = stringResource(R.string.settings_form_dsh_remote),
            onDismiss = { showRemoteForm = false },
            footer = {
                DsButton(
                    text = stringResource(R.string.agy_cloud_ui_connect),
                    kind = DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = remoteUrlInput.isNotBlank(),
                    onClick = {
                        backend.connectRemote(
                            baseUrlOrLaunchUrl = remoteUrlInput.trim(),
                            hostHeader = remoteHostInput.trim().takeIf { it.isNotEmpty() }
                        )
                        showRemoteForm = false
                    }
                )
            }
        ) {
            DsPasswordField(
                value = remoteUrlInput,
                onValueChange = { remoteUrlInput = it },
                label = stringResource(R.string.settings_form_dsh_url),
                showDescription = stringResource(R.string.settings_form_show_address),
                hideDescription = stringResource(R.string.settings_form_hide_address),
                supportingText = stringResource(R.string.settings_form_dsh_url_hint),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)
            )
            DsTextField(
                value = remoteHostInput,
                onValueChange = { remoteHostInput = it },
                label = stringResource(R.string.settings_form_dsh_host_optional),
                supportingText = stringResource(R.string.settings_form_dsh_host_hint),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)
            )
        }

        // 4. Recent Logs (collapsed by default to keep the settings page scannable)
        if (runtimeStatus.recentLogs.isNotEmpty()) {
            AgentSettingsDetails(
                title = "最近引擎日志",
                subtitle = "${runtimeStatus.recentLogs.size} 条记录",
                icon = DsRoundedIcons.Terminal
            ) {
                SelectionContainer {
                    Text(
                        runtimeStatus.recentLogs.takeLast(24).joinToString("\n"),
                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

private fun formatDshBalance(balance: DshAccountBalance?): String? {
    if (balance == null) return null
    fun List<DshAccountWallet>.fmt(): String =
        filter { it.balance.isNotBlank() }.joinToString(" / ") { "${it.balance} ${it.currency}".trim() }
    val parts = buildList {
        balance.recharge.fmt().takeIf { it.isNotEmpty() }?.let { add("充值 $it") }
        balance.bonus.fmt().takeIf { it.isNotEmpty() }?.let { add("赠送 $it") }
    }
    return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
}
