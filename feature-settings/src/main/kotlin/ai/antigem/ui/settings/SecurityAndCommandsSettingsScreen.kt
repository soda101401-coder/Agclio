@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsStatusPill

import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsSectionHeader

import ai.antigem.ui.designsystem.DsExpandableContent

import ai.antigem.ui.designsystem.DsDisclosureHeader

import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.dsSoftSelectedFill

import ai.antigem.ui.designsystem.DsSettingsRow

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsRoundedIcons

import android.content.Context
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import ai.antigem.data.admin.AntiGemDeviceAdminReceiver
import org.json.JSONObject
import ai.antigem.data.daemon.ProjectItem


/**
 * Settings → Antigravity → Commands & Permissions: self-contained slice backed directly by
 * [AuthPreferences] (local policy preferences) and [ai.antigem.data.agent.agy.AgySecuritySettingsManager]
 * (global & per-project security settings and permission grants).
 */
@Composable
internal fun CommandsSettingsScreen(
    authPrefs: AuthPreferences,
    securityManager: ai.antigem.data.agent.agy.AgySecuritySettingsManager,
    cardBg: Color,
    cardBorder: BorderStroke
) {
    val defaultApprovalScope by authPrefs.defaultApprovalScope.collectAsState(initial = "PERMISSION_SCOPE_ONCE")

    val globalSecuritySettings by securityManager.globalSecuritySettings.collectAsState()
    val globalSettingsError by securityManager.globalSettingsError.collectAsState()
    val isGlobalSettingsLoading by securityManager.isGlobalSettingsLoading.collectAsState()
    val projectsList by securityManager.projectsList.collectAsState()
    val isProjectsLoading by securityManager.isProjectsLoading.collectAsState()

    CommandsSubScreen(
        defaultApprovalScope = defaultApprovalScope,
        globalSecuritySettings = globalSecuritySettings,
        globalSettingsError = globalSettingsError,
        isGlobalSettingsLoading = isGlobalSettingsLoading,
        projectsList = projectsList,
        isProjectsLoading = isProjectsLoading,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSetGlobalArtifactReviewMode = { securityManager.updateGlobalArtifactReviewMode(it) },
        onSetGlobalSecurityPreset = { presetId -> securityManager.applySecurityPreset(null, presetId) },
        onSetGlobalCustomTerminalPolicy = { securityManager.updateGlobalCustomTerminalPolicy(it) },
        onSetGlobalCustomFileAccessPolicy = { securityManager.updateGlobalCustomFileAccessPolicy(it) },
        onSetGlobalTerminalSandbox = { securityManager.updateGlobalTerminalSandbox(it) },
        onSetProjectInheritGlobal = { securityManager.setProjectInheritGlobal(it) },
        onSetProjectPreset = { proj, presetId -> securityManager.applySecurityPreset(proj, presetId) },
        onSetProjectReview = { proj, review -> securityManager.updateProjectReview(proj, review) },
        onRefreshSecurityAndProjects = { securityManager.loadSecurityAndProjectSettings() },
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
    var isAdminActive by remember { mutableStateOf(AntiGemDeviceAdminReceiver.isAdminActive(context)) }
    var isShieldEnabled by remember { mutableStateOf(ManageSpaceActivity.isShieldEnabled(context)) }
    var showSpace by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var showDeactivateAdminDialog by remember { mutableStateOf(false) }
    var activationError by remember { mutableStateOf<String?>(null) }
    val adminLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        isAdminActive = AntiGemDeviceAdminReceiver.isAdminActive(context)
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                isAdminActive = AntiGemDeviceAdminReceiver.isAdminActive(context)
                isShieldEnabled = ManageSpaceActivity.isShieldEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val adminTitle = stringResource(R.string.settings_dialog_accidental_uninstall_protection)
    val adminStatus = stringResource(if (isAdminActive) R.string.settings_dialog_status_protected_device_admin_active else R.string.settings_dialog_status_inactive_optional)
    val guideTitle = stringResource(R.string.agclio_protection_guide)
    fun openAppInfo() {
        try {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        } catch (e: Exception) {
            AppToastHelper.showToast(context.getString(R.string.settings_system_settings_failed, e.message), ChatToastType.ERROR)
        }
    }
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsGroupedCard(containerColor = cardBg) {
            Column(Modifier.fillMaxWidth().padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                DsSettingsRow(
                    title = adminTitle,
                    icon = DsRoundedIcons.Security,
                    subtitle = stringResource(R.string.agclio_protection_admin_required),
                    trailing = { Text(adminStatus, style = AntiGemDesign.typography.rowSubtitle,
                        color = if (isAdminActive) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant) }
                )
                DsButton(
                    text = stringResource(if (isAdminActive) R.string.settings_dialog_deactivate_uninstall_protection else R.string.settings_dialog_activate_uninstall_protection),
                    kind = if (isAdminActive) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (isAdminActive) showDeactivateAdminDialog = true
                        else {
                            activationError = null
                            try { adminLauncher.launch(AntiGemDeviceAdminReceiver.createActivationIntent(context)) }
                            catch (e: Exception) {
                                activationError = context.getString(R.string.settings_device_admin_failed, e.message)
                                showHelp = true
                            }
                        }
                    }
                )
                activationError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            }
        }
        DsSettingsGroup(3, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(R.string.settings_dialog_app_info_clear_data_shield),
                    icon = DsRoundedIcons.Brush, subtitle = stringResource(R.string.agclio_protection_clear_summary),
                    trailing = { DsSwitch(checked = isShieldEnabled, onCheckedChange = { enabled ->
                        ManageSpaceActivity.setShieldEnabled(context, enabled)
                        isShieldEnabled = ManageSpaceActivity.isShieldEnabled(context)
                    }) })
                1 -> DsSettingsRow(stringResource(R.string.settings_dialog_open_space_manager_preview), icon = DsRoundedIcons.Storage,
                    showChevron = true, onClick = { showSpace = true })
                else -> DsSettingsRow(stringResource(R.string.settings_dialog_open_app_info), icon = DsRoundedIcons.About,
                    showChevron = true, onClick = ::openAppInfo)
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && !isAdminActive) DsGroupedCard(containerColor = cardBg) {
            DsDisclosureHeader(title = stringResource(R.string.agclio_protection_help), expanded = showHelp, onToggle = { showHelp = !showHelp })
            DsExpandableContent(expanded = showHelp) {
                Box(Modifier.padding(SettingsDesign.PageGutter)) {
                    Hint(stringResource(R.string.settings_dialog_sideloaded_app_tip_android_13_if_your))
                }
            }
        }
        DsGroupedCard(containerColor = cardBg) {
            DsDisclosureHeader(title = guideTitle, expanded = showGuide, onToggle = { showGuide = !showGuide })
            DsExpandableContent(expanded = showGuide) {
                Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsSectionHeader(adminTitle)
                    Hint(stringResource(R.string.settings_dialog_why_enable_this_antigem_hosts_a_full))
                    DsSectionHeader(stringResource(R.string.settings_dialog_app_info_clear_data_shield))
                    Hint(stringResource(R.string.settings_dialog_when_enabled_default_tapping_clear_data_in))
                    Hint(stringResource(R.string.agclio_protection_backup_note))
                }
            }
        }
    }
    if (showDeactivateAdminDialog) DsConfirmDialog(
        title = stringResource(R.string.settings_dialog_disable_uninstall_protection),
        message = stringResource(R.string.settings_dialog_this_will_remove_antigem_s_device_admin),
        confirmLabel = stringResource(R.string.settings_dialog_deactivate),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            showDeactivateAdminDialog = false
            AntiGemDeviceAdminReceiver.deactivateAdmin(context)
            isAdminActive = AntiGemDeviceAdminReceiver.isAdminActive(context)
            scope.launch { delay(300); isAdminActive = AntiGemDeviceAdminReceiver.isAdminActive(context) }
        },
        onDismiss = { showDeactivateAdminDialog = false }, destructive = true
    )
    if (showSpace) SettingsSubPage(
        title = stringResource(R.string.settings_dialog_open_space_manager_preview),
        onBack = { showSpace = false }, scrollContent = false
    ) {
        ManageSpaceScreen(
            onBack = { showSpace = false },
            onFactoryReset = {
                (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.clearApplicationUserData()
            },
            showHeader = false
        )
    }
}

