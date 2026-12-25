package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.theme.AgclioDesign
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSpacedColumn
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Android Automation has no on/off switch: it is "on" once the user grants the Accessibility service here,
 * and the android_automation_mcp server refuses to connect until then.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AndroidAutomationScreen(
    cardBg: Color, cardBorder: BorderStroke?,
    onOpenAdbConnect: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { AdbConnectManager.init(context); AdbConnectManager.refresh() }
    val adb by AdbConnectManager.state.collectAsStateWithLifecycle()

    var running by remember { mutableStateOf(AndroidAutomation.isServiceRunning()) }
    var enabledInSettings by remember { mutableStateOf(AndroidAutomation.isServiceEnabledInSettings(context)) }
    var shizuku by remember { mutableStateOf(ShizukuAutomation.status()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                running = AndroidAutomation.isServiceRunning()
                enabledInSettings = AndroidAutomation.isServiceEnabledInSettings(context)
                shizuku = ShizukuAutomation.status()
                delay(1000)
            }
        }
    }
    var enablingViaAdb by remember { mutableStateOf(false) }
    var enablingViaShizuku by remember { mutableStateOf(false) }
    var shizukuError by remember { mutableStateOf<String?>(null) }
    var adbError by remember { mutableStateOf<String?>(null) }
    var enablingViaRoot by remember { mutableStateOf(false) }
    var pendingEnableAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showGuide by remember { mutableStateOf(false) }
    var showAuthorization by remember { mutableStateOf(!running) }
    val enabling = enablingViaAdb || enablingViaShizuku || enablingViaRoot
    val adbDevice = adb.connectedDevice

    fun enableService(after: () -> Unit) {
        if (enabling) return
        pendingEnableAction = {
            enablingViaShizuku = true
            shizukuError = null
            scope.launch {
                try {
                    val result = ShizukuAutomation.enable(context)
                    val failure = result.exceptionOrNull() ?:
                        AndroidAutomation.awaitAccessibilityEnabled(context).exceptionOrNull()
                    running = AndroidAutomation.isServiceRunning()
                    if (failure == null && running) after()
                    else {
                        showAuthorization = true
                        shizukuError = failure?.message ?: "Android 未开启无障碍服务，请在系统设置中确认。"
                    }
                } finally {
                    enablingViaShizuku = false
                }
            }
        }
    }

    DsSettingsSubPage {
        val (tint, title) = when {
            running -> QuotaGreen to stringResource(R.string.agclio_ui_accessibility_enabled)
            enabledInSettings -> Amber to stringResource(R.string.agclio_ui_accessibility_not_running)
            else -> MaterialTheme.colorScheme.onSurfaceVariant to stringResource(R.string.agclio_ui_accessibility_not_granted)
        }
        val screenshots = AndroidAutomation.canTakeScreenshots()
        DsSettingsGroup(3, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(R.string.android_automation_screen_accessibility_service),
                    icon = DsRoundedIcons.Touch, trailing = { Text(title, color = tint, style = AgclioDesign.typography.rowSubtitle) },
                    expanded = showAuthorization, onClick = { showAuthorization = !showAuthorization })
                1 -> DsSettingsRow(stringResource(R.string.android_automation_screen_screenshots),
                    icon = DsRoundedIcons.Camera,
                    subtitle = if (screenshots) stringResource(R.string.agclio_ui_screenshot_protected)
                        else stringResource(R.string.android_automation_screen_android_10_and_older_can_t_take),
                    trailingText = if (screenshots && running) stringResource(R.string.agclio_ui_available)
                        else stringResource(R.string.agclio_ui_unavailable))
                2 -> DsSettingsRow(stringResource(R.string.android_automation_screen_adb_optional),
                    icon = DsRoundedIcons.Device,
                    trailingText = if (adbDevice != null) stringResource(R.string.connection_status_connected) else stringResource(R.string.settings_dialog_not_connected),
                    showChevron = true, onClick = onOpenAdbConnect, subtitle = adbDevice?.serial)
            }
        }

        ai.antigem.ui.designsystem.DsExpandableContent(expanded = showAuthorization) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        DsHintBanner(
            text = stringResource(R.string.agclio_ui_accessibility_risk),
            icon = DsRoundedIcons.Warning,
            tone = DsStatusTone.DANGER
        )

        DsGroupedCard(containerColor = cardBg) {
            if (!running) {
                Column(Modifier.fillMaxWidth()) {
                    AgentSettingAction(
                        title = stringResource(R.string.android_automation_screen_open_accessibility), icon = DsRoundedIcons.Settings,
                        onClick = { pendingEnableAction = { AndroidAutomation.openAccessibilitySettings(context) } }
                    )
                    if (adbDevice != null) {
                        DsInsetDivider()
                        AgentSettingAction(
                            icon = DsRoundedIcons.Device,
                            title = if (enablingViaAdb) stringResource(R.string.android_automation_screen_turning_on) else stringResource(R.string.android_automation_screen_turn_on_with_adb),
                            enabled = !enabling,
                            busy = enablingViaAdb,
                            onClick = {
                                pendingEnableAction = {
                                    enablingViaAdb = true; adbError = null
                                    scope.launch {
                                        AndroidAutomation.enableViaAdb(context).onFailure { adbError = it.message }
                                        enablingViaAdb = false
                                    }
                                }
                            }
                        )
                    }
                    if (shizuku == ShizukuAutomation.Status.UNAUTHORIZED || shizuku == ShizukuAutomation.Status.READY) {
                        DsInsetDivider()
                    }
                    when (shizuku) {
                        ShizukuAutomation.Status.UNAUTHORIZED -> AgentSettingAction(
                            title = stringResource(R.string.android_automation_grant_shizuku), icon = DsRoundedIcons.Security,
                            onClick = { shizukuError = ShizukuAutomation.requestPermission().exceptionOrNull()?.message }
                        )
                        ShizukuAutomation.Status.READY -> AgentSettingAction(
                            icon = DsRoundedIcons.Security,
                            title = stringResource(if (enablingViaShizuku) R.string.android_automation_enabling else R.string.android_automation_enable_via_shizuku),
                            enabled = !enabling,
                            busy = enablingViaShizuku,
                            onClick = { enableService {} }
                        )
                        else -> Unit
                    }
                    DsInsetDivider()
                    AgentSettingAction(
                        icon = DsRoundedIcons.Security,
                        title = stringResource(if (enablingViaRoot) R.string.android_automation_enabling else R.string.android_automation_enable_via_root),
                        enabled = !enabling,
                        busy = enablingViaRoot,
                        onClick = {
                            pendingEnableAction = {
                                enablingViaRoot = true
                                adbError = null
                                scope.launch {
                                    try {
                                        AndroidAutomation.enableViaRoot(context).onFailure { adbError = it.message }
                                    } finally {
                                        enablingViaRoot = false
                                    }
                                }
                            }
                        }
                    )
                }
                DsHairlineDivider()
                DsSpacedColumn(
                    Modifier.fillMaxWidth().padding(AgclioDesign.spacing.lg),
                    verticalSpacing = AgclioDesign.spacing.sm
                ) {
                Hint(shizuku.label)
                shizukuError?.let { DsHintBanner(text = it, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER) }
                adbError?.let { DsHintBanner(text = it, icon = DsRoundedIcons.Error, tone = DsStatusTone.DANGER) }
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    var showRestrictedGuide by remember { mutableStateOf(false) }
                    DsDisclosureHeader(
                        title = stringResource(R.string.android_automation_restricted_guide_title),
                        expanded = showRestrictedGuide,
                        onToggle = { showRestrictedGuide = !showRestrictedGuide },
                        compact = true
                    )
                    DsExpandableContent(expanded = showRestrictedGuide) {
                        DsHintBanner(
                            text = stringResource(R.string.agclio_ui_restricted_settings),
                            icon = DsRoundedIcons.About,
                            tone = DsStatusTone.WARNING,
                            actionLabel = stringResource(R.string.android_automation_screen_open_app_info),
                            onAction = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        )
                    }
                }
                }
            } else {
                AgentSettingAction(title = stringResource(R.string.android_automation_screen_turn_off_in_accessibility),
                    icon = DsRoundedIcons.Settings, onClick = { AndroidAutomation.openAccessibilitySettings(context) })
            }
        }
            }
        }

        PhoneAutomationSettings(running, shizuku)

        FeatureGuideRow(
            title = "Android 自动化使用指南",
            subtitle = "MCP 接入方式、可用工具列表与受限设置排查",
            onClick = { showGuide = true }
        )
    }

    pendingEnableAction?.let { action ->
        DsConfirmDialog(
            title = stringResource(R.string.phone_accessibility_consent_title),
            message = stringResource(R.string.phone_accessibility_consent_message),
            confirmLabel = stringResource(R.string.phone_accessibility_consent_continue),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingEnableAction = null
                action()
            },
            onDismiss = { pendingEnableAction = null }
        )
    }

    if (showGuide) {
        FeatureGuideDialog(title = "Android 自动化使用指南", onDismiss = { showGuide = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader("接入智能体（MCP）")
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        Hint(stringResource(R.string.phone_guide))
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader("可用工具")
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        val toolNames = remember {
                            AndroidAutomation.tools().let { t ->
                                (0 until t.length()).joinToString(" · ") { t.getJSONObject(it).getString("name").removePrefix("android_") }
                            }
                        }
                        Mono(toolNames)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader("权限与排查")
                DsGroupedCard {
                    Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        Hint("• Android 13+ 侧载安装的应用默认受限：前往系统「应用信息 → 右上角 ⋮ → 允许受限设置」后再开启无障碍服务。")
                        Hint("• 截图功能依赖 Android 11+ 无障碍截图能力，受 FLAG_SECURE 保护的页面无法截取。")
                        Hint(stringResource(R.string.phone_guide_shell))
                    }
                }
            }
        }
    }
}
