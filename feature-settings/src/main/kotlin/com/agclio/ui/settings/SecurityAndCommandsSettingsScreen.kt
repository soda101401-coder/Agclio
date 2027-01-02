@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.admin.AgclioDeviceAdminReceiver
import com.agclio.data.agent.agy.AgySecuritySettingsManager
import com.agclio.data.local.RustPermissionManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyHubClient
import com.agclio.theme.AgclioDesign
import com.agclio.theme.QuotaGreen
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Settings → Antigravity → Commands & Permissions: self-contained slice backed directly by
 * [AuthPreferences] (local policy preferences) and [AgySecuritySettingsManager]
 * (global & per-project security settings and permission grants).
 */
@Composable
internal fun CommandsSettingsScreen(
    authPrefs: AuthPreferences,
    securityManager: AgySecuritySettingsManager,
    cardBg: Color,
    cardBorder: BorderStroke?
) {
    val defaultApprovalScope by authPrefs.defaultApprovalScope.collectAsStateWithLifecycle(initialValue = "PERMISSION_SCOPE_ONCE")

    val globalSecuritySettings by securityManager.globalSecuritySettings.collectAsStateWithLifecycle()
    val globalSettingsError by securityManager.globalSettingsError.collectAsStateWithLifecycle()
    val isGlobalSettingsLoading by securityManager.isGlobalSettingsLoading.collectAsStateWithLifecycle()
    val projectsList by securityManager.projectsList.collectAsStateWithLifecycle()
    val isProjectsLoading by securityManager.isProjectsLoading.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { securityManager.loadSecurityAndProjectSettings() }

    CommandsSubScreen(
        defaultApprovalScope = defaultApprovalScope,
        globalSecuritySettings = globalSecuritySettings,
        globalSettingsError = globalSettingsError,
        isGlobalSettingsLoading = isGlobalSettingsLoading,
        projectsList = projectsList,
        isProjectsLoading = isProjectsLoading,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSetGlobalPlanningMode = { mode, done -> securityManager.updateGlobalPlanningMode(mode, done) },
        onSetGlobalArtifactReviewMode = { securityManager.updateGlobalArtifactReviewMode(it) },
        onSetGlobalSecurityPreset = { presetId -> securityManager.applySecurityPreset(null, presetId) },
        onSetGlobalCustomTerminalPolicy = { securityManager.updateGlobalCustomTerminalPolicy(it) },
        onSetGlobalCustomFileAccessPolicy = { securityManager.updateGlobalCustomFileAccessPolicy(it) },
        onSetGlobalTerminalSandbox = { enabled, onComplete -> securityManager.updateGlobalTerminalSandbox(enabled, onComplete) },
        onSetProjectInheritGlobal = { securityManager.setProjectInheritGlobal(it) },
        onSetProjectPreset = { proj, presetId -> securityManager.applySecurityPreset(proj, presetId) },
        onSetProjectReview = { proj, review -> securityManager.updateProjectReview(proj, review) },
        onSetDefaultApprovalScope = { scope ->
            settingsWriteScope.launch { authPrefs.setDefaultApprovalScope(scope) }
        },
        onAddPermissionRule = { action, pattern, decision ->
            securityManager.addGlobalPermissionGrant(action, pattern, decision)
        },
        onRemovePermissionRule = { rawRule -> securityManager.removeGlobalPermissionGrant(rawRule) },
        onChangePermissionRuleDecision = { rawRule, newDecision ->
            securityManager.changeGlobalPermissionGrantDecision(rawRule, newDecision)
        }
    )
}

