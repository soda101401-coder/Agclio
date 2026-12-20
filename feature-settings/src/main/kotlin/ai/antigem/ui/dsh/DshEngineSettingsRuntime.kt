package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsInputDialog
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

// ── 3. Shell Executor Timeout & Output Cap ──────────────────────────────────

@Composable
internal fun ShellSettingsEditor(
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
    var editingField by remember { mutableStateOf<String?>(null) }

    val shellBadge: Pair<String, DsStatusTone>? = when {
        !available -> stringResource(R.string.agclio_dsh_engine_not_loaded) to DsStatusTone.NEUTRAL
        !writable -> stringResource(R.string.agclio_dsh_engine_read_only) to DsStatusTone.WARNING
        else -> null
    }
    shellBadge?.let { (label, tone) ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DsStatusPill(label = label, tone = tone)
        }
    }

    if (!available) {
        Text(
            stringResource(R.string.agclio_dsh_engine_shell_unavailable),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }

    val targetNs = shellNs ?: return
    val baseTimeout = targetNs.base.longField("timeoutMs")
    val baseMaxOutput = targetNs.base.longField("maxOutputBytes")
    val timeoutLabel = stringResource(R.string.agclio_dsh_engine_timeout)
    val maxOutputLabel = stringResource(R.string.agclio_dsh_engine_max_output)
    val positiveError = stringResource(R.string.agclio_dsh_engine_positive_default)
    val resetLabel = stringResource(R.string.codex_fx_reset)
    val okLabel = stringResource(android.R.string.ok)
    val cancelLabel = stringResource(android.R.string.cancel)

    val timeoutValueDisplay = when {
        savedTimeout.isNotEmpty() -> "$savedTimeout ms"
        baseTimeout != null -> stringResource(R.string.agclio_dsh_engine_default_value, "$baseTimeout ms")
        else -> stringResource(R.string.agclio_dsh_engine_blank_default)
    }
    val maxOutputValueDisplay = when {
        savedMaxOutput.isNotEmpty() -> formatByteCap(savedMaxOutput.toLongOrNull()) ?: "$savedMaxOutput B"
        baseMaxOutput != null -> stringResource(R.string.agclio_dsh_engine_default_value, formatByteCap(baseMaxOutput) ?: "$baseMaxOutput B")
        else -> stringResource(R.string.agclio_dsh_engine_blank_default)
    }

    DsSettingsGroup(2) { index ->
        if (index == 0) {
            DsSettingsRow(
                title = timeoutLabel,
                subtitle = stringResource(R.string.agclio_dsh_engine_timeout_help),
                trailingText = timeoutValueDisplay,
                enabled = !disabled,
                showChevron = !disabled,
                onClick = { editingField = "timeoutMs" }
            )
        } else {
            DsSettingsRow(
                title = maxOutputLabel,
                subtitle = stringResource(R.string.agclio_dsh_engine_output_help),
                trailingText = maxOutputValueDisplay,
                enabled = !disabled,
                showChevron = !disabled,
                onClick = { editingField = "maxOutputBytes" }
            )
        }
    }

    editingField?.let { field ->
        val isTimeout = field == "timeoutMs"
        val currentValue = if (isTimeout) savedTimeout else savedMaxOutput
        val baseValue = if (isTimeout) baseTimeout else baseMaxOutput
        DsInputDialog(
            title = if (isTimeout) timeoutLabel else maxOutputLabel,
            initialValue = currentValue,
            confirmLabel = okLabel,
            dismissLabel = cancelLabel,
            placeholder = baseValue?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) }
                ?: stringResource(R.string.agclio_dsh_engine_blank_default),
            supportingText = stringResource(if (isTimeout) R.string.agclio_dsh_engine_timeout_help else R.string.agclio_dsh_engine_output_help),
            unit = if (isTimeout) "ms" else "bytes",
            digitsOnly = true,
            resetValue = "",
            resetLabel = resetLabel,
            validator = { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) null
                else {
                    val parsed = trimmed.toLongOrNull()
                    if (parsed == null || parsed <= 0L) positiveError else null
                }
            },
            onDismiss = { editingField = null },
            onConfirm = { raw ->
                val trimmed = raw.trim()
                editingField = null
                if (trimmed != currentValue) {
                    val op = if (trimmed.isEmpty()) {
                        DshSettingsOp.Unset(listOf(field))
                    } else {
                        trimmed.toLongOrNull()?.let { DshSettingsOp.Set(listOf(field), JsonPrimitive(it)) }
                    }
                    if (op != null) onSave(targetNs, listOf(op))
                }
            }
        )
    }
}

