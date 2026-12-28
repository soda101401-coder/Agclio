package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsTextField
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

/** List, file detail, and create form share the group information sheet. */
@Composable
internal fun TeamDotGroupFilesContent(
    threadId: String,
    files: List<TeamDotGroupFile>,
    onBack: () -> Unit,
    onAddFile: suspend (title: String, content: String) -> Boolean,
    onRemoveFile: (String) -> Unit,
): Unit = key(threadId) {
    var adding by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var pendingRemovalId by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pageState = rememberSaveableStateHolder()
    val selected = selectedId?.let { id -> files.firstOrNull { it.id == id } }
    val showingSubpage = adding || selected != null

    fun closeForm() {
        adding = false
        title = ""
        content = ""
    }
    fun goBack() {
        if (saving) return
        when {
            adding -> closeForm()
            selected != null -> selectedId = null
            else -> onBack()
        }
    }
    fun save() {
        if (saving || title.isBlank() || content.isBlank()) return
        val submittedTitle = title
        val submittedContent = content
        saving = true
        scope.launch {
            try {
                if (onAddFile(submittedTitle, submittedContent)) closeForm()
            } finally {
                saving = false
            }
        }
    }

    BackHandler(enabled = showingSubpage, onBack = ::goBack)
    Column(modifier = Modifier.fillMaxSize()) {
    DsSheetHeader(
        title = when {
            adding -> stringResource(R.string.team_dot_group_files_add_action)
            selected != null -> selected.title
            else -> stringResource(R.string.team_dot_group_files_title)
        },
        subtitle = if (showingSubpage) null else stringResource(R.string.team_dot_group_files_count, files.size),
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        leading = {
            DsIconButton(
                icon = if (adding) DsRoundedIcons.Close else DsRoundedIcons.Back,
                label = stringResource(
                    if (adding) R.string.team_dot_clear_history_cancel else R.string.agent_approval_panel_back
                ),
                enabled = !saving,
                onClick = ::goBack,
            )
        },
        actions = if (selected == null) {
            {
                DsIconButton(
                    icon = if (adding) DsRoundedIcons.Check else DsRoundedIcons.Add,
                    label = stringResource(if (adding) R.string.team_dot_action_save else R.string.team_dot_group_files_add_action),
                    enabled = !saving && (!adding || (title.isNotBlank() && content.isNotBlank())),
                    loading = saving,
                    onClick = { if (adding) save() else adding = true },
                )
            }
        } else null,
    )
    DsMorphingContent(
        targetState = adding to selected,
        modifier = Modifier.fillMaxWidth().weight(1f),
        direction = { _, (form, file) -> if (form || file != null) 1 else -1 },
        contentKey = { (form, file) -> if (form) "edit" else file?.let { "file:${it.id}" } ?: "list" },
        label = "team_dot_group_files_route",
    ) { (form, file) ->
        pageState.SaveableStateProvider(if (form) "edit" else file?.let { "file:${it.id}" } ?: "list") {
            DsSheetScrollColumn(
                contentPadding = PaddingValues(
                    horizontal = AgclioDesign.spacing.screenHorizontal,
                    vertical = AgclioDesign.spacing.md,
                ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
            ) {
                when {
                    form -> {
                        DsFormGroup {
                            DsFormFieldRow(
                                label = stringResource(R.string.team_dot_group_file_title_label),
                                value = title,
                                onValueChange = { title = it.take(TeamDotPreferences.MAX_GROUP_FILE_TITLE_CHARS) },
                                placeholder = stringResource(R.string.team_dot_group_file_title_placeholder),
                                enabled = !saving,
                                showDivider = false,
                            )
                        }
                        DsTextField(
                            value = content,
                            onValueChange = { content = it.take(TeamDotPreferences.MAX_GROUP_FILE_CONTENT_CHARS) },
                            label = stringResource(R.string.team_dot_group_file_content_label),
                            placeholder = stringResource(R.string.team_dot_group_file_content_placeholder),
                            enabled = !saving,
                            singleLine = false,
                            minLines = 4,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    file != null -> {
                        SelectionContainer {
                            Text(text = file.content, style = AgclioDesign.typography.rowTitle)
                        }
                        DsDangerRow(
                            label = stringResource(R.string.team_dot_action_delete),
                            icon = DsRoundedIcons.Delete,
                            standalone = false,
                            onClick = { pendingRemovalId = file.id },
                        )
                    }
                    else -> {
                        if (files.isEmpty()) {
                            DsEmptyState(
                                icon = DsRoundedIcons.File,
                                title = stringResource(R.string.team_dot_group_files_empty),
                                kind = DsEmptyStateKind.INLINE,
                            )
                        } else {
                            Column {
                                files.forEachIndexed { index, entry ->
                                    if (index > 0) DsInsetDivider()
                                    DsSettingsRow(
                                        title = entry.title,
                                        subtitle = entry.content.lineSequence().firstOrNull()?.trim(),
                                        subtitleMaxLines = 1,
                                        icon = DsRoundedIcons.File,
                                        showChevron = true,
                                        onClick = { selectedId = entry.id },
                                    )
                                }
                            }
                        }
                        DsSectionFooter(text = stringResource(R.string.team_dot_group_files_footer))
                    }
                }
            }
        }
    }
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
                    selectedId = null
                    onRemoveFile(file.id)
                }
            },
            onDismiss = { pendingRemovalId = null },
        )
    }
}