// ==========================================
// SUB-SCREEN: DATA LOSS PROTECTION
// ==========================================
@Composable
internal fun DataProtectionSubScreen(
    cardBg: Color
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isAdminActive by remember { mutableStateOf(AgclioDeviceAdminReceiver.isAdminActive(context)) }
    var isShieldEnabled by remember { mutableStateOf(ManageSpaceActivity.isShieldEnabled(context)) }
    var showGuide by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var showDeactivateAdminDialog by remember { mutableStateOf(false) }
    var activationError by remember { mutableStateOf<String?>(null) }
    val adminLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        isAdminActive = AgclioDeviceAdminReceiver.isAdminActive(context)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isAdminActive = AgclioDeviceAdminReceiver.isAdminActive(context)
                isShieldEnabled = ManageSpaceActivity.isShieldEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val adminTitle = stringResource(R.string.settings_dialog_accidental_uninstall_protection)
    val adminStatus = stringResource(
        if (isAdminActive) R.string.settings_dialog_status_protected_device_admin_active
        else R.string.settings_dialog_status_inactive_optional
    )
    val guideTitle = stringResource(R.string.agclio_protection_guide)
    fun openAppInfo() {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            )
        } catch (e: Exception) {
            AppToastHelper.showToast(context.getString(R.string.settings_system_settings_failed, e.message), ChatToastType.ERROR)
        }
    }
    DsSettingsSubPage {
        DsGroupedCard(containerColor = cardBg) {
            DsSettingsRow(
                title = adminTitle,
                icon = DsRoundedIcons.Security,
                subtitle = stringResource(R.string.agclio_protection_admin_required),
                trailing = {
                    Text(
                        adminStatus,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = if (isAdminActive) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
            Column(
                Modifier.fillMaxWidth().padding(AgclioDesign.spacing.cardPadding),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsButton(
                    text = stringResource(
                        if (isAdminActive) R.string.settings_dialog_deactivate_uninstall_protection
                        else R.string.settings_dialog_activate_uninstall_protection
                    ),
                    kind = if (isAdminActive) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (isAdminActive) showDeactivateAdminDialog = true
                        else {
                            activationError = null
                            try {
                                adminLauncher.launch(AgclioDeviceAdminReceiver.createActivationIntent(context))
                            } catch (e: Exception) {
                                activationError = context.getString(R.string.settings_device_admin_failed, e.message)
                                showHelp = true
                            }
                        }
                    }
                )
            }
        }
        activationError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsSettingsGroup(2, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            if (index == 0) {
                DsSettingsRow(
                    stringResource(R.string.settings_dialog_app_info_clear_data_shield),
                    icon = DsRoundedIcons.Brush,
                    subtitle = stringResource(R.string.agclio_protection_clear_summary),
                    trailing = {
                        DsSwitch(
                            checked = isShieldEnabled,
                            onCheckedChange = { enabled ->
                                ManageSpaceActivity.setShieldEnabled(context, enabled)
                                isShieldEnabled = ManageSpaceActivity.isShieldEnabled(context)
                            }
                        )
                    }
                )
            } else {
                DsSettingsRow(
                    stringResource(R.string.settings_dialog_open_app_info),
                    icon = DsRoundedIcons.About,
                    showChevron = true,
                    onClick = ::openAppInfo
                )
            }
        }
        if (!isAdminActive) DsGroupedCard(containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_protection_help),
                expanded = showHelp,
                onClick = { showHelp = !showHelp }
            )
            DsExpandableContent(expanded = showHelp) {
                Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                    Hint(stringResource(R.string.settings_dialog_sideloaded_app_tip_android_13_if_your))
                }
            }
        }
        DsGroupedCard(containerColor = cardBg) {
            DsSettingsRow(
                title = guideTitle,
                expanded = showGuide,
                onClick = { showGuide = !showGuide }
            )
            DsExpandableContent(expanded = showGuide) {
                Column(
                    Modifier.padding(AgclioDesign.spacing.cardPadding),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Text(adminTitle, style = AgclioDesign.typography.rowTitle)
                    Hint(stringResource(R.string.settings_dialog_why_enable_this_agclio_hosts_a_full))
                    Text(stringResource(R.string.settings_dialog_app_info_clear_data_shield), style = AgclioDesign.typography.rowTitle)
                    Hint(stringResource(R.string.settings_dialog_when_enabled_default_tapping_clear_data_in))
                    Hint(stringResource(R.string.agclio_protection_backup_note))
                }
            }
        }
    }
    if (showDeactivateAdminDialog) DsConfirmDialog(
        title = stringResource(R.string.settings_dialog_disable_uninstall_protection),
        message = stringResource(R.string.settings_dialog_this_will_remove_agclio_s_device_admin),
        confirmLabel = stringResource(R.string.settings_dialog_deactivate),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            showDeactivateAdminDialog = false
            AgclioDeviceAdminReceiver.deactivateAdmin(context)
            isAdminActive = AgclioDeviceAdminReceiver.isAdminActive(context)
            scope.launch { delay(300); isAdminActive = AgclioDeviceAdminReceiver.isAdminActive(context) }
        },
        onDismiss = { showDeactivateAdminDialog = false },
        destructive = true
    )
}

