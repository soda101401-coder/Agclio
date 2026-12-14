package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

// ── 3. Shell Executor Timeout & Output Cap ──────────────────────────────────

@Composable
internal fun ShellSettingsCard(
    shellNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (targetNs: DshSettingsNamespace, ops: List<DshSettingsOp>) -> Unit
) {
    val available = shellNs != null
    val writable = shellNs?.writable ?: false
    val disabled = !available || !writable || anySaving

    val savedTimeout = shellNs?.value.longField("timeoutMs")?.toString().orEmpty()
    val savedMaxOutput = shellNs?.value.longField("maxOutputBytes")?.toString().orEmpty()

    var timeoutText by remember(shellNs?.revision, savedTimeout) { mutableStateOf(savedTimeout) }
    var maxOutputText by remember(shellNs?.revision, savedMaxOutput) { mutableStateOf(savedMaxOutput) }

    val timeoutTrimmed = timeoutText.trim()
    val parsedTimeout = timeoutTrimmed.toLongOrNull()
    val timeoutInvalid = timeoutTrimmed.isNotEmpty() && (parsedTimeout == null || parsedTimeout <= 0L)

    val maxOutputTrimmed = maxOutputText.trim()
    val parsedMaxOutput = maxOutputTrimmed.toLongOrNull()
    val maxOutputInvalid = maxOutputTrimmed.isNotEmpty() && (parsedMaxOutput == null || parsedMaxOutput <= 0L)

    val isDirty = available && (timeoutTrimmed != savedTimeout || maxOutputTrimmed != savedMaxOutput)
    val isInvalid = timeoutInvalid || maxOutputInvalid

    SettingsContentCard {
        SectionHeader(
            icon = DsRoundedIcons.Terminal,
            title = stringResource(R.string.agclio_dsh_engine_shell),
            subtitle = stringResource(R.string.agclio_dsh_engine_shell_description),
            badge = when {
                !available -> stringResource(R.string.agclio_dsh_engine_not_loaded) to DsStatusTone.NEUTRAL
                !writable -> stringResource(R.string.agclio_dsh_engine_read_only) to DsStatusTone.WARNING
                isDirty -> stringResource(R.string.agclio_dsh_engine_unsaved) to DsStatusTone.WARNING
                else -> shellNs!!.ns to DsStatusTone.NEUTRAL
            }
        )

        if (!available) {
            Text(
                stringResource(R.string.agclio_dsh_engine_shell_unavailable),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@SettingsContentCard
        }

        DsHairlineDivider()

        DsTextField(
            value = timeoutText,
            onValueChange = { timeoutText = it },
            label = stringResource(R.string.agclio_dsh_engine_timeout),
            placeholder = shellNs!!.base.longField("timeoutMs")?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) } ?: stringResource(R.string.agclio_dsh_engine_blank_default),
            supportingText = if (timeoutInvalid) stringResource(R.string.agclio_dsh_engine_positive_default) else stringResource(R.string.agclio_dsh_engine_timeout_help),
            isError = timeoutInvalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        DsTextField(
            value = maxOutputText,
            onValueChange = { maxOutputText = it },
            label = stringResource(R.string.agclio_dsh_engine_max_output),
            placeholder = shellNs.base.longField("maxOutputBytes")?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) } ?: stringResource(R.string.agclio_dsh_engine_blank_default),
            supportingText = if (maxOutputInvalid) stringResource(R.string.agclio_dsh_engine_positive_default) else stringResource(R.string.agclio_dsh_engine_output_help),
            isError = maxOutputInvalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !isInvalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = {
                timeoutText = savedTimeout
                maxOutputText = savedMaxOutput
            },
            onSave = {
                val ops = buildList {
                    if (timeoutTrimmed != savedTimeout) {
                        if (timeoutTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("timeoutMs")))
                        else parsedTimeout?.let { add(DshSettingsOp.Set(listOf("timeoutMs"), JsonPrimitive(it))) }
                    }
                    if (maxOutputTrimmed != savedMaxOutput) {
                        if (maxOutputTrimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxOutputBytes")))
                        else parsedMaxOutput?.let {
                            add(DshSettingsOp.Set(listOf("maxOutputBytes"), JsonPrimitive(it)))
                        }
                    }
                }
                if (ops.isNotEmpty()) onSave(shellNs, ops)
            }
        )
    }
}

// ── 4. Agent Loop Parallel Tool Calls ───────────────────────────────────────

