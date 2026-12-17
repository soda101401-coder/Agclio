package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.automation.AutomationEngine
import ai.antigem.data.automation.AutomationScheduleType
import ai.antigem.data.automation.LocalAutomationTask
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType

@Composable
internal fun LocalAutomationCreateCard(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onCreate: (LocalAutomationTask) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var engine by remember { mutableStateOf(AutomationEngine.CODEX) }
    var scheduleType by remember { mutableStateOf(AutomationScheduleType.INTERVAL) }
    var intervalText by remember { mutableStateOf("60") }
    var dailyHourText by remember { mutableStateOf("09") }
    var dailyMinuteText by remember { mutableStateOf("00") }
    var workingDir by remember { mutableStateOf("") }

    LaunchedEffect(expanded) {
        if (expanded) {
            name = ""
            prompt = ""
            engine = AutomationEngine.CODEX
            scheduleType = AutomationScheduleType.INTERVAL
            intervalText = "60"
            dailyHourText = "09"
            dailyMinuteText = "00"
            workingDir = ""
        }
    }

    val engineOptions = remember {
        AutomationEngine.entries
            .filterNot { it == AutomationEngine.INSPECTION }
            .map { DsSegmentOption(it, it.displayName) }
    }
    val scheduleOptions = listOf(
        DsSegmentOption(AutomationScheduleType.INTERVAL, stringResource(R.string.local_automations_sched_interval)),
        DsSegmentOption(AutomationScheduleType.DAILY, stringResource(R.string.local_automations_sched_daily)),
        DsSegmentOption(AutomationScheduleType.ONCE, stringResource(R.string.local_automations_sched_once))
    )

    val validMinutes = (intervalText.toIntOrNull() ?: 0) >= LocalAutomationTask.MIN_INTERVAL_MINUTES
    val canCreate = prompt.isNotBlank() && when (scheduleType) {
        AutomationScheduleType.DAILY -> (dailyHourText.toIntOrNull() ?: -1) in 0..23 && (dailyMinuteText.toIntOrNull() ?: -1) in 0..59
        else -> validMinutes
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.local_automations_new_task),
        label = "local_automation_create_card"
    ) {
        DsTextField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.local_automations_field_name),
            placeholder = stringResource(R.string.local_automations_field_name_hint),
            singleLine = true
        )
        DsAdaptiveSlidingSelector(
            options = engineOptions,
            selected = engine,
            onSelect = { engine = it },
            style = DsSlidingSelectorStyle.Surface,
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = prompt,
            onValueChange = { prompt = it },
            label = stringResource(R.string.local_automations_field_prompt),
            placeholder = stringResource(R.string.local_automations_field_prompt_hint),
            singleLine = false,
            minLines = 3,
            maxLines = 6
        )
        DsAdaptiveSlidingSelector(
            options = scheduleOptions,
            selected = scheduleType,
            onSelect = { scheduleType = it },
            style = DsSlidingSelectorStyle.Surface,
            modifier = Modifier.fillMaxWidth()
        )
        DsSegmentedContent(
            selected = scheduleType,
            indexOf = { t -> scheduleOptions.indexOfFirst { it.value == t } },
            modifier = Modifier.fillMaxWidth(),
            label = "local_automation_schedule_kind"
        ) { selectedType ->
            if (selectedType == AutomationScheduleType.DAILY) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsTextField(
                        value = dailyHourText,
                        onValueChange = { dailyHourText = it.filter(Char::isDigit).take(2) },
                        label = stringResource(R.string.local_automations_field_hour),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    DsTextField(
                        value = dailyMinuteText,
                        onValueChange = { dailyMinuteText = it.filter(Char::isDigit).take(2) },
                        label = stringResource(R.string.local_automations_field_minute),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                AutomationMinutesField(
                    value = intervalText,
                    onValueChange = { intervalText = it },
                    once = selectedType == AutomationScheduleType.ONCE
                )
            }
        }
        DsTextField(
            value = workingDir,
            onValueChange = { workingDir = it },
            label = stringResource(R.string.local_automations_field_workdir),
            placeholder = stringResource(R.string.local_automations_field_workdir_hint),
            singleLine = true
        )
        DsActionPair(
            secondaryLabel = stringResource(R.string.local_automations_cancel),
            primaryLabel = stringResource(R.string.local_automations_save),
            primaryEnabled = canCreate,
            onSecondary = onDismiss,
            onPrimary = {
                val intervalMins = intervalText.toIntOrNull()?.coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES) ?: 60
                val hour = dailyHourText.toIntOrNull()?.coerceIn(0, 23) ?: 9
                val minute = dailyMinuteText.toIntOrNull()?.coerceIn(0, 59) ?: 0
                val onceAt = if (scheduleType == AutomationScheduleType.ONCE) {
                    System.currentTimeMillis() + intervalMins * 60_000L
                } else {
                    0L
                }
                val task = LocalAutomationTask(name = "", prompt = "").copy(
                    name = name.trim().ifBlank { engine.displayName },
                    prompt = prompt.trim(),
                    engine = engine,
                    workingDir = workingDir.trim(),
                    scheduleType = scheduleType,
                    intervalMinutes = intervalMins,
                    dailyHour = hour,
                    dailyMinute = minute,
                    onceAtMs = onceAt,
                    enabled = true
                )
                onCreate(task)
            }
        )
    }
}