@Composable
private fun CommandsSubScreen(
    defaultApprovalScope: String,
    globalSecuritySettings: AgyHubClient.GlobalUserSettings?,
    globalSettingsError: String? = null,
    isGlobalSettingsLoading: Boolean,
    projectsList: List<AgyHubClient.ProjectItem>,
    isProjectsLoading: Boolean,
    cardBg: Color,
    cardBorder: BorderStroke?,
    onSetGlobalPlanningMode: (String, (Boolean) -> Unit) -> Unit,
    onSetGlobalArtifactReviewMode: (String) -> Unit,
    onSetGlobalSecurityPreset: (presetId: String) -> Unit,
    onSetGlobalCustomTerminalPolicy: (String) -> Unit,
    onSetGlobalCustomFileAccessPolicy: (String) -> Unit,
    onSetGlobalTerminalSandbox: (Boolean, (Boolean) -> Unit) -> Unit,
    onSetProjectInheritGlobal: (AgyHubClient.ProjectItem) -> Unit,
    onSetProjectPreset: (AgyHubClient.ProjectItem, presetId: String) -> Unit,
    onSetProjectReview: (AgyHubClient.ProjectItem, review: String) -> Unit,
    onSetDefaultApprovalScope: (String) -> Unit,
    onAddPermissionRule: (action: String, pattern: String, decision: String) -> Unit,
    onRemovePermissionRule: (rawRule: String) -> Unit,
    onChangePermissionRuleDecision: (rawRule: String, newDecision: String) -> Unit
) {
    if (globalSecuritySettings == null) {
        DsSettingsSubPage {
            if (isGlobalSettingsLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 56.dp),
                    contentAlignment = Alignment.Center
                ) {
                    DsLoadingRow(label = stringResource(R.string.settings_dialog_connecting_to_agy_hub_loading_permissions))
                }
            } else {
                DsGroupedCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = cardBg,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Disconnected,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = stringResource(R.string.settings_dialog_unable_to_load_permissions_from_agy_hub),
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = globalSettingsError ?: "请先启动并连接 Antigravity Hub",
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
        return
    }

    val activeAutoExec = globalSecuritySettings.autoExecutionPolicy
    val activeFileAccess = globalSecuritySettings.nonWorkspaceFileAccessPolicy
    val activeArtifactReview = globalSecuritySettings.artifactReviewMode
    val activeSandbox = globalSecuritySettings.enableTerminalSandbox

    val hubUrl = AuthPreferences.currentHubUrl
    var catalog by remember(hubUrl, activeAutoExec, activeFileAccess) {
        mutableStateOf<RustPermissionManager.CatalogResult?>(null)
    }
    LaunchedEffect(hubUrl, activeAutoExec, activeFileAccess) {
        catalog = RustPermissionManager.catalog(
            source = "agy-hub",
            agyHubContext = JSONObject()
                .put("hasGlobal", true)
                .put("hasProject", false)
                .put("autoExecutionPolicy", activeAutoExec)
                .put("fileAccessPolicy", activeFileAccess)
        )
    }
    val selectedPreset = catalog?.options?.firstOrNull { it.selected }?.id
    var customExpanded by remember(hubUrl) { mutableStateOf(false) }
    var pendingSandbox by remember(hubUrl) { mutableStateOf<Boolean?>(null) }
    val displayedSandbox = pendingSandbox ?: activeSandbox
    val toggleSandbox: (Boolean) -> Unit = { target ->
        if (pendingSandbox == null) {
            pendingSandbox = target
            onSetGlobalTerminalSandbox(target) {
                pendingSandbox = null
            }
        }
    }
    var showRulesPage by remember { mutableStateOf(false) }
    var showProjectsPage by remember { mutableStateOf(false) }

    val grants = globalSecuritySettings.globalPermissionGrants
    val allRules = remember(grants) {
        buildList {
            grants.allow.forEach { add(PermissionGrantRule.parse(it, "ALLOW")) }
            grants.deny.forEach { add(PermissionGrantRule.parse(it, "DENY")) }
            grants.ask.forEach { add(PermissionGrantRule.parse(it, "ASK")) }
        }
    }

    val visiblePresets = remember(catalog) {
        listOf("DEFAULT", "FULL_MACHINE", "TURBO", "CUSTOM").filter { key ->
            val id = when (key) {
                "DEFAULT" -> "manual"
                "FULL_MACHINE" -> "wide"
                "TURBO" -> "auto"
                else -> null
            }
            id == null || catalog?.options?.any { it.id == id && it.supported } == true
        }
    }

    DsSettingsSubPage {
        // 1. Primary Permission Mode (unified preset at top)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "权限模式")
            val activePresetKey = when {
                customExpanded || catalog?.customPreset == true -> "CUSTOM"
                selectedPreset == "manual" -> "DEFAULT"
                selectedPreset == "wide" -> "FULL_MACHINE"
                selectedPreset == "auto" -> "TURBO"
                else -> visiblePresets.firstOrNull().orEmpty()
            }
            val presetTitle = stringResource(R.string.settings_dialog_security_presets)
            val presetOptions = visiblePresets.map { presetKey ->
                val (labelRes, descRes) = when (presetKey) {
                    "DEFAULT" -> R.string.review_ui_mode_default_title to R.string.review_ui_mode_default_description
                    "FULL_MACHINE" -> R.string.review_ui_mode_full_machine_title to R.string.review_ui_mode_full_machine_description
                    "TURBO" -> R.string.review_ui_mode_turbo_title to R.string.review_ui_mode_turbo_description
                    else -> R.string.review_ui_mode_custom_title to R.string.review_ui_mode_custom_description
                }
                SettingsPermissionChoice(presetKey, stringResource(labelRes), stringResource(descRes))
            }
            var showPresetChoices by remember { mutableStateOf(false) }
            val showCustomPolicies = activePresetKey == "CUSTOM"
            if (showPresetChoices) {
                SettingsPermissionChoices(
                    title = presetTitle,
                    options = presetOptions,
                    selectedKey = activePresetKey,
                    enabled = true,
                    onDismiss = { showPresetChoices = false },
                    onSelect = { presetKey ->
                        if (presetKey != activePresetKey) {
                            when (presetKey) {
                                "DEFAULT" -> { customExpanded = false; onSetGlobalSecurityPreset("manual") }
                                "FULL_MACHINE" -> { customExpanded = false; onSetGlobalSecurityPreset("wide") }
                                "TURBO" -> { customExpanded = false; onSetGlobalSecurityPreset("auto") }
                                "CUSTOM" -> { customExpanded = true }
                            }
                        }
                    }
                )
            }
            DsGroupedCard(containerColor = cardBg) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    val activePresetOption = presetOptions.firstOrNull { it.id == activePresetKey }
                    DsSettingsRow(
                        title = activePresetOption?.label ?: presetTitle,
                        subtitle = activePresetOption?.description,
                        showChevron = true,
                        enabled = presetOptions.isNotEmpty(),
                        onClick = { showPresetChoices = true }
                    )
                    DsExpandableContent(expanded = showCustomPolicies) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            DsOptionRow(
                                title = stringResource(R.string.settings_dialog_terminal_command_execution),
                                options = listOf(
                                    DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_OFF", stringResource(R.string.settings_dialog_ask_every_time)),
                                    DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_AUTO", "智能"),
                                    DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX", "沙箱"),
                                    DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_EAGER", stringResource(R.string.settings_dialog_auto_run_eager))
                                ),
                                selected = activeAutoExec,
                                onSelect = onSetGlobalCustomTerminalPolicy
                            )
                            com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            val selectedFilePolicy = when {
                                activeFileAccess.contains("ALLOW", ignoreCase = true) -> "AGENT_SETTING_POLICY_ALLOW"
                                activeFileAccess.contains("DENY", ignoreCase = true) -> "AGENT_SETTING_POLICY_DENY"
                                activeFileAccess.contains("ASK", ignoreCase = true) -> "AGENT_SETTING_POLICY_ASK"
                                else -> ""
                            }
                            DsOptionRow(
                                title = stringResource(R.string.settings_dialog_files_outside_workspace),
                                options = listOf(
                                    DsSegmentOption("AGENT_SETTING_POLICY_ASK", stringResource(R.string.settings_dialog_ask)),
                                    DsSegmentOption("AGENT_SETTING_POLICY_ALLOW", stringResource(R.string.settings_dialog_allow)),
                                    DsSegmentOption("AGENT_SETTING_POLICY_DENY", stringResource(R.string.settings_dialog_deny))
                                ),
                                selected = selectedFilePolicy,
                                onSelect = onSetGlobalCustomFileAccessPolicy
                            )
                        }
                    }
                }
            }
        }

        // 2. Fine-grained Execution & Review
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "执行与审阅")

            DsGroupedCard(containerColor = cardBg) {
                var savingPlanningMode by remember(hubUrl) { mutableStateOf(false) }
                val observedPlanningMode = globalSecuritySettings.planningMode
                DsOptionRow(
                    title = stringResource(R.string.agent_management_global_planning),
                    subtitle = stringResource(R.string.agent_management_global_planning_detail),
                    options = listOf(
                        DsSegmentOption("PLANNING_MODE_UNSPECIFIED", stringResource(R.string.agent_management_cli_default)),
                        DsSegmentOption("PLANNING_MODE_ON", stringResource(R.string.chat_plan_mode_label)),
                        DsSegmentOption("PLANNING_MODE_OFF", stringResource(R.string.settings_off))
                    ),
                    selected = observedPlanningMode,
                    enabled = !savingPlanningMode,
                    onSelect = { mode ->
                        if (mode != observedPlanningMode && !savingPlanningMode) {
                            savingPlanningMode = true
                            onSetGlobalPlanningMode(mode) { savingPlanningMode = false }
                        }
                    }
                )
                com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                DsOptionRow(
                    title = stringResource(R.string.settings_dialog_artifact_review_policy),
                    subtitle = when (activeArtifactReview) {
                        "ARTIFACT_REVIEW_MODE_AUTO" -> "按需审阅"
                        "ARTIFACT_REVIEW_MODE_TURBO" -> stringResource(R.string.settings_dialog_edits_and_creates_documents_immediately_without_asking)
                        else -> stringResource(R.string.settings_dialog_suspends_and_requests_your_approval_before_saving)
                    },
                    options = listOf(
                        DsSegmentOption("ARTIFACT_REVIEW_MODE_ALWAYS", stringResource(R.string.settings_dialog_always_ask)),
                        DsSegmentOption("ARTIFACT_REVIEW_MODE_AUTO", "智能审阅"),
                        DsSegmentOption("ARTIFACT_REVIEW_MODE_TURBO", "自动")
                    ),
                    selected = activeArtifactReview,
                    onSelect = onSetGlobalArtifactReviewMode
                )

                com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)

                val activeMcpPolicy = when {
                    grants.allow.any { it.equals("mcp(*)", ignoreCase = true) } -> "ALLOW"
                    grants.deny.any { it.equals("mcp(*)", ignoreCase = true) } -> "DENY"
                    else -> "ASK"
                }
                DsOptionRow(
                    title = "MCP 工具权限",
                    subtitle = when (activeMcpPolicy) {
                        "ALLOW" -> "自动放行所有 MCP 工具调用（已启用 mcp(*)）"
                        "DENY" -> "拒绝所有 MCP 工具调用（已启用 mcp(*)）"
                        else -> "调用 MCP 工具前逐次询问确认"
                    },
                    options = listOf(
                        DsSegmentOption("ASK", stringResource(R.string.settings_dialog_ask)),
                        DsSegmentOption("ALLOW", "自动放行"),
                        DsSegmentOption("DENY", stringResource(R.string.settings_dialog_deny))
                    ),
                    selected = activeMcpPolicy,
                    onSelect = { policy ->
                        if (policy != activeMcpPolicy) {
                            when (policy) {
                                "ALLOW" -> onAddPermissionRule("mcp", "*", "ALLOW")
                                "DENY" -> onAddPermissionRule("mcp", "*", "DENY")
                                else -> onRemovePermissionRule("mcp(*)")
                            }
                        }
                    }
                )

                com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)

                DsOptionRow(
                    title = stringResource(R.string.settings_dialog_default_approval_scope),
                    subtitle = "在工具审批弹窗中点击“批准”时的默认记住范围。",
                    options = listOf(
                        DsSegmentOption("PERMISSION_SCOPE_ONCE", stringResource(R.string.review_ui_scope_once)),
                        DsSegmentOption("PERMISSION_SCOPE_CONVERSATION", stringResource(R.string.review_ui_scope_chat)),
                        DsSegmentOption("PERMISSION_SCOPE_WORKSPACE", stringResource(R.string.review_ui_scope_workspace))
                    ),
                    selected = defaultApprovalScope,
                    onSelect = onSetDefaultApprovalScope
                )
            }
        }

        // 3. Sandbox & Advanced (collapsed by default to keep main page clean)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "沙箱与规则")
            globalSettingsError?.takeIf { it.isNotBlank() }?.let { err ->
                DsHintBanner(text = err, tone = DsStatusTone.DANGER)
            }
            DsGroupedCard(containerColor = cardBg) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSettingsRow(
                        title = stringResource(R.string.settings_dialog_terminal_sandbox_isolation),
                        subtitle = if (pendingSandbox != null) "正在保存…" else "在 AGY 沙盒中隔离执行终端命令",
                        enabled = pendingSandbox == null,
                        onClick = { toggleSandbox(!displayedSandbox) },
                        trailing = {
                            DsSwitch(
                                checked = displayedSandbox,
                                enabled = pendingSandbox == null,
                                onCheckedChange = toggleSandbox
                            )
                        }
                    )

                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)

                    DsSettingsRow(
                        title = "权限规则",
                        trailingText = "${allRules.size} 条",
                        onClick = { showRulesPage = true }
                    )

                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)

                    val projectSummary = when {
                        isProjectsLoading && projectsList.isEmpty() -> "加载中"
                        projectsList.isEmpty() -> "暂无项目"
                        else -> "${projectsList.count { it.isInheritingGlobal }}/${projectsList.size} 继承全局"
                    }
                    DsSettingsRow(
                        title = "项目规则",
                        trailingText = projectSummary,
                        onClick = { showProjectsPage = true }
                    )
                }
            }
        }
    }

    if (showRulesPage) {
        PermissionRulesSubPage(
            allRules = allRules,
            onAddPermissionRule = onAddPermissionRule,
            onRemovePermissionRule = onRemovePermissionRule,
            onChangePermissionRuleDecision = onChangePermissionRuleDecision,
            onBack = { showRulesPage = false }
        )
    }

    if (showProjectsPage) {
        ProjectOverridesSubPage(
            projectsList = projectsList,
            isProjectsLoading = isProjectsLoading,
            onSetProjectInheritGlobal = onSetProjectInheritGlobal,
            onSetProjectPreset = onSetProjectPreset,
            onSetProjectReview = onSetProjectReview,
            onBack = { showProjectsPage = false }
        )
    }
}