@Composable
internal fun AgentLoopSettingsCard(
    loopNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (targetNs: DshSettingsNamespace, ops: List<DshSettingsOp>) -> Unit
) {
    val available = loopNs != null
    val writable = loopNs?.writable ?: false
    val disabled = !available || !writable || anySaving

    val savedMaxParallel = loopNs?.value.intField("maxParallelToolCalls")?.toString().orEmpty()
    var maxParallelText by remember(loopNs?.revision, savedMaxParallel) { mutableStateOf(savedMaxParallel) }

    val trimmed = maxParallelText.trim()
    val parsed = trimmed.toIntOrNull()
    val invalid = trimmed.isNotEmpty() && (parsed == null || parsed < 1)
    val isDirty = available && trimmed != savedMaxParallel

    SettingsContentCard {
        SectionHeader(
            icon = DsRoundedIcons.Runtime,
            title = stringResource(R.string.agclio_dsh_engine_loop),
            subtitle = stringResource(R.string.agclio_dsh_engine_loop_description),
            badge = when {
                !available -> stringResource(R.string.agclio_dsh_engine_not_loaded) to DsStatusTone.NEUTRAL
                !writable -> stringResource(R.string.agclio_dsh_engine_read_only) to DsStatusTone.WARNING
                isDirty -> stringResource(R.string.agclio_dsh_engine_unsaved) to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                stringResource(R.string.agclio_dsh_engine_loop_unavailable),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@SettingsContentCard
        }

        DsHairlineDivider()

        DsTextField(
            value = maxParallelText,
            onValueChange = { maxParallelText = it },
            label = stringResource(R.string.agclio_dsh_engine_parallel_tools),
            placeholder = loopNs!!.base.intField("maxParallelToolCalls")?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) } ?: stringResource(R.string.agclio_dsh_engine_blank_default),
            supportingText = if (invalid) stringResource(R.string.agclio_dsh_engine_positive_default) else stringResource(R.string.agclio_dsh_engine_parallel_help),
            isError = invalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        SectionActionRow(
            saving = saving,
            canSave = !disabled && isDirty && !invalid,
            canDiscard = !anySaving && isDirty,
            onDiscard = { maxParallelText = savedMaxParallel },
            onSave = {
                val ops = buildList {
                    if (trimmed != savedMaxParallel) {
                        if (trimmed.isEmpty()) add(DshSettingsOp.Unset(listOf("maxParallelToolCalls")))
                        else parsed?.let {
                            add(DshSettingsOp.Set(listOf("maxParallelToolCalls"), JsonPrimitive(it)))
                        }
                    }
                }
                if (ops.isNotEmpty()) onSave(loopNs, ops)
            }
        )
    }
}

@Composable
internal fun DefaultPermissionPresetCard(
    selectedPreset: String,
    saving: Boolean,
    onSelect: (preset: String, label: String) -> Unit
) {
    val options = listOf(
        Triple("danger-full-access", R.string.dsh_preset_full_access, R.string.dsh_preset_full_access_detail),
        Triple("workspace-write", R.string.dsh_preset_workspace, R.string.dsh_preset_workspace_detail),
        Triple("read-only", R.string.dsh_preset_read_only, R.string.dsh_preset_read_only_detail),
        Triple("", R.string.dsh_preset_follow_host, R.string.dsh_preset_follow_host_detail)
    )
    SettingsSection(
        title = stringResource(R.string.dsh_preset_title),
        footer = stringResource(R.string.dsh_preset_scope)
    ) {
        DsSettingsGroup(options.size) { index ->
            val (presetId, title, description) = options[index]
            val label = stringResource(title)
            val selected = selectedPreset.equals(presetId, ignoreCase = true)
            DsChoiceRow(
                title = label,
                subtitle = stringResource(description),
                selected = selected,
                enabled = !saving,
                onClick = { if (!selected) onSelect(presetId, label) }
            )
        }
    }
}

// ── Shared UI & JSON Helpers ────────────────────────────────────────────────

@Composable
internal fun SectionHeader(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badge: Pair<String, DsStatusTone>? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = AppColors.primary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp)
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    title,
                    style = AgclioDesign.typography.rowTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                badge?.let { (label, tone) ->
                    DsStatusPill(label = label, tone = tone)
                }
            }
            Text(
                subtitle,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun SectionActionRow(
    saving: Boolean,
    canSave: Boolean,
    canDiscard: Boolean,
    onDiscard: () -> Unit,
    onSave: () -> Unit
) {
    Spacer(Modifier.height(4.dp))
    if (canDiscard) {
        DsActionPair(
            secondaryLabel = stringResource(R.string.agclio_dsh_engine_discard),
            primaryLabel = if (saving) stringResource(R.string.agclio_dsh_engine_saving) else stringResource(R.string.agclio_dsh_engine_save),
            onSecondary = onDiscard,
            onPrimary = onSave,
            primaryEnabled = canSave,
            primaryLoading = saving,
            modifier = Modifier.fillMaxWidth()
        )
    } else {
        DsButton(
            text = if (saving) stringResource(R.string.agclio_dsh_engine_saving) else stringResource(R.string.agclio_dsh_engine_save),
            kind = DsButtonKind.PRIMARY,
            leadingIcon = DsRoundedIcons.Save,
            enabled = canSave,
            loading = saving,
            onClick = onSave,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

internal fun JsonObject?.stringField(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject?.intField(key: String): Int? =
    (this?.get(key) as? JsonPrimitive)?.intOrNull

internal fun JsonObject?.longField(key: String): Long? =
    (this?.get(key) as? JsonPrimitive)?.longOrNull

internal fun JsonObject?.booleanField(key: String): Boolean? =
    (this?.get(key) as? JsonPrimitive)?.booleanOrNull
