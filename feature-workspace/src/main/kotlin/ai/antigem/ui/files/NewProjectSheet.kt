package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NewProjectSheet(
    locationHint: String? = null,
    onCreate: suspend (name: String, template: String) -> String?,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var template by remember { mutableStateOf("python") }
    var choosingTemplate by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val templates = listOf(
        "python" to "Python", "node" to "Node.js", "web" to "Web", "kotlin" to "Kotlin", "cpp" to "C++",
        "blank" to stringResource(R.string.agclio_file_ui_blank_project),
    )
    val canCreate = name.isNotBlank() && '/' !in name && !busy
    DsBottomSheet(onDismiss = { if (!busy) onDismiss() }, imePadding = true, dismissible = !busy) {
        BackHandler(enabled = choosingTemplate) { choosingTemplate = false }
        DsMorphingContent(
            targetState = choosingTemplate,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, showing -> if (showing) 1 else -1 },
            label = "new_project_template",
        ) { showTemplates ->
            Column(
                Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.lg).padding(bottom = AgclioDesign.spacing.lg)
            ) {
                if (showTemplates) {
                    DsSheetHeader(
                        title = stringResource(R.string.new_project_dialog_choose_template),
                        leading = {
                            DsIconButton(
                                icon = DsRoundedIcons.Back,
                                label = stringResource(R.string.agent_approval_panel_back),
                                onClick = { choosingTemplate = false },
                            )
                        },
                    )
                    DsSheetScrollColumn {
                        templates.forEach { (value, label) ->
                            DsChoiceRow(
                                title = label,
                                selected = template == value,
                                onClick = { template = value; choosingTemplate = false },
                            )
                        }
                    }
                } else {
                    DsSheetHeader(title = stringResource(R.string.explorer_dialogs_new_project)) {
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.accounts_ui_cancel),
                            enabled = !busy,
                            onClick = onDismiss,
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Check,
                            label = stringResource(R.string.explorer_dialogs_create_open),
                            enabled = canCreate,
                            onClick = {
                                if (!busy) {
                                    busy = true
                                    scope.launch {
                                        try { error = onCreate(name.trim(), template) }
                                        finally { busy = false }
                                    }
                                }
                            },
                        )
                    }
                    DsSheetScrollColumn(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                        if (busy) DsLoadingRow(stringResource(R.string.explorer_dialogs_creating))
                        DsFormFieldRow(
                            label = stringResource(R.string.agy_cloud_ui_project_name),
                            value = name,
                            onValueChange = { name = it; error = null },
                            isError = error != null,
                            enabled = !busy,
                            required = true,
                        )
                        DsSettingsRow(
                            title = stringResource(R.string.new_project_dialog_choose_template),
                            trailingText = templates.firstOrNull { it.first == template }?.second,
                            showChevron = true,
                            enabled = !busy,
                            onClick = {
                                focus.clearFocus()
                                choosingTemplate = true
                            },
                        )
                        locationHint?.let { DsSectionFooter(text = it) }
                    }
                }
            }
        }
    }
}