@Composable
private fun CommandsSubScreen(
    defaultApprovalScope: String,
    globalSecuritySettings: ai.antigem.data.remote.AgyHubClient.GlobalUserSettings?,
    globalSettingsError: String? = null,
    isGlobalSettingsLoading: Boolean,
    projectsList: List<ai.antigem.data.remote.AgyHubClient.ProjectItem>,
    isProjectsLoading: Boolean,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSetGlobalArtifactReviewMode: (String) -> Unit,
    onSetGlobalSecurityPreset: (presetId: String) -> Unit,
    onSetGlobalCustomTerminalPolicy: (String) -> Unit,
    onSetGlobalCustomFileAccessPolicy: (String) -> Unit,
    onSetGlobalTerminalSandbox: (Boolean) -> Unit,
    onSetProjectInheritGlobal: (ai.antigem.data.remote.AgyHubClient.ProjectItem) -> Unit,
    onSetProjectPreset: (ai.antigem.data.remote.AgyHubClient.ProjectItem, presetId: String) -> Unit,
    onSetProjectReview: (ai.antigem.data.remote.AgyHubClient.ProjectItem, review: String) -> Unit,
    onRefreshSecurityAndProjects: () -> Unit,
    onSetDefaultApprovalScope: (String) -> Unit,
    onAddPermissionRule: (action: String, pattern: String, decision: String) -> Unit,
    onRemovePermissionRule: (rawRule: String) -> Unit,
    onChangePermissionRuleDecision: (rawRule: String, newDecision: String) -> Unit
) {
    if (globalSecuritySettings == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg)
        ) {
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
                DsCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = cardBg,
                    contentPadding = PaddingValues(24.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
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
                            style = AntiGemDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Text(
                            text = globalSettingsError ?: "RPC 连接失败",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        DsButton(
                            text = stringResource(R.string.settings_dialog_retry_connection),
                            onClick = onRefreshSecurityAndProjects,
                            kind = DsButtonKind.PRIMARY,
                            leadingIcon = DsRoundedIcons.Refresh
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

    val hubUrl = ai.antigem.data.preferences.AuthPreferences.currentHubUrl
    var catalog by remember(hubUrl, activeAutoExec, activeFileAccess) {
        mutableStateOf<ai.antigem.data.local.RustPermissionManager.CatalogResult?>(null)
    }
    LaunchedEffect(hubUrl, activeAutoExec, activeFileAccess) {
        catalog = ai.antigem.data.local.RustPermissionManager.catalog(
            source = "agy-hub",
            agyHubContext = org.json.JSONObject()
                .put("hasGlobal", true)
                .put("hasProject", false)
                .put("autoExecutionPolicy", activeAutoExec)
                .put("fileAccessPolicy", activeFileAccess)
        )
    }
    val selectedPreset = catalog?.options?.firstOrNull { it.selected }?.id
    var customExpanded by remember(hubUrl) { mutableStateOf(false) }
    var rulesExpanded by remember { mutableStateOf(false) }
    var projectsExpanded by remember { mutableStateOf(false) }
    var selectedFilter by remember { mutableStateOf("ALL") }
    var showAddRuleDialog by remember { mutableStateOf(false) }

    val grants = globalSecuritySettings.globalPermissionGrants
    val allRules = remember(grants) {
        buildList {
            grants.allow.forEach { add(PermissionGrantRule.parse(it, "ALLOW")) }
            grants.deny.forEach { add(PermissionGrantRule.parse(it, "DENY")) }
            grants.ask.forEach { add(PermissionGrantRule.parse(it, "ASK")) }
        }
    }
    val filteredRules = remember(allRules, selectedFilter) {
        if (selectedFilter == "ALL") allRules
        else allRules.filter { it.action.equals(selectedFilter, ignoreCase = true) }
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xl)
    ) {
        // 1. Execution & Review
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                DsSectionHeader(title = "执行与审阅")
                PermissionRefreshAction(
                    loading = isGlobalSettingsLoading || isProjectsLoading,
                    onRefresh = onRefreshSecurityAndProjects
                )
            }

            SettingsGroupCard(color = cardBg) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AntiGemDesign.spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
                ) {
                    Text(
                        text = stringResource(R.string.settings_dialog_artifact_review_policy),
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    AgentModeSetting(
                        options = listOf("ARTIFACT_REVIEW_MODE_ALWAYS", "ARTIFACT_REVIEW_MODE_AUTO", "ARTIFACT_REVIEW_MODE_TURBO"),
                        selected = activeArtifactReview,
                        label = { mode ->
                            when (mode) {
                                "ARTIFACT_REVIEW_MODE_AUTO" -> "智能审阅"
                                "ARTIFACT_REVIEW_MODE_TURBO" -> "自动"
                                else -> stringResource(R.string.settings_dialog_always_ask)
                            }
                        },
                        description = { mode ->
                            when (mode) {
                                "ARTIFACT_REVIEW_MODE_AUTO" -> "由助手决定是否请求审阅"
                                "ARTIFACT_REVIEW_MODE_TURBO" -> stringResource(R.string.settings_dialog_edits_and_creates_documents_immediately_without_asking)
                                else -> stringResource(R.string.settings_dialog_suspends_and_requests_your_approval_before_saving)
                            }
                        },
                        onSelect = onSetGlobalArtifactReviewMode
                    )

                    DsHairlineDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                        Text(
                            text = stringResource(R.string.settings_dialog_default_approval_scope),
                            style = AntiGemDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "在工具审批弹窗中点击“批准”时的默认记住范围。",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    ai.antigem.ui.designsystem.DsSlidingSelector(
                        options = listOf(
                            ai.antigem.ui.designsystem.DsSegmentOption("PERMISSION_SCOPE_ONCE", stringResource(R.string.review_ui_scope_once)),
                            ai.antigem.ui.designsystem.DsSegmentOption("PERMISSION_SCOPE_CONVERSATION", stringResource(R.string.review_ui_scope_chat)),
                            ai.antigem.ui.designsystem.DsSegmentOption("PERMISSION_SCOPE_WORKSPACE", stringResource(R.string.review_ui_scope_workspace))
                        ),
                        selected = defaultApprovalScope,
                        onSelect = onSetDefaultApprovalScope,
                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                        equalWidth = true,
                        contentPadding = PaddingValues(3.dp),
                        itemSpacing = 4.dp,
                        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        minItemHeight = 36.dp,
                        textStyle = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        // 2. Security Presets (single grouped card)
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.settings_dialog_security_presets))
            SettingsGroupCard(color = cardBg) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    visiblePresets.forEachIndexed { index, presetKey ->
                        if (index > 0) {
                            DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))
                        }
                        val (title, desc) = when (presetKey) {
                            "DEFAULT" -> stringResource(R.string.review_ui_mode_default_title) to stringResource(R.string.review_ui_mode_default_description)
                            "FULL_MACHINE" -> "手动·全盘" to stringResource(R.string.review_ui_mode_full_machine_description)
                            "TURBO" -> stringResource(R.string.review_ui_mode_turbo_title) to stringResource(R.string.review_ui_mode_turbo_description)
                            else -> stringResource(R.string.review_ui_mode_custom_title) to stringResource(R.string.review_ui_mode_custom_description)
                        }
                        val isSelected = when (presetKey) {
                            "DEFAULT" -> selectedPreset == "manual"
                            "FULL_MACHINE" -> selectedPreset == "wide"
                            "TURBO" -> selectedPreset == "auto"
                            "CUSTOM" -> catalog?.customPreset == true
                            else -> false
                        }
                        val selectPreset: () -> Unit = {
                            when (presetKey) {
                                "DEFAULT" -> { customExpanded = false; onSetGlobalSecurityPreset("manual") }
                                "FULL_MACHINE" -> { customExpanded = false; onSetGlobalSecurityPreset("wide") }
                                "TURBO" -> { customExpanded = false; onSetGlobalSecurityPreset("auto") }
                                "CUSTOM" -> { customExpanded = !customExpanded }
                            }
                        }
                        DsSettingsRow(
                            title = title,
                            subtitle = desc,
                            leading = {
                                DsRadioButton(
                                    selected = isSelected,
                                    onClick = selectPreset,
                                    modifier = Modifier.size(20.dp)
                                )
                            },
                            expanded = if (presetKey == "CUSTOM") (customExpanded || isSelected) else null,
                            onClick = selectPreset
                        )

                        if (presetKey == "CUSTOM") {
                            DsExpandableContent(expanded = customExpanded || isSelected) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = AntiGemDesign.spacing.lg,
                                            end = AntiGemDesign.spacing.lg,
                                            bottom = AntiGemDesign.spacing.lg
                                        ),
                                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                                ) {
                                    DsHairlineDivider()
                                    Text(
                                        text = stringResource(R.string.settings_dialog_terminal_command_execution),
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    ai.antigem.ui.designsystem.DsSlidingSelector(
                                        options = listOf(
                                            ai.antigem.ui.designsystem.DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_OFF", stringResource(R.string.settings_dialog_ask_every_time)),
                                            ai.antigem.ui.designsystem.DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_AUTO", "智能"),
                                            ai.antigem.ui.designsystem.DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX", "沙箱"),
                                            ai.antigem.ui.designsystem.DsSegmentOption("CASCADE_COMMANDS_AUTO_EXECUTION_EAGER", stringResource(R.string.settings_dialog_auto_run_eager))
                                        ),
                                        selected = activeAutoExec,
                                        onSelect = onSetGlobalCustomTerminalPolicy,
                                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                                        equalWidth = true,
                                        contentPadding = PaddingValues(3.dp),
                                        itemSpacing = 4.dp,
                                        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                        minItemHeight = 36.dp,
                                        textStyle = MaterialTheme.typography.labelMedium
                                    )

                                    Text(
                                        text = stringResource(R.string.settings_dialog_files_outside_workspace),
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    val selectedFilePolicy = when {
                                        activeFileAccess.contains("ALLOW", ignoreCase = true) -> "AGENT_SETTING_POLICY_ALLOW"
                                        activeFileAccess.contains("DENY", ignoreCase = true) -> "AGENT_SETTING_POLICY_DENY"
                                        activeFileAccess.contains("ASK", ignoreCase = true) -> "AGENT_SETTING_POLICY_ASK"
                                        else -> ""
                                    }
                                    ai.antigem.ui.designsystem.DsSlidingSelector(
                                        options = listOf(
                                            ai.antigem.ui.designsystem.DsSegmentOption("AGENT_SETTING_POLICY_ASK", stringResource(R.string.settings_dialog_ask)),
                                            ai.antigem.ui.designsystem.DsSegmentOption("AGENT_SETTING_POLICY_ALLOW", stringResource(R.string.settings_dialog_allow)),
                                            ai.antigem.ui.designsystem.DsSegmentOption("AGENT_SETTING_POLICY_DENY", stringResource(R.string.settings_dialog_deny))
                                        ),
                                        selected = selectedFilePolicy,
                                        onSelect = onSetGlobalCustomFileAccessPolicy,
                                        style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                                        equalWidth = true,
                                        contentPadding = PaddingValues(3.dp),
                                        itemSpacing = 4.dp,
                                        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                        minItemHeight = 36.dp,
                                        textStyle = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Sandbox & Advanced (collapsed by default to keep main page clean)
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            DsSectionHeader(title = "沙盒与高级规则")
            SettingsGroupCard(color = cardBg) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSettingsRow(
                        title = stringResource(R.string.settings_dialog_terminal_sandbox_isolation),
                        subtitle = if (activeSandbox) "开启后命令在 AGY 沙盒中运行" else "已关闭，命令直接执行",
                        trailing = {
                            DsSwitch(
                                checked = activeSandbox,
                                onCheckedChange = onSetGlobalTerminalSandbox
                            )
                        }
                    )

                    DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))

                    DsSettingsRow(
                        title = "自定义权限规则",
                        subtitle = "针对特定命令、MCP 工具或文件路径设置允许、拒绝或询问",
                        trailingText = "${allRules.size} 条",
                        expanded = rulesExpanded,
                        onClick = { rulesExpanded = !rulesExpanded }
                    )
                    DsExpandableContent(expanded = rulesExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = AntiGemDesign.spacing.lg,
                                    end = AntiGemDesign.spacing.lg,
                                    bottom = AntiGemDesign.spacing.lg
                                ),
                            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val filters = listOf(
                                        "ALL" to stringResource(R.string.permission_rule_filter_all),
                                        "command" to stringResource(R.string.review_ui_action_command),
                                        "mcp" to stringResource(R.string.review_ui_action_mcp),
                                        "read_file" to stringResource(R.string.review_ui_action_read_file),
                                        "write_file" to stringResource(R.string.review_ui_action_write_file)
                                    )
                                    filters.forEach { (key, label) ->
                                        val count = if (key == "ALL") allRules.size else allRules.count { it.action.equals(key, ignoreCase = true) }
                                        DsPresetChip(
                                            label = stringResource(R.string.permission_rule_filter_count, label, count),
                                            selected = selectedFilter == key,
                                            onClick = { selectedFilter = key }
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                DsButton(
                                    text = stringResource(R.string.settings_dialog_add_rule),
                                    onClick = { showAddRuleDialog = true },
                                    kind = DsButtonKind.PRIMARY,
                                    leadingIcon = DsRoundedIcons.Add,
                                    minHeight = 36.dp
                                )
                            }

                            if (filteredRules.isEmpty()) {
                                Text(
                                    text = if (allRules.isEmpty()) "暂无自定义规则，将使用上方全局安全预设。" else "当前筛选条件下没有规则。",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    filteredRules.forEach { rule ->
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            DsHairlineDivider()
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    DsStatusPill(
                                                        label = rule.actionLabelRes?.let { stringResource(it) } ?: rule.action,
                                                        tone = DsStatusTone.NEUTRAL
                                                    )
                                                    Spacer(modifier = Modifier.width(8.dp))
                                                    Text(
                                                        text = rule.pattern,
                                                        style = AntiGemDesign.typography.codeInline,
                                                        color = MaterialTheme.colorScheme.onSurface,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                }
                                                DsIconButton(
                                                    icon = DsRoundedIcons.Delete,
                                                    label = stringResource(R.string.settings_dialog_delete_rule),
                                                    onClick = { onRemovePermissionRule(rule.rawString) },
                                                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                                                    iconSize = 18.dp
                                                )
                                            }
                                            PermissionDecisionChoices(
                                                selected = rule.decision,
                                                onSelect = { decision ->
                                                    if (!rule.decision.equals(decision, ignoreCase = true)) {
                                                        onChangePermissionRuleDecision(rule.rawString, decision)
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))

                    val projectSummary = when {
                        isProjectsLoading && projectsList.isEmpty() -> "加载中"
                        projectsList.isEmpty() -> "暂无项目"
                        else -> "${projectsList.count { it.isInheritingGlobal }}/${projectsList.size} 继承全局"
                    }
                    DsSettingsRow(
                        title = "项目覆盖与继承",
                        subtitle = "按工作区项目单独覆盖权限或恢复继承全局策略",
                        trailingText = projectSummary,
                        expanded = projectsExpanded,
                        onClick = { projectsExpanded = !projectsExpanded }
                    )
                    DsExpandableContent(expanded = projectsExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = AntiGemDesign.spacing.lg,
                                    end = AntiGemDesign.spacing.lg,
                                    bottom = AntiGemDesign.spacing.lg
                                ),
                            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                        ) {
                            if (isProjectsLoading && projectsList.isEmpty()) {
                                DsLoadingRow(stringResource(R.string.bridge_ui_checking))
                            } else if (projectsList.isEmpty()) {
                                Text(
                                    text = "尚未注册任何工作区项目。",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                projectsList.forEach { project ->
                                    var itemExpanded by remember(project.id) { mutableStateOf(false) }
                                    DsHairlineDivider()
                                    DsSettingsRow(
                                        title = project.name.ifBlank { project.id },
                                        subtitle = project.id,
                                        trailing = {
                                            DsStatusPill(
                                                label = if (project.isInheritingGlobal) stringResource(R.string.settings_dialog_inherits_global) else stringResource(R.string.settings_dialog_custom_override),
                                                tone = if (project.isInheritingGlobal) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                                            )
                                        },
                                        expanded = itemExpanded,
                                        onClick = { itemExpanded = !itemExpanded }
                                    )
                                    DsExpandableContent(expanded = itemExpanded) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(bottom = AntiGemDesign.spacing.sm),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            if (!project.isInheritingGlobal) {
                                                DsButton(
                                                    text = stringResource(R.string.settings_dialog_set_to_inherit_global_settings),
                                                    onClick = {
                                                        onSetProjectInheritGlobal(project)
                                                        itemExpanded = false
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    kind = DsButtonKind.PRIMARY,
                                                    minHeight = 38.dp
                                                )
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                DsButton(
                                                    text = stringResource(R.string.settings_dialog_default),
                                                    onClick = { onSetProjectPreset(project, "manual"); itemExpanded = false },
                                                    modifier = Modifier.weight(1f),
                                                    kind = DsButtonKind.SECONDARY,
                                                    minHeight = 36.dp
                                                )
                                                DsButton(
                                                    text = stringResource(R.string.settings_dialog_machine),
                                                    onClick = { onSetProjectPreset(project, "wide"); itemExpanded = false },
                                                    modifier = Modifier.weight(1f),
                                                    kind = DsButtonKind.SECONDARY,
                                                    minHeight = 36.dp
                                                )
                                                DsButton(
                                                    text = stringResource(R.string.settings_dialog_turbo),
                                                    onClick = { onSetProjectPreset(project, "auto"); itemExpanded = false },
                                                    modifier = Modifier.weight(1f),
                                                    kind = DsButtonKind.SECONDARY,
                                                    minHeight = 36.dp
                                                )
                                            }
                                            Text("成果审阅", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            AgentModeSetting(
                                                options = listOf(
                                                    "ARTIFACT_REVIEW_MODE_UNSPECIFIED",
                                                    "ARTIFACT_REVIEW_MODE_ALWAYS",
                                                    "ARTIFACT_REVIEW_MODE_AUTO",
                                                    "ARTIFACT_REVIEW_MODE_TURBO"
                                                ),
                                                selected = project.artifactReviewMode ?: "ARTIFACT_REVIEW_MODE_UNSPECIFIED",
                                                label = { mode ->
                                                    when (mode) {
                                                        "ARTIFACT_REVIEW_MODE_UNSPECIFIED" -> "跟随全局"
                                                        "ARTIFACT_REVIEW_MODE_ALWAYS" -> "询问"
                                                        "ARTIFACT_REVIEW_MODE_AUTO" -> "智能"
                                                        else -> "自动"
                                                    }
                                                },
                                                description = { mode ->
                                                    when (mode) {
                                                        "ARTIFACT_REVIEW_MODE_UNSPECIFIED" -> "跟随全局成果审阅策略"
                                                        "ARTIFACT_REVIEW_MODE_ALWAYS" -> "请求人工审阅"
                                                        "ARTIFACT_REVIEW_MODE_AUTO" -> "由助手决定是否请求审阅"
                                                        else -> "无需人工审阅"
                                                    }
                                                },
                                                onSelect = { mode -> onSetProjectReview(project, mode) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showAddRuleDialog) {
            AddPermissionRuleDialog(
                onDismiss = { showAddRuleDialog = false },
                onAdd = { act, pat, dec ->
                    onAddPermissionRule(act, pat, dec)
                    showAddRuleDialog = false
                }
            )
        }
    }
}

private data class PermissionGrantRule(
    val action: String,
    val pattern: String,
    val decision: String,
    val rawString: String
) {
    val actionLabelRes: Int?
        get() = when (action.lowercase()) {
            "command" -> R.string.review_ui_action_command
            "mcp" -> R.string.review_ui_action_mcp
            "read_file" -> R.string.review_ui_action_read_file
            "write_file" -> R.string.review_ui_action_write_file
            else -> null
        }

    companion object {
        fun parse(raw: String, decision: String): PermissionGrantRule {
            val parenStart = raw.indexOf('(')
            val parenEnd = raw.lastIndexOf(')')
            if (parenStart != -1 && parenEnd > parenStart) {
                val action = raw.substring(0, parenStart).trim()
                val pattern = raw.substring(parenStart + 1, parenEnd).trim()
                return PermissionGrantRule(action, pattern, decision.uppercase(), raw)
            }
            return PermissionGrantRule("command", raw, decision.uppercase(), raw)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddPermissionRuleDialog(
    onDismiss: () -> Unit,
    onAdd: (action: String, pattern: String, decision: String) -> Unit
) {
    var selectedAction by remember { mutableStateOf("command") }
    var patternText by remember { mutableStateOf("") }
    var selectedDecision by remember { mutableStateOf("ALLOW") }

    val quickTemplates = remember(selectedAction) {
        when (selectedAction) {
            "command" -> listOf("*", "npm*", "git*", "python3*", "cargo*", "rm*")
            "mcp" -> listOf("*", "local_tools/*", "filesystem/*", "test_memory/*")
            "read_file" -> listOf("*", "/home/cat/.gemini", "/opt/*", "/tmp/*")
            "write_file" -> listOf("*", "/home/cat/extra/*", "/tmp/*")
            else -> listOf("*")
        }
    }

    val actionOptions = listOf(
        Triple("command", stringResource(R.string.review_ui_action_command), stringResource(R.string.review_ui_action_command_description)),
        Triple("mcp", stringResource(R.string.review_ui_action_mcp), stringResource(R.string.review_ui_action_mcp_description)),
        Triple("read_file", stringResource(R.string.review_ui_action_read_file), stringResource(R.string.review_ui_action_read_file_description)),
        Triple("write_file", stringResource(R.string.review_ui_action_write_file), stringResource(R.string.review_ui_action_write_file_description))
    )

    DsConfirmDialog(
        title = stringResource(R.string.settings_dialog_add_permission_grant_rule),
        confirmLabel = stringResource(R.string.settings_dialog_save_rule),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { onAdd(selectedAction, patternText.trim(), selectedDecision) },
        onDismiss = onDismiss,
        confirmEnabled = patternText.isNotBlank()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Step 1: Select Action
            Text(stringResource(R.string.settings_dialog_1_operation_type), style = AntiGemDesign.typography.rowTitle)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
                    options = actionOptions.map { (key, label, _) -> ai.antigem.ui.designsystem.DsSegmentOption(key, label) },
                    selected = selectedAction,
                    onSelect = { key ->
                        selectedAction = key
                        if (patternText.isBlank() || patternText == "*") {
                            patternText = if (key == "mcp" || key == "command") "*" else ""
                        }
                    }
                )
                actionOptions.firstOrNull { it.first == selectedAction }?.third?.takeIf { it.isNotBlank() }?.let { desc ->
                    Text(desc, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // Step 2: Target Pattern
            Text(stringResource(R.string.settings_dialog_2_target_pattern), style = AntiGemDesign.typography.rowTitle)
            DsTextField(
                value = patternText,
                onValueChange = { patternText = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = when (selectedAction) {
                    "command" -> stringResource(R.string.settings_dialog_e_g_npm_git)
                    "mcp" -> stringResource(R.string.settings_dialog_e_g_local_tools)
                    "read_file" -> stringResource(R.string.settings_dialog_e_g_home_cat_gemini)
                    "write_file" -> stringResource(R.string.settings_dialog_e_g_home_cat_extra)
                    else -> stringResource(R.string.settings_dialog_e_g)
                },
                singleLine = true
            )

            // Quick Templates
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                quickTemplates.forEach { tpl ->
                    DsPresetChip(
                        label = tpl,
                        selected = patternText == tpl,
                        onClick = { patternText = tpl }
                    )
                }
            }

            // Step 3: Decision
            Text(stringResource(R.string.settings_dialog_3_policy_decision), style = AntiGemDesign.typography.rowTitle)
            PermissionDecisionChoices(
                selected = selectedDecision,
                onSelect = { selectedDecision = it }
            )

            // Preview
            if (patternText.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.settings_dialog_rule, selectedAction.toString(), (patternText.trim()).toString(), selectedDecision.toString()),
                        style = AntiGemDesign.typography.codeInline,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
        }
    }
}

/** Explicit tap selection: permission changes must not be committed by a drag gesture. */
@Composable
private fun PermissionDecisionChoices(
    selected: String,
    onSelect: (String) -> Unit
) {
    val decisions = listOf(
        "ALLOW" to stringResource(R.string.settings_dialog_allow),
        "DENY" to stringResource(R.string.settings_dialog_deny),
        "ASK" to stringResource(R.string.settings_dialog_ask)
    )
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
    ) {
        decisions.forEach { (key, label) ->
            DsPresetChip(
                label = label,
                selected = selected.equals(key, ignoreCase = true),
                onClick = { onSelect(key) }
            )
        }
    }
}

@Composable
private fun PermissionRefreshAction(loading: Boolean, onRefresh: () -> Unit) {
    DsIconButton(
        icon = DsRoundedIcons.Refresh,
        label = stringResource(R.string.agent_sheet_ui_refresh),
        onClick = onRefresh,
        tint = MaterialTheme.colorScheme.onSurface,
        iconSize = 20.dp,
        loading = loading,
        loadingIndicatorSize = 18.dp
    )
}