private fun formatByteCap(bytes: Long?): String? {
    if (bytes == null || bytes <= 0L) return null
    return when {
        bytes >= 1024L * 1024L && bytes % (1024L * 1024L) == 0L -> "${bytes / (1024L * 1024L)} MB"
        bytes >= 1024L && bytes % 1024L == 0L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}

// ── 4. Agent Loop Parallel Tool Calls ───────────────────────────────────────

@Composable
internal fun AgentLoopSettingsEditor(
    loopNs: DshSettingsNamespace?,
    saving: Boolean,
    anySaving: Boolean,
    onSave: (targetNs: DshSettingsNamespace, ops: List<DshSettingsOp>) -> Unit
) {
    val available = loopNs != null
    val writable = loopNs?.writable ?: false
    val disabled = !available || !writable || anySaving

    val savedMaxParallel = loopNs?.value.intField("maxParallelToolCalls")?.toString().orEmpty()
    var editingParallel by remember { mutableStateOf(false) }

    val loopBadge: Pair<String, DsStatusTone>? = when {
        !available -> stringResource(R.string.agclio_dsh_engine_not_loaded) to DsStatusTone.NEUTRAL
        !writable -> stringResource(R.string.agclio_dsh_engine_read_only) to DsStatusTone.WARNING
        else -> null
    }
    loopBadge?.let { (label, tone) ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DsStatusPill(label = label, tone = tone)
        }
    }

    if (!available) {
        Text(
            stringResource(R.string.agclio_dsh_engine_loop_unavailable),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }

    val targetNs = loopNs ?: return
    val baseParallel = targetNs.base.intField("maxParallelToolCalls")
    val parallelLabel = stringResource(R.string.agclio_dsh_engine_parallel_tools)
    val positiveError = stringResource(R.string.agclio_dsh_engine_positive_default)
    val parallelDisplay = when {
        savedMaxParallel.isNotEmpty() -> savedMaxParallel
        baseParallel != null -> stringResource(R.string.agclio_dsh_engine_default_value, baseParallel)
        else -> stringResource(R.string.agclio_dsh_engine_blank_default)
    }

    DsSettingsGroup(1) {
        DsSettingsRow(
            title = parallelLabel,
            subtitle = stringResource(R.string.agclio_dsh_engine_parallel_help),
            trailingText = parallelDisplay,
            enabled = !disabled,
            showChevron = !disabled,
            onClick = { editingParallel = true }
        )
    }

    if (editingParallel) {
        DsInputDialog(
            title = parallelLabel,
            initialValue = savedMaxParallel,
            confirmLabel = stringResource(android.R.string.ok),
            dismissLabel = stringResource(android.R.string.cancel),
            placeholder = baseParallel?.let { stringResource(R.string.agclio_dsh_engine_default_value, it) }
                ?: stringResource(R.string.agclio_dsh_engine_blank_default),
            supportingText = stringResource(R.string.agclio_dsh_engine_parallel_help),
            digitsOnly = true,
            resetValue = "",
            resetLabel = stringResource(R.string.codex_fx_reset),
            validator = { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) null
                else {
                    val parsed = trimmed.toIntOrNull()
                    if (parsed == null || parsed < 1) positiveError else null
                }
            },
            onDismiss = { editingParallel = false },
            onConfirm = { raw ->
                val trimmed = raw.trim()
                editingParallel = false
                if (trimmed != savedMaxParallel) {
                    val op = if (trimmed.isEmpty()) {
                        DshSettingsOp.Unset(listOf("maxParallelToolCalls"))
                    } else {
                        trimmed.toIntOrNull()?.let { DshSettingsOp.Set(listOf("maxParallelToolCalls"), JsonPrimitive(it)) }
                    }
                    if (op != null) onSave(targetNs, listOf(op))
                }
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
    val resolvedOptions = options.map { (presetId, titleRes, descRes) ->
        Triple(presetId, stringResource(titleRes), stringResource(descRes))
    }
    val segmentOptions = resolvedOptions.map { (presetId, label, _) ->
        DsSegmentOption(value = presetId, label = label)
    }
    val activeOption = resolvedOptions.firstOrNull { (presetId, _, _) ->
        selectedPreset.equals(presetId, ignoreCase = true)
    } ?: resolvedOptions.last()
    SettingsSection(
        title = stringResource(R.string.dsh_preset_title),
        footer = "${activeOption.third}\n${stringResource(R.string.dsh_preset_scope)}"
    ) {
        DsSettingsGroup(1) {
            DsOptionRow(
                title = stringResource(R.string.dsh_preset_title),
                options = segmentOptions,
                selected = activeOption.first,
                enabled = !saving,
                onSelect = { presetId ->
                    val target = resolvedOptions.firstOrNull { it.first == presetId } ?: return@DsOptionRow
                    if (!selectedPreset.equals(presetId, ignoreCase = true)) {
                        onSelect(target.first, target.second)
                    }
                }
            )
        }
    }
}

// ── Shared UI & JSON Helpers ────────────────────────────────────────────────

@Composable
internal fun EditorStatusRow(
    subtitle: String,
    badge: Pair<String, DsStatusTone>? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = subtitle,
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        badge?.let { (label, tone) ->
            DsStatusPill(label = label, tone = tone)
        }
    }
}

/** Dirty-state-only inline save/discard bar — hidden when there are no unsaved edits. */
@Composable
internal fun SectionActionRow(
    saving: Boolean,
    canSave: Boolean,
    canDiscard: Boolean,
    onDiscard: () -> Unit,
    onSave: () -> Unit
) {
    val visible = canDiscard || canSave || saving
    DsExpandableContent(expanded = visible) {
        Column {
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
