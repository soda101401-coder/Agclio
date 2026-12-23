package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Shared Group Files / Knowledge subpage: documents, specs, or code snippets visible to every member.
 */
@Composable
internal fun TeamDotGroupFilesContent(
    threadId: String,
    files: List<TeamDotGroupFile>,
    onBack: () -> Unit,
    onAddFile: suspend (title: String, content: String) -> Boolean,
    onRemoveFile: (String) -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var pendingRemovalId by remember(threadId) { mutableStateOf<String?>(null) }
    var saving by remember(threadId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    DsSheetHeader(
        title = stringResource(R.string.team_dot_group_files_title),
        subtitle = stringResource(R.string.team_dot_group_files_subtitle),
        leading = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.agent_approval_panel_back),
                onClick = onBack,
                size = 34.dp,
                iconSize = 18.dp,
            )
        },
        actions = {
            DsTopBarExpandButton(
                expanded = adding,
                onToggle = {
                    if (adding) {
                        adding = false
                        title = ""
                        content = ""
                    } else {
                        adding = true
                    }
                },
                contentDescription = stringResource(R.string.team_dot_group_files_add_action),
            )
        },
    )
    DsSheetScrollColumn(
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.screenHorizontal,
            vertical = AgclioDesign.spacing.md,
        ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        DsTopBarExpandCard(
            expanded = adding,
            title = stringResource(R.string.team_dot_group_files_add_action),
            label = "team_dot_add_group_file_card",
        ) {
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.team_dot_group_file_title_label),
                    value = title,
                    onValueChange = { title = it.take(TeamDotPreferences.MAX_GROUP_FILE_TITLE_CHARS) },
                    placeholder = stringResource(R.string.team_dot_group_file_title_placeholder),
                    showDivider = false,
                )
            }
            DsTextField(
                value = content,
                onValueChange = { content = it.take(TeamDotPreferences.MAX_GROUP_FILE_CONTENT_CHARS) },
                label = stringResource(R.string.team_dot_group_file_content_label),
                placeholder = stringResource(R.string.team_dot_group_file_content_placeholder),
                singleLine = false,
                minLines = 4,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
            )
            DsActionPair(
                secondaryLabel = stringResource(R.string.team_dot_clear_history_cancel),
                primaryLabel = stringResource(R.string.team_dot_action_save),
                primaryEnabled = !saving && title.isNotBlank() && content.isNotBlank(),
                onSecondary = {
                    adding = false
                    title = ""
                    content = ""
                },
                onPrimary = {
                    if (!saving) {
                        val submittedTitle = title
                        val submittedContent = content
                        saving = true
                        scope.launch {
                            try {
                                if (onAddFile(submittedTitle, submittedContent) &&
                                    title == submittedTitle && content == submittedContent
                                ) {
                                    adding = false
                                    title = ""
                                    content = ""
                                }
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
            )
        }

        if (files.isEmpty() && !adding) {
            DsEmptyState(
                icon = DsRoundedIcons.File,
                title = stringResource(R.string.team_dot_group_files_empty),
                kind = DsEmptyStateKind.INLINE,
            )
        } else if (files.isNotEmpty()) {
            DsSectionHeader(title = stringResource(R.string.team_dot_group_files_list_header, files.size))
            DsSettingsGroup(count = files.size) { index ->
                val f = files[index]
                DsSettingsRow(
                    title = f.title,
                    subtitle = f.content.replace('\n', ' ').trim(),
                    icon = DsRoundedIcons.File,
                    trailing = {
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.team_dot_group_file_remove_label, f.title),
                            tint = MaterialTheme.colorScheme.error,
                            iconSize = 18.dp,
                            onClick = { pendingRemovalId = f.id },
                        )
                    },
                )
            }
        }
        DsSectionFooter(text = stringResource(R.string.team_dot_group_files_footer))
    }

    files.firstOrNull { it.id == pendingRemovalId }?.let { file ->
        DsConfirmDialog(
            title = stringResource(R.string.team_dot_group_file_remove_title),
            message = stringResource(R.string.team_dot_group_file_remove_message, file.title),
            confirmLabel = stringResource(R.string.team_dot_action_delete),
            dismissLabel = stringResource(R.string.team_dot_clear_history_cancel),
            destructive = true,
            onConfirm = {
                if (pendingRemovalId == file.id) {
                    pendingRemovalId = null
                    onRemoveFile(file.id)
                }
            },
            onDismiss = { pendingRemovalId = null },
        )
    }
}
