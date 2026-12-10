package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshAccountManager
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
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
import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The pages of Settings → DeepSeek DSH (each opens from the DSH row list). */
enum class DshSettingsPage(val title: String, val subtitle: String) {
    ACCOUNT("账号与登录", "DeepSeek 官方账号 OAuth 登录、余额与 API Key"),
    SERVER("引擎与连接", "本机 dsh 安装、运行状态与远程端点"),
    MODELS("模型与提供方", "接入 OpenAI、Anthropic、Gemini 或自定义兼容 API"),
    ENGINE("引擎与运行参数", "联网搜索、子 Agent、终端与并发上限"),
    MCP("MCP 服务器", "热管理 DSH MCP 服务器、实时状态与测试连接"),
    PLUGINS("插件与市场", "管理官方/第三方插件、实验性开关与官方插件市场"),
    SKILLS("技能", "管理 DSH 运行时技能与 ~/.dsh/skills/ 本地技能"),
    SCHEDULES("定时任务", "创建与管理每天、周期、单次或 Cron 定时执行任务")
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
        DshAccountManager.Phase.SIGNED_IN -> accountState.profile?.displayName ?: "已登录"
        DshAccountManager.Phase.SIGNING_IN -> "登录中…"
        DshAccountManager.Phase.UNSUPPORTED -> "手动 API Key"
        DshAccountManager.Phase.SIGNED_OUT -> "未登录"
        DshAccountManager.Phase.UNKNOWN -> if (connected) "未登录" else "未连接"
    }
    val accountColor: Color? = when (accountState.phase) {
        DshAccountManager.Phase.SIGNED_IN -> QuotaGreen
        DshAccountManager.Phase.SIGNING_IN -> AppColors.warning
        else -> null
    }
    val engineValue: String = when (runtimeStatus.phase) {
        DshLocalRuntime.Phase.RUNNING -> if (models.isNotEmpty()) "运行中 · ${models.size} 个模型" else "运行中"
        DshLocalRuntime.Phase.INSTALLING -> "安装中…"
        DshLocalRuntime.Phase.STARTING -> "启动中…"
        DshLocalRuntime.Phase.ERROR -> "启动异常"
        DshLocalRuntime.Phase.STOPPED -> if (runtimeStatus.installed) "已安装 · 未启动" else "未安装"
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
        title = page.title,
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
        groupLabels = listOf("账号与引擎", "扩展"),
        groups = listOf(
            listOf(
                row(DshSettingsPage.ACCOUNT, DsRoundedIcons.Account, accountValue, accountColor),
                row(DshSettingsPage.SERVER, DsRoundedIcons.Server, engineValue, engineColor),
                row(DshSettingsPage.MODELS, DsRoundedIcons.Model),
                row(
                    DshSettingsPage.ENGINE,
                    DsRoundedIcons.Runtime,
                    value = when (defaultPerm.lowercase()) {
                        "danger-full-access" -> "默认：完全访问"
                        "workspace-write" -> "默认：工作区可写"
                        "read-only" -> "默认：只读"
                        else -> null
                    }
                )
            ),
            listOf(
                row(
                    DshSettingsPage.MCP,
                    DsRoundedIcons.Mcp,
                    value = if (mcpServers.isNotEmpty()) "${mcpServers.count { it.isConnected }}/${mcpServers.size} 已连接" else null,
                    valueColor = if (mcpServers.any { it.isConnected }) QuotaGreen else null
                ),
                row(DshSettingsPage.PLUGINS, DsRoundedIcons.Extensions),
                row(
                    DshSettingsPage.SKILLS,
                    DsRoundedIcons.Skills,
                    value = if (runtimeSkills.isNotEmpty()) "${runtimeSkills.size} 项" else null
                ),
                row(
                    DshSettingsPage.SCHEDULES,
                    DsRoundedIcons.Notifications,
                    value = when {
                        schedules.any { it.isActive } -> "${schedules.count { it.isActive }} 个启用"
                        schedules.isNotEmpty() -> "${schedules.size} 项"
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

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        // 1. Official DeepSeek Account OAuth Card
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgentBrandLogo(
                    agent = AgentKind.DSH,
                    size = BrandLogoSizes.Detail,
                    tone = BrandLogoTone.BrandColor,
                    contentDescription = "DeepSeek DSH"
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("DeepSeek 官方账号", style = AntiGemDesign.typography.rowTitle)
                    val subtitle = when {
                        accountState.signedIn -> listOfNotNull(
                            accountState.profile?.displayName,
                            accountState.profile?.contact?.takeIf { it != accountState.profile?.displayName }
                        ).joinToString(" · ").ifBlank { "已通过官方 OAuth 登录" }
                        accountState.signingIn -> "正在等待浏览器完成官方登录…"
                        accountState.phase == DshAccountManager.Phase.UNSUPPORTED -> "当前端点不支持官方 OAuth，请使用下方 API Key"
                        !connected && !runtimeStatus.installed -> "首次登录将自动安装并启动本地 dsh 引擎"
                        !connected -> "点击登录将自动连接本地 dsh 引擎"
                        else -> "支持微信、手机号或密码登录，无需手动配置 API Key"
                    }
                    Text(
                        subtitle,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = if (accountState.signedIn) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            when {
                engineBusy -> {
                    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
                    DsLoadingRow(
                        label = if (installing)
                            "正在安装 DeepSeek Harness (@deepseek-ai/dsh)…"
                        else
                            "正在启动本地 dsh 引擎…"
                    )
                    if (installing) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "首次安装需下载约 200 个依赖包（~260 MB），已优先尝试 pnpm 并发下载；下方实时显示下载进度。",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val tailLogs = runtimeStatus.recentLogs.takeLast(6)
                    if (tailLogs.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        SelectionContainer {
                            Text(
                                text = tailLogs.joinToString("\n"),
                                style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 8,
                                overflow = TextOverflow.Ellipsis
                            )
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
                                style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DsButton(
                            text = "刷新状态",
                            kind = DsButtonKind.PRIMARY,
                            leadingIcon = DsRoundedIcons.Refresh,
                            onClick = { backend.refreshAccountInfo() },
                            modifier = Modifier.weight(1f)
                        )
                        DsButton(
                            text = "重新打开",
                            kind = DsButtonKind.SECONDARY,
                            leadingIcon = DsRoundedIcons.External,
                            enabled = !accountState.authorizeUrl.isNullOrBlank(),
                            onClick = {
                                accountState.authorizeUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                    openAgentSignInBrowser(context, url)
                                }
                            }
                        )
                        DsButton(
                            text = "取消",
                            kind = DsButtonKind.SECONDARY,
                            onClick = { backend.cancelOfficialSignIn() }
                        )
                    }
                }

                accountState.signedIn -> {
                    val balanceSummary = formatDshBalance(accountState.balance)
                    if (balanceSummary != null) {
                        DsHintBanner(
                            text = "账号余额：$balanceSummary" +
                                if (models.isNotEmpty()) " · 已加载 ${models.size} 个可用模型" else "",
                            tone = DsStatusTone.SUCCESS
                        )
                        Spacer(Modifier.height(12.dp))
                    } else if (models.isNotEmpty()) {
                        DsHintBanner(
                            text = "已连接 DeepSeek 官方账号 · 已加载 ${models.size} 个可用模型",
                            tone = DsStatusTone.SUCCESS
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DsButton(
                            text = "刷新账号与模型",
                            kind = DsButtonKind.SECONDARY,
                            leadingIcon = DsRoundedIcons.Refresh,
                            onClick = { backend.refreshAccountInfo() },
                            modifier = Modifier.weight(1f)
                        )
                        DsButton(
                            text = "退出登录",
                            kind = DsButtonKind.DANGER,
                            leadingIcon = DsRoundedIcons.Logout,
                            onClick = { confirmSignOut = true }
                        )
                    }

                    accountState.links?.let { links ->
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DsButton(
                                text = "查看用量",
                                kind = DsButtonKind.TEXT,
                                leadingIcon = DsRoundedIcons.External,
                                onClick = { openAgentSignInBrowser(context, links.usageUrl) },
                                modifier = Modifier.weight(1f)
                            )
                            DsButton(
                                text = "前往充值",
                                kind = DsButtonKind.TEXT,
                                leadingIcon = DsRoundedIcons.External,
                                onClick = { openAgentSignInBrowser(context, links.topUpUrl) },
                                modifier = Modifier.weight(1f)
                            )
                        }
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

            val errorText = accountState.error ?: serviceError
            if (!errorText.isNullOrBlank() && !engineBusy) {
                Spacer(Modifier.height(12.dp))
                DsHintBanner(text = errorText, tone = DsStatusTone.DANGER)
            }
        }

        // 1.5 Official DeepSeek Account Notifications (`account/getNotifications`)
        accountNotifications.forEach { notice ->
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = notice.title.ifBlank { "DeepSeek 官方通知" },
                        style = AntiGemDesign.typography.rowTitle,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    DsButton(
                        text = "关闭",
                        kind = DsButtonKind.TEXT,
                        onClick = { backend.dismissAccountNotification(notice.id) }
                    )
                }
                if (notice.body.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = notice.body,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val actionButtons = notice.actions.filter { it.targetType != "dismiss" }
                if (actionButtons.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        actionButtons.forEach { act ->
                            DsButton(
                                text = act.label,
                                kind = if (act.isPrimary) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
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
        }

        // 2. Optional Manual API Key Fallback Card
        SettingsContentCard {
            Text("手动配置 DeepSeek API Key（可选）", style = AntiGemDesign.typography.rowTitle)
            Spacer(Modifier.height(4.dp))
            Text(
                "通常无需填写；如需使用自有 API Key 或连接远程端点，可在此写入 DSH 凭据库。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            DsTextField(
                value = apiKeyInput,
                onValueChange = {
                    apiKeyInput = it
                    apiKeyFeedback = null
                },
                label = "DEEPSEEK_API_KEY",
                placeholder = "sk-...",
                singleLine = true,
                enabled = !apiKeyBusy,
                visualTransformation = PasswordVisualTransformation()
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DsButton(
                    text = if (apiKeyBusy) "保存中…" else "保存 API Key",
                    kind = DsButtonKind.PRIMARY,
                    enabled = !apiKeyBusy && apiKeyInput.isNotBlank() && connected,
                    onClick = {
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
                    },
                    modifier = Modifier.weight(1f)
                )
                DsButton(
                    text = "清除",
                    kind = DsButtonKind.SECONDARY,
                    enabled = !apiKeyBusy && connected,
                    onClick = {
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
            if (!connected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "请先启动并连接 DSH 引擎后再保存 API Key。",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            apiKeyFeedback?.let { (msg, ok) ->
                Spacer(Modifier.height(10.dp))
                DsHintBanner(text = msg, tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
            }
        }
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

    var remoteUrlInput by remember(remoteBaseUrl) { mutableStateOf(remoteBaseUrl) }
    var remoteHostInput by remember(remoteHostHeader) { mutableStateOf(remoteHostHeader) }
    var headlessFastBoot by remember { mutableStateOf(DshLocalRuntime.isHeadlessFastBootEnabled(context)) }
    var disabledModules by remember { mutableStateOf(DshLocalRuntime.disabledOptionalModules(context)) }
    var showModuleTrimming by remember { mutableStateOf(disabledModules.isNotEmpty()) }
    var startupOptionsDirty by remember { mutableStateOf(false) }

    LaunchedEffect(backend) {
        backend.probeLocalEngine()
    }

    val installing = runtimeStatus.phase == DshLocalRuntime.Phase.INSTALLING
    val starting = runtimeStatus.phase == DshLocalRuntime.Phase.STARTING
    val busy = installing || starting

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        // 1. Local Engine Status Card
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgentBrandLogo(
                    agent = AgentKind.DSH,
                    size = BrandLogoSizes.Detail,
                    tone = BrandLogoTone.BrandColor,
                    contentDescription = "DeepSeek DSH"
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("本机 DeepSeek Harness 引擎", style = AntiGemDesign.typography.rowTitle)
                    val statusLabel = when (runtimeStatus.phase) {
                        DshLocalRuntime.Phase.RUNNING -> if (connected) "运行中 · 已连接" else "运行中 · 等待连接"
                        DshLocalRuntime.Phase.INSTALLING -> "正在安装 @deepseek-ai/dsh…"
                        DshLocalRuntime.Phase.STARTING -> "正在启动 dsh web…"
                        DshLocalRuntime.Phase.ERROR -> "运行异常"
                        DshLocalRuntime.Phase.STOPPED -> if (runtimeStatus.installed) "已安装 · 未运行" else "尚未安装"
                    }
                    Text(
                        statusLabel,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = when (runtimeStatus.phase) {
                            DshLocalRuntime.Phase.RUNNING -> QuotaGreen
                            DshLocalRuntime.Phase.ERROR -> AppColors.danger
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            val metaLines = buildList {
                runtimeStatus.runtimeId?.let { add("运行环境：$it") }
                runtimeStatus.binaryPath?.let { add("可执行文件：$it") }
                runtimeStatus.baseUrl?.let { add("回环地址：$it") }
                if (models.isNotEmpty()) add("可用模型：${models.size} 个")
            }
            if (metaLines.isNotEmpty()) {
                SelectionContainer {
                    Text(
                        metaLines.joinToString("\n"),
                        style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (busy) {
                Spacer(Modifier.height(10.dp))
                DsLoadingRow(label = if (installing) "正在安装 ${DshLocalRuntime.NPM_PACKAGE}…" else "正在启动本地引擎…")
                if (installing) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        runtimeStatus.recentLogs.lastOrNull()
                            ?: "首次安装需下载约 200 个依赖包（~260 MB），已优先尝试 pnpm 并发下载…",
                        style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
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

        // 2. Engine Lifecycle Controls
        DsSettingsGroup(count = 4) { index ->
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
                2 -> AgentSettingAction(
                    title = "刷新状态与模型目录",
                    icon = DsRoundedIcons.Refresh,
                    enabled = !busy,
                    onClick = {
                        backend.probeLocalEngine()
                        backend.refreshModels()
                    }
                )
                else -> AgentSettingAction(
                    title = "停止本地引擎",
                    icon = DsRoundedIcons.Stop,
                    enabled = !busy && (runtimeStatus.isRunning || connected),
                    destructive = true,
                    onClick = { backend.stop(stopLocalEngine = true) }
                )
            }
        }

        // 2.5 Optional Startup Acceleration & Built-in Module Trimming (default OFF)
        SettingsContentCard {
            Text("启动加速与模块裁剪（可选）", style = AntiGemDesign.typography.rowTitle)
            Spacer(Modifier.height(4.dp))
            Text(
                "默认保留完整官方功能。按需开启以下优化可在启动时跳过对应模块，缩短冷启动耗时并降低内存占用。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("无头加速启动（跳过 Web 界面插件）", style = AntiGemDesign.typography.rowTitle)
                    Text(
                        "禁用浏览器页面、500ms 热更新轮询与桌面弹窗探测。不影响 Agclio 原生功能，但无法直接在浏览器访问 127.0.0.1:3080。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DsSwitch(
                    checked = headlessFastBoot,
                    onCheckedChange = { enabled ->
                        headlessFastBoot = enabled
                        DshLocalRuntime.setHeadlessFastBootEnabled(context, enabled)
                        if (runtimeStatus.isRunning || connected) startupOptionsDirty = true
                    }
                )
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showModuleTrimming = !showModuleTrimming }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("内置工具裁剪", style = AntiGemDesign.typography.rowTitle)
                    Text(
                        if (disabledModules.isEmpty()) "当前全部启用（点击按需关闭用不到的模块）"
                        else "已关闭 ${disabledModules.size} 个可选模块，核心 Shell / 文件 / 技能工具始终保留",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = if (showModuleTrimming) "收起" else "展开",
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = AppColors.primary
                )
            }

            if (showModuleTrimming) {
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (module in DshLocalRuntime.OptionalModule.entries) {
                        val isEnabled = module !in disabledModules
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(module.label, style = AntiGemDesign.typography.rowTitle)
                                Text(
                                    module.description,
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            DsSwitch(
                                checked = isEnabled,
                                onCheckedChange = { enabled ->
                                    DshLocalRuntime.setOptionalModuleDisabled(context, module, disabled = !enabled)
                                    disabledModules = DshLocalRuntime.disabledOptionalModules(context)
                                    if (runtimeStatus.isRunning || connected) startupOptionsDirty = true
                                }
                            )
                        }
                    }
                }
            }

            if (startupOptionsDirty && (runtimeStatus.isRunning || connected)) {
                Spacer(Modifier.height(12.dp))
                DsHintBanner(
                    text = "启动裁剪配置已更新，重启本地 DSH 引擎后生效。",
                    tone = DsStatusTone.WARNING
                )
                Spacer(Modifier.height(8.dp))
                DsButton(
                    text = "立即重启本地引擎",
                    leadingIcon = DsRoundedIcons.Refresh,
                    enabled = !busy,
                    loading = starting,
                    onClick = {
                        startupOptionsDirty = false
                        backend.restartLocalEngine()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // 3. Optional Remote dsh web Endpoint
        SettingsContentCard {
            Text("远程 dsh web 端点（可选）", style = AntiGemDesign.typography.rowTitle)
            Spacer(Modifier.height(4.dp))
            Text(
                "粘贴远程或 SSH 端口转发的 launch URL（如 http://127.0.0.1:3080/?token=...），直接复用远端宿主。",
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            DsTextField(
                value = remoteUrlInput,
                onValueChange = { remoteUrlInput = it },
                label = "端点或 Launch URL",
                placeholder = "http://127.0.0.1:3080/?token=...",
                singleLine = true
            )
            Spacer(Modifier.height(10.dp))
            DsTextField(
                value = remoteHostInput,
                onValueChange = { remoteHostInput = it },
                label = "Host 头（留空自动解析）",
                placeholder = "127.0.0.1:3080",
                singleLine = true
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DsButton(
                    text = "连接远程端点",
                    kind = DsButtonKind.PRIMARY,
                    enabled = remoteUrlInput.isNotBlank(),
                    onClick = {
                        backend.connectRemote(
                            baseUrlOrLaunchUrl = remoteUrlInput.trim(),
                            hostHeader = remoteHostInput.trim().takeIf { it.isNotEmpty() }
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
                if (remoteBaseUrl.isNotBlank()) {
                    DsButton(
                        text = "切回本地",
                        kind = DsButtonKind.SECONDARY,
                        onClick = {
                            remoteUrlInput = ""
                            remoteHostInput = ""
                            backend.disconnectRemoteAndUseLocal()
                        }
                    )
                }
            }
        }

        // 4. Recent Logs
        if (runtimeStatus.recentLogs.isNotEmpty()) {
            SettingsContentCard {
                Text("最近引擎日志", style = AntiGemDesign.typography.rowTitle)
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        runtimeStatus.recentLogs.takeLast(24).joinToString("\n"),
                        style = AntiGemDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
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
