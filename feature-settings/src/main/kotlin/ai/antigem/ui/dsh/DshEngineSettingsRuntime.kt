package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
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

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Terminal,
            title = "终端执行器",
            subtitle = "限制每条命令最多能运行多久以及单流输出长度上限。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> shellNs!!.ns to DsStatusTone.NEUTRAL
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `bash-sandbox` 或 `pwsh-sandbox` 命名空间，暂时无法配置。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@DsCard
        }

        DsHairlineDivider()

        DsTextField(
            value = timeoutText,
            onValueChange = { timeoutText = it },
            label = "命令超时（毫秒，timeoutMs）",
            placeholder = shellNs!!.base.longField("timeoutMs")?.let { "默认 $it" } ?: "留空使用默认值",
            supportingText = if (timeoutInvalid) "请填正整数；留空表示使用默认值。" else "单条命令允许运行的最长时间，超时即终止。",
            isError = timeoutInvalid,
            enabled = !disabled,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        DsTextField(
            value = maxOutputText,
            onValueChange = { maxOutputText = it },
            label = "单流输出上限（字节，maxOutputBytes）",
            placeholder = shellNs.base.longField("maxOutputBytes")?.let { "默认 $it" } ?: "留空使用默认值",
            supportingText = if (maxOutputInvalid) "请填正整数；留空表示使用默认值。" else "超出部分会转存到临时文件，而不是被丢弃。",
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

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Runtime,
            title = "Agent 循环并行上限",
            subtitle = "控制 Agent 在单步内同时派发工具调用的并行数量上限。",
            badge = when {
                !available -> "未加载" to DsStatusTone.NEUTRAL
                !writable -> "只读" to DsStatusTone.WARNING
                isDirty -> "未保存" to DsStatusTone.WARNING
                else -> null
            }
        )

        if (!available) {
            Text(
                "当前引擎未加载 `agent-loop` 命名空间，暂时无法配置。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@DsCard
        }

        DsHairlineDivider()

        DsTextField(
            value = maxParallelText,
            onValueChange = { maxParallelText = it },
            label = "并行工具调用数（maxParallelToolCalls）",
            placeholder = loopNs!!.base.intField("maxParallelToolCalls")?.let { "默认 $it" } ?: "留空使用默认值",
            supportingText = if (invalid) "请填正整数；留空表示使用默认值。" else "同一步内最多同时运行多少个可并行的工具调用。",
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

// ── 5. Data & Privacy ───────────────────────────────────────────────────────

@Composable
internal fun DataPrivacySettingsCard(
    sessionLogNs: DshSettingsNamespace,
    anySaving: Boolean,
    onToggleSessionLog: (Boolean) -> Unit
) {
    val enabled = sessionLogNs.value.booleanField("enabled") == true
    val disabled = !sessionLogNs.writable || anySaving

    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Security,
            title = "数据与隐私",
            subtitle = "管理使用 DeepSeek 官方模型 API 时的会话日志上传偏好。",
            badge = if (!sessionLogNs.writable) ("只读" to DsStatusTone.WARNING) else null
        )

        DsHairlineDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("使用官方模型 API 时上传会话日志", style = AgclioDesign.typography.rowTitle)
                Text(
                    "帮助改进 DeepSeek 模型与产品。",
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            DsSwitch(
                checked = enabled,
                enabled = !disabled,
                onCheckedChange = onToggleSessionLog
            )
        }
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
    DsCard {
        SectionHeader(
            icon = DsRoundedIcons.Security,
            title = stringResource(R.string.dsh_preset_title),
            subtitle = stringResource(R.string.dsh_preset_scope)
        )

        DsHairlineDivider()

        options.forEach { (presetId, title, description) ->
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DsButton(
            text = if (saving) "保存中…" else "保存",
            kind = DsButtonKind.PRIMARY,
            leadingIcon = DsRoundedIcons.Save,
            enabled = canSave,
            loading = saving,
            onClick = onSave,
            modifier = Modifier.weight(1f)
        )
        if (canDiscard) {
            DsButton(
                text = "放弃修改",
                kind = DsButtonKind.SECONDARY,
                leadingIcon = DsRoundedIcons.Undo,
                onClick = onDiscard
            )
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