@Composable
internal fun LocalAutomationEditorDialog(
    initial: LocalAutomationTask?,
    reschedule: Boolean,
    onDismiss: () -> Unit,
    onSave: (LocalAutomationTask) -> Unit
) {
    val rescheduleTask = initial.takeIf { reschedule }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var prompt by remember { mutableStateOf(initial?.prompt ?: "") }
    var engine by remember { mutableStateOf(initial?.engine ?: AutomationEngine.CODEX) }
    var scheduleType by remember { mutableStateOf(initial?.scheduleType ?: AutomationScheduleType.INTERVAL) }
    var intervalText by remember { mutableStateOf(if (rescheduleTask != null) "" else (initial?.intervalMinutes ?: 60).toString()) }
    var dailyHourText by remember { mutableStateOf((initial?.dailyHour ?: 9).toString().padStart(2, '0')) }
    var dailyMinuteText by remember { mutableStateOf((initial?.dailyMinute ?: 0).toString().padStart(2, '0')) }
    var workingDir by remember { mutableStateOf(initial?.workingDir ?: "") }
    var requireWifi by remember { mutableStateOf(initial?.requireWifi ?: false) }
    var requireCharging by remember { mutableStateOf(initial?.requireCharging ?: false) }
    var notifyOnlyOnIssue by remember { mutableStateOf(initial?.notifyOnlyOnIssue ?: false) }

    val validMinutes = (intervalText.toIntOrNull() ?: 0) >= LocalAutomationTask.MIN_INTERVAL_MINUTES
    val canSave = if (rescheduleTask != null) validMinutes else prompt.isNotBlank() && when (scheduleType) {
        AutomationScheduleType.DAILY -> (dailyHourText.toIntOrNull() ?: -1) in 0..23 && (dailyMinuteText.toIntOrNull() ?: -1) in 0..59
        else -> validMinutes
    }

    DsConfirmDialog(
        title = stringResource(
            when {
                rescheduleTask != null -> R.string.local_automations_reschedule
                initial == null -> R.string.local_automations_new_task
                else -> R.string.local_automations_edit_task
            }
        ),
        message = if (rescheduleTask != null) stringResource(R.string.local_automations_reschedule_detail) else null,
        confirmLabel = stringResource(
            if (rescheduleTask != null) R.string.local_automations_reschedule_confirm else R.string.local_automations_save
        ),
        dismissLabel = stringResource(R.string.local_automations_cancel),
        confirmEnabled = canSave,
        onConfirm = {
            if (rescheduleTask != null) {
                val now = System.currentTimeMillis()
                val minutes = intervalText.toIntOrNull()
                if (minutes != null && minutes >= LocalAutomationTask.MIN_INTERVAL_MINUTES &&
                    rescheduleTask.requiresReschedule(now)
                ) onSave(rescheduleTask.rescheduleOnce(now, minutes))
                return@DsConfirmDialog
            }
            val intervalMins = intervalText.toIntOrNull()?.coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES) ?: 60
            val hour = dailyHourText.toIntOrNull()?.coerceIn(0, 23) ?: 9
            val minute = dailyMinuteText.toIntOrNull()?.coerceIn(0, 59) ?: 0
            val onceAt = if (scheduleType == AutomationScheduleType.ONCE) {
                val now = System.currentTimeMillis()
                if (initial != null && initial.scheduleType == scheduleType &&
                    initial.intervalMinutes == intervalMins && initial.onceAtMs > now) initial.onceAtMs
                else now + intervalMins * 60_000L
            } else {
                0L
            }
            val result = (initial ?: LocalAutomationTask(name = "", prompt = "")).copy(
                name = name.trim().ifBlank { engine.displayName },
                prompt = prompt.trim(),
                engine = engine,
                workingDir = workingDir.trim(),
                scheduleType = scheduleType,
                intervalMinutes = intervalMins,
                dailyHour = hour,
                dailyMinute = minute,
                onceAtMs = onceAt,
                enabled = initial?.enabled ?: true,
                requireWifi = requireWifi,
                requireCharging = requireCharging,
                notifyOnlyOnIssue = notifyOnlyOnIssue
            )
            onSave(result)
        },
        onDismiss = onDismiss
    ) {
        if (rescheduleTask != null) {
            AutomationMinutesField(intervalText, { intervalText = it }, once = true)
            return@DsConfirmDialog
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            DsTextField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(R.string.local_automations_field_name),
                placeholder = stringResource(R.string.local_automations_field_name_hint),
                singleLine = true
            )

            Text(
                text = stringResource(R.string.local_automations_field_engine),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsAdaptiveSlidingSelector(
                options = AutomationEngine.entries.filterNot { it == AutomationEngine.INSPECTION }.map { DsSegmentOption(it, it.displayName) },
                selected = engine,
                onSelect = { engine = it },
                style = DsSlidingSelectorStyle.Soft
            )

            DsTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = stringResource(
                    R.string.local_automations_field_prompt
                ),
                placeholder = stringResource(R.string.local_automations_field_prompt_hint),
                singleLine = false,
                minLines = 3,
                maxLines = 6
            )

            Text(
                text = stringResource(R.string.local_automations_field_schedule),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(AutomationScheduleType.INTERVAL, stringResource(R.string.local_automations_sched_interval)),
                    DsSegmentOption(AutomationScheduleType.DAILY, stringResource(R.string.local_automations_sched_daily)),
                    DsSegmentOption(AutomationScheduleType.ONCE, stringResource(R.string.local_automations_sched_once))
                ),
                selected = scheduleType,
                onSelect = { scheduleType = it },
                style = DsSlidingSelectorStyle.Soft
            )

            if (scheduleType == AutomationScheduleType.DAILY) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsTextField(
                        value = dailyHourText,
                        onValueChange = { dailyHourText = it.filter(Char::isDigit).take(2) },
                        label = stringResource(R.string.local_automations_field_hour),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    DsTextField(
                        value = dailyMinuteText,
                        onValueChange = { dailyMinuteText = it.filter(Char::isDigit).take(2) },
                        label = stringResource(R.string.local_automations_field_minute),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                AutomationMinutesField(intervalText, { intervalText = it }, once = scheduleType == AutomationScheduleType.ONCE)
            }

            DsTextField(
                value = workingDir,
                onValueChange = { workingDir = it },
                label = stringResource(R.string.local_automations_field_workdir),
                placeholder = stringResource(R.string.local_automations_field_workdir_hint),
                singleLine = true
            )

            DsSettingsRow(
                title = stringResource(R.string.local_automations_opt_wifi),
                trailing = { DsSwitch(checked = requireWifi, onCheckedChange = { requireWifi = it }) }
            )
            DsSettingsRow(
                title = stringResource(R.string.local_automations_opt_charging),
                trailing = { DsSwitch(checked = requireCharging, onCheckedChange = { requireCharging = it }) }
            )
            DsSettingsRow(
                title = stringResource(R.string.local_automations_opt_quiet),
                subtitle = stringResource(R.string.local_automations_opt_quiet_desc),
                trailing = { DsSwitch(checked = notifyOnlyOnIssue, onCheckedChange = { notifyOnlyOnIssue = it }) }
            )
        }
    }
}

@Composable
private fun AutomationMinutesField(value: String, onValueChange: (String) -> Unit, once: Boolean) {
    DsTextField(
        value = value,
        onValueChange = { onValueChange(it.filter(Char::isDigit).take(4)) },
        label = stringResource(
            if (once) R.string.local_automations_field_delay_mins else R.string.local_automations_field_interval_mins
        ),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
    )
}
