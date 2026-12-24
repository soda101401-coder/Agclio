package ai.antigem.ui.unified

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSelectionSheet
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField

private const val NULL_SENTINEL = "__agclio_null__"

/**
 * Generic Compose Schema Form renderer built purely on `core-designsystem` primitives.
 *
 * Modeled after Vibe Kanban's `ExecutorConfigForm` + `Widgets` + `KeyValueField` / `ArrayField`:
 * supports toggles, segmented/sheet selects, text/secret inputs, numeric presets, key-value maps,
 * string lists, collapsible sections, policy lock badges, and a dirty-state Save/Discard bar.
 */
@Composable
fun UnifiedSchemaFormRenderer(
    draft: UnifiedSchemaDraftState,
    onDraftChange: (UnifiedSchemaDraftState) -> Unit,
    onSave: () -> Unit,
    saving: Boolean = false,
    saveError: String? = null,
    modifier: Modifier = Modifier,
) {
    val validationErrors = remember(draft) { draft.validationErrors }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xl),
    ) {
        draft.schema.sections.forEach { section ->
            UnifiedSchemaSectionBlock(
                section = section,
                draft = draft,
                validationErrors = validationErrors,
                onFieldChange = { fieldId, value -> onDraftChange(draft.withValue(fieldId, value)) },
            )
        }

        if (saveError != null) {
            DsHintBanner(text = saveError, tone = DsStatusTone.DANGER)
        }

        if (draft.isDirty) {
            UnifiedSchemaSaveBar(
                dirtyCount = draft.overrides.size,
                hasErrors = validationErrors.isNotEmpty(),
                saving = saving,
                onDiscard = { onDraftChange(draft.discard()) },
                onSave = onSave,
            )
        }
    }
}

@Composable
private fun UnifiedSchemaSectionBlock(
    section: UnifiedSettingSection,
    draft: UnifiedSchemaDraftState,
    validationErrors: Map<String, String>,
    onFieldChange: (String, Any?) -> Unit,
) {
    var expanded by remember(section.id, section.defaultExpanded) {
        mutableStateOf(!section.collapsible || section.defaultExpanded)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        if (section.collapsible) {
            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = section.title,
                    subtitle = section.description,
                    expanded = expanded,
                    onClick = { expanded = !expanded },
                )
            }
        } else {
            DsSectionHeader(title = section.title)
        }

        DsExpandableContent(expanded = expanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    section.fields.forEachIndexed { index, field ->
                        if (index > 0) {
                            DsHairlineDivider(
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg)
                            )
                        }
                        UnifiedSchemaFieldRow(
                            field = field,
                            currentValue = draft.currentValue(field),
                            errorText = validationErrors[field.id],
                            onValueChange = { onFieldChange(field.id, it) },
                        )
                    }
                }
                if (!section.collapsible && !section.description.isNullOrBlank()) {
                    DsSectionFooter(text = section.description)
                }
            }
        }
    }
}

