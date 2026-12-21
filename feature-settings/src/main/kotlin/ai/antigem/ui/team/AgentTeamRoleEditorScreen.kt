@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.AgentTeamRepository
import ai.antigem.data.agent.team.TeamRoleRecord
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.ui.text.input.ImeAction
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import ai.antigem.ui.settings.SettingsSheet
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import ai.antigem.ui.designsystem.dsHeldImePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Full-screen Role Detail & Independent Markdown Editor (岗位详情与独立 MD 编辑器).
 */
@Composable
internal fun AgentTeamRoleEditorScreen(
    existingRole: TeamRoleRecord?,
    rolesDirectoryPath: String,
    teamModelCatalog: (AgentKind, String?) -> List<AiModel> = { _, _ -> emptyList() },
    operationFailed: Boolean,
    onDismiss: () -> Unit,
    onSave: (
        idInput: String,
        displayName: String,
        summary: String,
        agentKind: AgentKind,
        acpProviderId: String?,
        modelId: String,
        enabled: Boolean,
        markdownContent: String,
    ) -> Unit,
    onDelete: (() -> Unit)?,
    onResetBuiltIn: (() -> Unit)?,
) {
    val context = LocalContext.current
    val isNew = existingRole == null
    val originalConfig = remember(existingRole?.id) { existingRole?.config }
    var displayName by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.displayName.orEmpty())
    }
    var roleIdInput by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.id.orEmpty())
    }
    var roleIdManuallyEdited by remember(existingRole?.id) { mutableStateOf(!isNew) }
    var agentKind by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.agentKind ?: AgentKind.AGY)
    }
    var acpProviderId by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.acpProviderId?.trim()?.takeIf { it.isNotEmpty() })
    }
    var modelId by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.modelId.orEmpty())
    }
    var summary by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.summary.orEmpty())
    }
    var enabled by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.enabled ?: false)
    }
    var markdownContent by remember(existingRole?.id, existingRole?.markdownContent) {
        mutableStateOf(existingRole?.markdownContent.orEmpty())
    }

    var showEngineSheet by remember { mutableStateOf(false) }
    var showModelSheet by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var confirmDiscard by remember(existingRole?.id) { mutableStateOf(false) }
    val hasUnsavedChanges = displayName != originalConfig?.displayName.orEmpty() ||
        roleIdInput != originalConfig?.id.orEmpty() ||
        agentKind != (originalConfig?.agentKind ?: AgentKind.AGY) ||
        acpProviderId != originalConfig?.acpProviderId?.trim()?.takeIf { it.isNotEmpty() } ||
        modelId != originalConfig?.modelId.orEmpty() ||
        summary != originalConfig?.summary.orEmpty() ||
        enabled != (originalConfig?.enabled ?: false) ||
        markdownContent != existingRole?.markdownContent.orEmpty()
    val requestDismiss: () -> Unit = {
        if (hasUnsavedChanges) confirmDiscard = true else onDismiss()
    }

    val allAcpProviders by remember(context) { AcpPreferences.get(context).providers }.collectAsState()
    val customAcpProviders = remember(allAcpProviders) {
        allAcpProviders.filter { it.enabled && it.id != "agy" && !it.usesAgyAccount }
    }
    val selectedCustomAcp = remember(customAcpProviders, acpProviderId) {
        acpProviderId?.let { id -> customAcpProviders.firstOrNull { it.id == id } }
    }
    val providerDisplayName = selectedCustomAcp?.name?.ifBlank { selectedCustomAcp.id }
        ?: acpProviderId
        ?: agentKind.label()

    val availableModels = remember(agentKind, acpProviderId, showModelSheet) {
        teamModelCatalog(agentKind, acpProviderId)
    }
    val selectedModelLabel = remember(modelId, availableModels) {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) null
        else availableModels.firstOrNull { it.id == trimmed }?.displayName?.ifBlank { trimmed } ?: trimmed
    }

    val resolvedSlug = remember(roleIdInput, displayName, isNew) {
        if (!isNew) existingRole!!.id
        else AgentTeamRepository.sanitizeRoleId(roleIdInput.ifBlank { displayName })
    }
    val resolvedFileName = if (resolvedSlug.isNotEmpty()) "$resolvedSlug.md" else "<role-id>.md"
    val resolvedFullPath = existingRole?.markdownPath
        ?: "$rolesDirectoryPath/$resolvedFileName"

    val hasValidSlug = resolvedSlug.isNotEmpty()
    val canSave = displayName.isNotBlank() && hasValidSlug && (!enabled || markdownContent.isNotBlank())
    val background = dsGroupedCanvasColor()
    val fieldColors = dsTextFieldColors(dsGroupedCardColor())
    val scrollState = rememberScrollState()

    DsFullScreenDialog(
        onDismissRequest = requestDismiss,
        systemBarSurfaceColor = background,
        dismissOnBackPress = !hasUnsavedChanges,
    ) {
        // A dirty Back opens confirmation without committing the editor's exit animation.
        BackHandler(enabled = hasUnsavedChanges, onBack = requestDismiss)
        DsPageFrame(
            containerColor = background,
            insets = WindowInsets.safeDrawing,
            overlayHeader = true,
            header = {
                Column {
                    DsTopBar(
                        title = if (isNew) {
                            stringResource(R.string.agent_team_editor_new_title)
                        } else {
                            existingRole!!.config.displayName.ifBlank {
                                stringResource(R.string.agent_team_editor_edit_title)
                            }
                        },
                        navigationIcon = DsRoundedIcons.Back,
                        navigationDescription = stringResource(R.string.agent_approval_panel_back),
                        onNavigateBack = requestDismiss,
                        scrolled = scrollState.value > 0,
                    ) {
                        DsButton(
                            text = stringResource(R.string.agent_team_editor_save),
                            onClick = {
                                onSave(
                                    resolvedSlug,
                                    displayName.trim(),
                                    summary.trim(),
                                    agentKind,
                                    acpProviderId,
                                    modelId.trim(),
                                    enabled,
                                    markdownContent,
                                )
                            },
                            kind = DsButtonKind.PRIMARY,
                            size = DsButtonSize.COMPACT,
                            enabled = canSave,
                        )
                    }
                    if (operationFailed) {
                        DsHintBanner(
                            text = stringResource(R.string.agent_team_feedback_error),
                            modifier = Modifier.padding(horizontal = ai.antigem.ui.settings.SettingsDesign.PageGutter),
                            tone = DsStatusTone.DANGER,
                        )
                    }
                }
            },
        ) {
            ai.antigem.ui.settings.SettingsPageBody(
                modifier = Modifier.dsHeldImePadding(),
                scrollState = scrollState,
            ) {
                // Section 1: Role Metadata
                DsSectionHeader(title = stringResource(R.string.agent_team_editor_metadata_section))

                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                    DsFormGroup {
                        DsFormFieldRow(
                            label = stringResource(R.string.agent_team_editor_name_label),
                            value = displayName,
                            onValueChange = { next ->
                                displayName = next
                                if (isNew && !roleIdManuallyEdited) {
                                    roleIdInput = AgentTeamRepository.sanitizeRoleId(next)
                                }
                            },
                            placeholder = stringResource(R.string.agent_team_editor_name_placeholder),
                            required = true,
                            imeAction = ImeAction.Next,
                            showDivider = true,
                        )
                        DsFormFieldRow(
                            label = stringResource(R.string.agent_team_editor_id_label),
                            value = roleIdInput,
                            onValueChange = { next ->
                                if (isNew) {
                                    roleIdManuallyEdited = true
                                    roleIdInput = next
                                }
                            },
                            placeholder = stringResource(R.string.agent_team_editor_id_placeholder),
                            readOnly = !isNew,
                            enabled = isNew,
                            isError = isNew && (roleIdInput.isNotBlank() || displayName.isNotBlank()) && !hasValidSlug,
                            supportingText = when {
                                !isNew -> stringResource(R.string.agent_team_editor_id_locked)
                                hasValidSlug -> stringResource(R.string.agent_team_editor_id_supporting, resolvedFileName)
                                else -> stringResource(R.string.agent_team_editor_id_invalid)
                            },
                            imeAction = ImeAction.Next,
                            showDivider = true,
                        )
                        DsFormFieldRow(
                            label = stringResource(R.string.agent_team_editor_summary_label),
                            value = summary,
                            onValueChange = { summary = it },
                            placeholder = stringResource(R.string.agent_team_editor_summary_placeholder),
                            showDivider = false,
                        )
                    }

                    DsSettingsGroup(count = 3) { index ->
                        when (index) {
                            0 -> DsSettingsRow(
                                title = stringResource(R.string.agent_team_editor_provider_label),
                                leading = {
                                    if (acpProviderId != null) {
                                        Icon(
                                            imageVector = DsRoundedIcons.Hub,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    } else {
                                        AgentBrandLogo(
                                            agent = agentKind,
                                            size = 20.dp,
                                        )
                                    }
                                },
                                trailingText = providerDisplayName,
                                showChevron = true,
                                onClick = { showEngineSheet = true },
                            )
                            1 -> DsSettingsRow(
                                title = stringResource(R.string.agent_team_editor_model_picker_label),
                                trailingText = selectedModelLabel
                                    ?: stringResource(R.string.agent_team_editor_model_default_title),
                                showChevron = true,
                                onClick = { showModelSheet = true },
                            )
                            else -> DsSettingsRow(
                                title = stringResource(R.string.agent_team_editor_enabled_title),
                                subtitle = stringResource(R.string.agent_team_editor_enabled_subtitle),
                                trailing = {
                                    DsSwitch(
                                        checked = enabled,
                                        onCheckedChange = { enabled = it },
                                    )
                                },
                                onClick = { enabled = !enabled },
                            )
                        }
                    }

                    val missingAcpId = acpProviderId
                    if (missingAcpId != null && selectedCustomAcp == null) {
                        DsHintBanner(
                            text = stringResource(R.string.agent_team_editor_provider_disabled_hint, missingAcpId),
                            tone = DsStatusTone.WARNING,
                        )
                    }

                    DsFormGroup {
                        DsFormFieldRow(
                            label = stringResource(R.string.agent_team_editor_model_label),
                            value = modelId,
                            onValueChange = { modelId = it },
                            placeholder = stringResource(R.string.agent_team_editor_model_placeholder),
                            showDivider = false,
                        )
                    }
                }

                // Section 2: Independent Markdown Job Description Editor (岗位职责 .md)
                DsSectionHeader(
                    title = stringResource(R.string.agent_team_editor_markdown_section),
                    subtitle = resolvedFullPath,
                    trailing = {
                        DsButton(
                            text = stringResource(R.string.agent_team_editor_insert_template),
                            onClick = {
                                markdownContent = AgentTeamRepository.buildRoleMarkdownTemplate(
                                    displayName = displayName,
                                    summary = summary,
                                )
                            },
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    },
                )

                DsGroupedCard(
                    contentPadding = PaddingValues(AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    val monoStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    BasicTextField(
                        value = markdownContent,
                        onValueChange = { markdownContent = it },
                        textStyle = monoStyle,
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        minLines = 12,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 240.dp),
                        decorationBox = { innerTextField ->
                            Box(Modifier.fillMaxWidth()) {
                                if (markdownContent.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.agent_team_editor_markdown_placeholder),
                                        style = monoStyle.copy(
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        ),
                                    )
                                }
                                innerTextField()
                            }
                        },
                    )
                    val lineCount = if (markdownContent.isEmpty()) 0 else markdownContent.count { it == '\n' } + 1
                    Text(
                        text = stringResource(
                            R.string.agent_team_editor_stats,
                            lineCount,
                            markdownContent.length,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Section 3: Delete custom role or reset built-in role
                if (onResetBuiltIn != null) {
                    DsSettingsGroup(count = 1) {
                        DsSettingsRow(
                            destructive = true,
                            title = stringResource(R.string.agent_team_reset_role),
                            subtitle = stringResource(R.string.agent_team_reset_role_detail),
                            icon = DsRoundedIcons.Refresh,
                            onClick = { confirmReset = true },
                        )
                    }
                }
                if (onDelete != null) {
                    DsSettingsGroup(count = 1) {
                        DsSettingsRow(
                            destructive = true,
                            title = stringResource(R.string.agent_team_delete_role),
                            subtitle = stringResource(R.string.agent_team_delete_role_detail),
                            icon = DsRoundedIcons.Delete,
                            onClick = { confirmDelete = true },
                        )
                    }
                }
            }
        }
    }

    if (showEngineSheet) {
        SettingsSheet(
            title = stringResource(R.string.agent_team_editor_provider_sheet_title),
            onDismiss = { showEngineSheet = false },
        ) {
            DsSectionHeader(title = stringResource(R.string.agent_team_editor_provider_builtin_section))
            val builtInEngines = AgentKind.entries
            DsSettingsGroup(count = builtInEngines.size) { index ->
                val kind = builtInEngines[index]
                val selected = acpProviderId == null && agentKind == kind
                DsSettingsRow(
                    title = kind.label(),
                    leading = {
                        AgentBrandLogo(
                            agent = kind,
                            size = 22.dp,
                        )
                    },
                    trailing = if (selected) {
                        { DsSelectionCheck() }
                    } else null,
                    onClick = {
                        if (acpProviderId != null || agentKind != kind) {
                            modelId = ""
                        }
                        agentKind = kind
                        acpProviderId = null
                        showEngineSheet = false
                    },
                )
            }

            if (customAcpProviders.isNotEmpty()) {
                DsSectionHeader(title = stringResource(R.string.agent_team_editor_provider_custom_acp_section))
                DsSettingsGroup(count = customAcpProviders.size) { index ->
                    val provider = customAcpProviders[index]
                    val selected = acpProviderId == provider.id
                    val commandSubtitle = provider.command.joinToString(" ").takeIf { it.isNotBlank() }
                    DsSettingsRow(
                        title = provider.name.ifBlank { provider.id },
                        subtitle = commandSubtitle,
                        icon = DsRoundedIcons.Hub,
                        trailing = if (selected) {
                            { DsSelectionCheck() }
                        } else null,
                        onClick = {
                            if (acpProviderId != provider.id) {
                                modelId = ""
                            }
                            agentKind = AgentKind.AGY
                            acpProviderId = provider.id
                            showEngineSheet = false
                        },
                    )
                }
            }
        }
    }

    if (showModelSheet) {
        SettingsSheet(
            title = stringResource(R.string.agent_team_editor_model_sheet_title),
            subtitle = providerDisplayName,
            onDismiss = { showModelSheet = false },
        ) {
            DsSettingsGroup(count = 1 + availableModels.size) { index ->
                if (index == 0) {
                    DsSettingsRow(
                        title = stringResource(R.string.agent_team_editor_model_default_title),
                        subtitle = stringResource(R.string.agent_team_editor_model_default_subtitle),
                        trailing = if (modelId.isBlank()) {
                            { DsSelectionCheck() }
                        } else null,
                        onClick = {
                            modelId = ""
                            showModelSheet = false
                        },
                    )
                } else {
                    val model = availableModels[index - 1]
                    val title = model.displayName.ifBlank { model.id }
                    val subtitle = model.id.takeIf { it != title }
                    val selected = modelId.trim() == model.id
                    DsSettingsRow(
                        title = title,
                        subtitle = subtitle,
                        trailing = if (selected) {
                            { DsSelectionCheck() }
                        } else null,
                        onClick = {
                            modelId = model.id
                            showModelSheet = false
                        },
                    )
                }
            }

            if (availableModels.isEmpty()) {
                DsHintBanner(
                    text = stringResource(R.string.agent_team_editor_model_empty_hint),
                    tone = DsStatusTone.NEUTRAL,
                )
            }
        }
    }

    if (confirmDiscard) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_context_ui_discard_title),
            message = stringResource(R.string.agclio_context_ui_unsaved),
            confirmLabel = stringResource(R.string.agclio_context_ui_discard),
            dismissLabel = stringResource(R.string.agclio_context_ui_continue),
            destructive = true,
            onConfirm = { confirmDiscard = false; onDismiss() },
            onDismiss = { confirmDiscard = false },
        )
    }

    if (confirmDelete && existingRole != null && onDelete != null) {
        DsConfirmDialog(
            title = stringResource(R.string.agent_team_delete_confirm_title, existingRole.config.displayName),
            message = stringResource(R.string.agent_team_delete_confirm_message, existingRole.markdownFileName),
            confirmLabel = stringResource(R.string.agent_team_confirm_delete),
            dismissLabel = stringResource(R.string.agent_team_confirm_cancel),
            destructive = true,
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
            onDismiss = { confirmDelete = false },
        )
    }

    if (confirmReset && existingRole != null && onResetBuiltIn != null) {
        DsConfirmDialog(
            title = stringResource(R.string.agent_team_reset_confirm_title, existingRole.config.displayName),
            message = stringResource(R.string.agent_team_reset_confirm_message, existingRole.markdownFileName),
            confirmLabel = stringResource(R.string.agent_team_confirm_reset),
            dismissLabel = stringResource(R.string.agent_team_confirm_cancel),
            destructive = true,
            onConfirm = {
                confirmReset = false
                onResetBuiltIn()
            },
            onDismiss = { confirmReset = false },
        )
    }
}
