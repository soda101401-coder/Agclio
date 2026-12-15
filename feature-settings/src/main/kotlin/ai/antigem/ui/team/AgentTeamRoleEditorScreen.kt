@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.agent.team.AgentTeamRepository
import ai.antigem.data.agent.team.TeamRoleRecord
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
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
    onDismiss: () -> Unit,
    onSave: (
        idInput: String,
        displayName: String,
        summary: String,
        agentKind: AgentKind,
        modelId: String,
        enabled: Boolean,
        markdownContent: String,
    ) -> Unit,
    onDelete: (() -> Unit)?,
    onResetBuiltIn: (() -> Unit)?,
) {
    val isNew = existingRole == null
    var displayName by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.displayName.orEmpty())
    }
    var roleIdInput by remember(existingRole?.id) {
        mutableStateOf(existingRole?.config?.id.orEmpty())
    }
    var roleIdManuallyEdited by remember(existingRole?.id) { mutableStateOf(!isNew) }
    val agentKind = AgentKind.AGY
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

    var confirmDelete by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }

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
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = background,
    ) {
        DsPageFrame(
            containerColor = background,
            insets = WindowInsets.safeDrawing,
            overlayHeader = true,
            header = {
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
                    onNavigateBack = onDismiss,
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
            },
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .bouncyVerticalScroll(scrollState)
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(
                        start = AgclioDesign.spacing.lg,
                        top = AgclioDesign.spacing.md + headerHeight,
                        end = AgclioDesign.spacing.lg,
                        bottom = AgclioDesign.spacing.xxl,
                    ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg),
            ) {
                // Section 1: Role Metadata
                DsSectionHeader(title = stringResource(R.string.agent_team_editor_metadata_section))

                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                    DsTextField(
                        value = displayName,
                        onValueChange = { next ->
                            displayName = next
                            if (isNew && !roleIdManuallyEdited) {
                                roleIdInput = AgentTeamRepository.sanitizeRoleId(next)
                            }
                        },
                        singleLine = true,
                        label = stringResource(R.string.agent_team_editor_name_label),
                        placeholder = stringResource(R.string.agent_team_editor_name_placeholder),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsTextField(
                        value = roleIdInput,
                        onValueChange = { next ->
                            if (isNew) {
                                roleIdManuallyEdited = true
                                roleIdInput = next
                            }
                        },
                        singleLine = true,
                        readOnly = !isNew,
                        enabled = isNew,
                        label = stringResource(R.string.agent_team_editor_id_label),
                        placeholder = stringResource(R.string.agent_team_editor_id_placeholder),
                        isError = isNew && (roleIdInput.isNotBlank() || displayName.isNotBlank()) && !hasValidSlug,
                        supportingText = when {
                            !isNew -> stringResource(R.string.agent_team_editor_id_locked)
                            hasValidSlug -> stringResource(R.string.agent_team_editor_id_supporting, resolvedFileName)
                            else -> stringResource(R.string.agent_team_editor_id_invalid)
                        },
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsSettingsRow(
                        title = stringResource(R.string.agent_team_editor_provider_label),
                        trailingText = agentKind.label(),
                    )

                    DsTextField(
                        value = modelId,
                        onValueChange = { modelId = it },
                        singleLine = true,
                        label = stringResource(R.string.agent_team_editor_model_label),
                        placeholder = stringResource(R.string.agent_team_editor_model_placeholder),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsTextField(
                        value = summary,
                        onValueChange = { summary = it },
                        singleLine = true,
                        label = stringResource(R.string.agent_team_editor_summary_label),
                        placeholder = stringResource(R.string.agent_team_editor_summary_placeholder),
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsSettingsGroup(count = 1) {
                        DsSettingsRow(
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
                    DsSettingsRow(
                        destructive = true,
                        title = stringResource(R.string.agent_team_reset_role),
                        subtitle = stringResource(R.string.agent_team_reset_role_detail),
                        icon = DsRoundedIcons.Refresh,
                        onClick = { confirmReset = true },
                    )
                }
                if (onDelete != null) {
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