@Composable
private fun UnifiedSchemaFieldRow(
    field: UnifiedSettingField,
    currentValue: Any?,
    errorText: String?,
    onValueChange: (Any?) -> Unit,
) {
    val locked = !field.lockedReason.isNullOrBlank()
    when (field) {
        is UnifiedSettingField.ToggleField -> {
            val checked = (currentValue as? Boolean) ?: field.value
            DsSettingsRow(
                title = field.label,
                subtitle = field.lockedReason ?: field.description,
                enabled = !locked,
                onClick = if (locked) null else ({ onValueChange(!checked) }),
                trailing = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (locked) {
                            DsStatusPill(label = "Locked", tone = DsStatusTone.WARNING)
                        }
                        DsSwitch(
                            checked = checked,
                            onCheckedChange = if (locked) null else ({ onValueChange(it) }),
                            enabled = !locked,
                        )
                    }
                },
            )
        }

        is UnifiedSettingField.SelectField -> {
            val selected = currentValue as? String
            val useSegmented = !locked &&
                field.displayStyle == SelectDisplayStyle.SEGMENTED &&
                field.options.size in 2..4 &&
                !field.nullable

            if (useSegmented) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.lg,
                            vertical = AgclioDesign.spacing.md,
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Text(text = field.label, style = AgclioDesign.typography.rowTitle)
                    if (!field.description.isNullOrBlank()) {
                        Text(
                            text = field.description,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val activeValue = selected ?: field.options.first().value
                    DsAdaptiveSlidingSelector(
                        options = field.options.map { DsSegmentOption(value = it.value, label = it.label) },
                        selected = activeValue,
                        onSelect = { onValueChange(it) },
                        style = DsSlidingSelectorStyle.HighContrast,
                        size = DsSlidingSelectorSize.Compact,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                var showSheet by remember(field.id) { mutableStateOf(false) }
                val selectedLabel = field.options.firstOrNull { it.value == selected }?.label
                    ?: if (selected == null && field.nullable) field.nullLabel else selected.orEmpty()

                DsSettingsRow(
                    title = field.label,
                    subtitle = field.lockedReason ?: field.description,
                    trailingText = selectedLabel.ifBlank { field.nullLabel },
                    showChevron = !locked,
                    enabled = !locked,
                    onClick = if (locked) null else ({ showSheet = true }),
                )

                if (showSheet) {
                    val sheetItems = remember(field.options, field.nullable, field.nullLabel) {
                        buildList {
                            if (field.nullable) {
                                add(UnifiedSelectOption(value = NULL_SENTINEL, label = field.nullLabel))
                            }
                            addAll(field.options)
                        }
                    }
                    val selectedItem = sheetItems.firstOrNull {
                        if (selected == null) it.value == NULL_SENTINEL else it.value == selected
                    }
                    DsSelectionSheet(
                        title = field.label,
                        subtitle = field.description,
                        items = sheetItems,
                        selectedItem = selectedItem,
                        itemLabel = { it.label },
                        itemSubtitle = { it.subtitle },
                        itemBadge = { it.groupLabel },
                        itemKey = { it.value },
                        onSelect = { chosen ->
                            onValueChange(if (chosen.value == NULL_SENTINEL) null else chosen.value)
                            showSheet = false
                        },
                        onDismiss = { showSheet = false },
                    )
                }
            }
        }

        is UnifiedSettingField.TextField -> {
            val text = (currentValue as? String) ?: field.value
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsTextField(
                    value = text,
                    onValueChange = { if (!locked) onValueChange(it) },
                    label = field.label,
                    placeholder = field.placeholder.takeIf { it.isNotEmpty() },
                    supportingText = errorText ?: field.lockedReason ?: field.description,
                    isError = errorText != null,
                    enabled = !locked,
                    singleLine = !field.multiline,
                    visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        is UnifiedSettingField.NumberField -> {
            val num = currentValue as? Long
            var rawText by remember(field.id, num) { mutableStateOf(num?.toString().orEmpty()) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                val labelWithUnit = if (field.unit.isNullOrBlank()) field.label else "${field.label} (${field.unit})"
                DsTextField(
                    value = rawText,
                    onValueChange = { input ->
                        if (!locked) {
                            val filtered = input.filter { it.isDigit() || it == '-' }
                            rawText = filtered
                            onValueChange(filtered.toLongOrNull())
                        }
                    },
                    label = labelWithUnit,
                    supportingText = errorText ?: field.lockedReason ?: field.description,
                    isError = errorText != null,
                    enabled = !locked,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (field.presets.isNotEmpty() && !locked) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        field.presets.forEach { preset ->
                            DsPresetChip(
                                label = preset.label,
                                selected = num == preset.value,
                                onClick = {
                                    rawText = preset.value?.toString().orEmpty()
                                    onValueChange(preset.value)
                                },
                            )
                        }
                    }
                }
            }
        }

        is UnifiedSettingField.KeyValueField -> {
            @Suppress("UNCHECKED_CAST")
            val entries = (currentValue as? Map<String, String>) ?: field.entries
            var newKey by remember(field.id) { mutableStateOf("") }
            var newVal by remember(field.id) { mutableStateOf("") }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(text = field.label, style = AgclioDesign.typography.rowTitle)
                if (!field.description.isNullOrBlank()) {
                    Text(
                        text = field.description,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                entries.forEach { (k, v) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsTextField(
                            value = k,
                            onValueChange = {},
                            readOnly = true,
                            enabled = false,
                            singleLine = true,
                            modifier = Modifier.weight(0.42f),
                        )
                        DsTextField(
                            value = v,
                            onValueChange = { updated ->
                                if (!locked) {
                                    val copy = LinkedHashMap(entries)
                                    copy[k] = updated
                                    onValueChange(copy)
                                }
                            },
                            enabled = !locked,
                            singleLine = true,
                            visualTransformation = if (field.secretValues) PasswordVisualTransformation() else VisualTransformation.None,
                            modifier = Modifier.weight(0.46f),
                        )
                        if (!locked) {
                            DsButton(
                                text = "×",
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                onClick = {
                                    val copy = LinkedHashMap(entries)
                                    copy.remove(k)
                                    onValueChange(copy)
                                },
                            )
                        }
                    }
                }
                if (!locked) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsTextField(
                            value = newKey,
                            onValueChange = { newKey = it },
                            placeholder = field.keyPlaceholder,
                            singleLine = true,
                            modifier = Modifier.weight(0.42f),
                        )
                        DsTextField(
                            value = newVal,
                            onValueChange = { newVal = it },
                            placeholder = field.valuePlaceholder,
                            singleLine = true,
                            modifier = Modifier.weight(0.42f),
                        )
                        DsButton(
                            text = "Add",
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            enabled = newKey.isNotBlank(),
                            onClick = {
                                val trimmedKey = newKey.trim()
                                if (trimmedKey.isNotEmpty()) {
                                    val copy = LinkedHashMap(entries)
                                    copy[trimmedKey] = newVal
                                    onValueChange(copy)
                                    newKey = ""
                                    newVal = ""
                                }
                            },
                        )
                    }
                }
                if (errorText != null) {
                    DsHintBanner(text = errorText, tone = DsStatusTone.DANGER)
                }
            }
        }

        is UnifiedSettingField.StringListField -> {
            @Suppress("UNCHECKED_CAST")
            val items = (currentValue as? List<String>) ?: field.items
            var draftItem by remember(field.id) { mutableStateOf("") }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(text = field.label, style = AgclioDesign.typography.rowTitle)
                if (!field.description.isNullOrBlank()) {
                    Text(
                        text = field.description,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items.forEachIndexed { idx, item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsTextField(
                            value = item,
                            onValueChange = { updated ->
                                if (!locked) {
                                    val copy = items.toMutableList()
                                    copy[idx] = updated
                                    onValueChange(copy)
                                }
                            },
                            enabled = !locked,
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        if (!locked) {
                            DsButton(
                                text = "×",
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                onClick = {
                                    val copy = items.toMutableList()
                                    copy.removeAt(idx)
                                    onValueChange(copy)
                                },
                            )
                        }
                    }
                }
                if (!locked) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsTextField(
                            value = draftItem,
                            onValueChange = { draftItem = it },
                            placeholder = field.itemPlaceholder,
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        DsButton(
                            text = "Add",
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            enabled = draftItem.isNotBlank(),
                            onClick = {
                                val trimmed = draftItem.trim()
                                if (trimmed.isNotEmpty()) {
                                    onValueChange(items + trimmed)
                                    draftItem = ""
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UnifiedSchemaSaveBar(
    dirtyCount: Int,
    hasErrors: Boolean,
    saving: Boolean,
    onDiscard: () -> Unit,
    onSave: () -> Unit,
) {
    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DsStatusPill(
                label = "$dirtyCount unsaved",
                tone = if (hasErrors) DsStatusTone.DANGER else DsStatusTone.WARNING,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsButton(
                    text = "Discard",
                    kind = DsButtonKind.OUTLINE,
                    size = DsButtonSize.COMPACT,
                    enabled = !saving,
                    onClick = onDiscard,
                )
                DsButton(
                    text = "Save",
                    kind = DsButtonKind.PRIMARY,
                    size = DsButtonSize.COMPACT,
                    leadingIcon = DsRoundedIcons.Check,
                    enabled = !saving && !hasErrors,
                    loading = saving,
                    onClick = onSave,
                )
            }
        }
    }
}
