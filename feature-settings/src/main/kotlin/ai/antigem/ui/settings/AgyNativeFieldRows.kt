package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.data.agent.agy.*
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import ai.antigem.theme.AgclioDesign

@Composable
internal fun AgyNativeFieldRows(fields: List<AgyNativeField>, enabled: Boolean, onEdit: (AgyNativeField) -> Unit) {
    if (fields.isEmpty()) return
    DsSettingsGroup(fields.size) { index ->
        val field = fields[index]
        DsSettingsRow(title = field.label, subtitle = field.summary,
            enabled = enabled && field.structuredEditable, onClick = { onEdit(field) })
    }
}

@Composable
internal fun AgyNativeMcpFieldRows(snapshot: AgyNativeConfigSnapshot, server: String, enabled: Boolean,
    onEdit: (AgyNativeField) -> Unit) {
    val fields = remember(snapshot, server) { runCatching { nativeAgyMcpFields(snapshot.text, server) }.getOrDefault(emptyList()) }
    val names = remember(snapshot, server) { runCatching { nativeAgyConfiguredTools(snapshot.text, server) }.getOrDefault(emptyList()) }
    var tool by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var manualTool by remember(snapshot, server) { mutableStateOf<String?>(null) }
    var specify by remember(snapshot, server) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AgyNativeFieldRows(fields, enabled, onEdit)
        DsSectionHeader(stringResource(R.string.agclio_agy_extension_tool_config))
        val visibleNames = (names + listOfNotNull(manualTool)).distinct().sorted()
        if (visibleNames.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Mcp,
            title = stringResource(R.string.agclio_agy_extension_no_tool_config), kind = DsEmptyStateKind.INLINE)
        if (visibleNames.isNotEmpty()) DsSettingsGroup(visibleNames.size) { index ->
            val item = visibleNames[index]
            DsSettingsRow(title = item, onClick = { tool = item })
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.agclio_agy_extension_specify_tool), icon = DsRoundedIcons.Add, enabled = enabled,
                onClick = { specify = true })
        }
    }
    tool?.let { activeTool ->
        SettingsSubPage(
            title = activeTool,
            onBack = { tool = null }
        ) {
            AgyNativeFieldRows(nativeAgyToolFields(snapshot.text, server, activeTool), enabled) { field ->
                tool = null
                onEdit(field)
            }
        }
    }
    if (specify) {
        val invalidToolMessage = stringResource(R.string.agclio_agy_extension_invalid_format)
        DsInputDialog(
            title = stringResource(R.string.agclio_agy_extension_tool_loading),
            initialValue = "",
            confirmLabel = stringResource(R.string.agclio_agy_extension_view_config),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            label = stringResource(R.string.agclio_agy_extension_tool_name),
            placeholder = "read_file",
            validator = { value ->
                if (value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl)) null
                else invalidToolMessage
            },
            onDismiss = { specify = false },
            onConfirm = { input ->
                specify = false
                val target = input.trim()
                manualTool = target
                tool = target
            },
        )
    }
}

@Composable
internal fun AgyNativeFieldDialog(field: AgyNativeField, onDismiss: () -> Unit, onSave: (JsonElement?) -> Unit) {
    var text by remember(field) { mutableStateOf(runCatching { field.editText() }.getOrDefault("")) }
    var unset by remember(field) { mutableStateOf(false) }
    val parsed = remember(field, text) { runCatching { field.parse(text) } }
    val permission = field.path.first() == "permissions" || field.path.first() in
        setOf("agentMode", "toolPermission", "enableTerminalSandbox", "allowNonWorkspaceAccess", "artifactReviewPolicy")
    val canSave = field.structuredEditable && ((unset && !field.required) || (!unset && parsed.isSuccess))
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetHeader(
            title = field.label,
            subtitle = field.detail.ifBlank { stringResource(R.string.agclio_agy_extension_field_scope) },
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
        )
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            if (!field.required) {
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_agy_extension_restore_default),
                        trailing = { DsSwitch(checked = unset, onCheckedChange = { unset = it }) },
                    )
                }
            }
            if (!unset) {
                val control = field.choiceControl(text)
                if (control != null) {
                    ai.antigem.ui.components.AgentCapabilitySettings(listOf(control)) { _, choice -> text = choice }
                } else if (field.type == AgyFieldType.BOOLEAN || field.type == AgyFieldType.CHOICE) {
                    DsHintBanner(text = stringResource(R.string.agclio_agy_extension_unmatched), tone = DsStatusTone.WARNING)
                } else {
                    DsTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = false,
                        isError = parsed.isFailure,
                        supportingText = if (parsed.isFailure) stringResource(R.string.agclio_agy_extension_invalid_format) else null,
                        minLines = 1,
                        maxLines = 8,
                        label = when (field.type) {
                            AgyFieldType.LIST -> stringResource(R.string.agclio_agy_extension_json_array)
                            AgyFieldType.MAP -> stringResource(R.string.agclio_agy_extension_json_map)
                            AgyFieldType.RULES -> stringResource(R.string.agclio_agy_extension_rule_per_line)
                            else -> stringResource(R.string.agclio_agy_extension_value)
                        },
                        placeholder = stringResource(R.string.agclio_agy_extension_enter_value),
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (permission) DsHintBanner(text = stringResource(R.string.agclio_agy_extension_permission_warning), tone = DsStatusTone.WARNING)
            if (field.path.last() == "eager" && !unset && text == "true") {
                DsHintBanner(text = stringResource(R.string.agclio_agy_extension_eager_warning), tone = DsStatusTone.WARNING)
            }
            if (field.path.last() == "useG1Credits" && !unset && text == "true") {
                DsHintBanner(text = stringResource(R.string.agclio_agy_extension_credits_warning), tone = DsStatusTone.WARNING)
            }
            if (field.sensitive) DsHintBanner(text = stringResource(R.string.agclio_agy_native_sensitive), tone = DsStatusTone.WARNING)
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.agclio_agy_native_save),
                primaryEnabled = canSave,
                onSecondary = onDismiss,
                onPrimary = { onSave(if (unset) null else parsed.getOrThrow()) },
            )
        }
    }
}
