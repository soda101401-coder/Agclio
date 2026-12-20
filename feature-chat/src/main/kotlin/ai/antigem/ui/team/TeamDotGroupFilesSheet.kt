package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Shared Group Files / Knowledge sheet: documents, specs, or code snippets visible to every member.
 */
@Composable
internal fun TeamDotGroupFilesSheet(
    files: List<TeamDotGroupFile>,
    onDismiss: () -> Unit,
    onAddFile: (title: String, content: String) -> Unit,
    onRemoveFile: (String) -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetHeader(
            title = stringResource(R.string.team_dot_group_files_title),
            subtitle = stringResource(R.string.team_dot_group_files_subtitle),
            actions = {
                if (!adding) {
                    DsButton(
                        text = stringResource(R.string.team_dot_group_files_add_action),
                        onClick = { adding = true },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT,
                        leadingIcon = DsRoundedIcons.Add,
                    )
                }
            },
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (adding) {
                DsTextField(
                    value = title,
                    onValueChange = { title = it.take(TeamDotPreferences.MAX_GROUP_FILE_TITLE_CHARS) },
                    label = stringResource(R.string.team_dot_group_file_title_label),
                    placeholder = stringResource(R.string.team_dot_group_file_title_placeholder),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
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
                    primaryEnabled = title.isNotBlank() && content.isNotBlank(),
                    onSecondary = {
                        adding = false
                        title = ""
                        content = ""
                    },
                    onPrimary = {
                        onAddFile(title, content)
                        adding = false
                        title = ""
                        content = ""
                    },
                )
            }

            if (files.isEmpty() && !adding) {
                Text(
                    text = stringResource(R.string.team_dot_group_files_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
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
                            Icon(
                                imageVector = DsRoundedIcons.Delete,
                                contentDescription = stringResource(R.string.team_dot_action_delete),
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                                    .clickable { onRemoveFile(f.id) }
                                    .padding(4.dp)
                                    .size(18.dp),
                            )
                        },
                    )
                }
            }
            DsSectionFooter(text = stringResource(R.string.team_dot_group_files_footer))
        }
    }
}
