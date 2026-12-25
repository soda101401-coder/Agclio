package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.automation.AutomationEngine
import ai.antigem.data.automation.AutomationScheduleType
import ai.antigem.data.automation.LocalAutomationTask
import ai.antigem.data.automation.LocalAutomationScheduler
import androidx.compose.ui.platform.LocalContext
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsNumberPicker
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.ImeAction

@Composable
internal fun LocalAutomationCreateCard(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onCreate: (LocalAutomationTask) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var engine by remember { mutableStateOf(AutomationEngine.CODEX) }
    var nativeTarget by remember { mutableStateOf("") }
    val nativeTargets = rememberAutomationTargets(engine,expanded)
    var scheduleType by remember { mutableStateOf(AutomationScheduleType.INTERVAL) }
    var intervalText by remember { mutableStateOf("60") }
    val dailyTime = remember { DailyAutomationTime() }
    var workingDir by remember { mutableStateOf("") }
    var detailsExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(expanded) {
        if (expanded) {
            name = ""
            prompt = ""
            engine = AutomationEngine.CODEX
            nativeTarget = ""
            scheduleType = AutomationScheduleType.INTERVAL
            intervalText = "60"
            dailyTime.hour = 9
            dailyTime.minute = 0
            workingDir = ""
            detailsExpanded = false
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
    val canCreate = prompt.isNotBlank() && (!engine.requiresNativeIdentity || nativeTargets.any{it.id==nativeTarget}) && when (scheduleType) {
        AutomationScheduleType.DAILY -> dailyTime.isReady
        else -> validMinutes
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.local_automations_new_task),
        label = "local_automation_create_card"
    ) {
        DsOptionRow(
            title = stringResource(R.string.local_automations_field_engine),
            options = engineOptions,
            selected = engine,
            onSelect = { engine = it; nativeTarget = "" },
            modifier = Modifier.fillMaxWidth()
        )
        AutomationNativeTarget(engine,nativeTargets,nativeTarget){ nativeTarget=it }
        DsTextField(
            value = prompt,
            onValueChange = { prompt = it },
            label = stringResource(R.string.local_automations_field_prompt),
            placeholder = stringResource(R.string.local_automations_field_prompt_hint),
            singleLine = false,
            minLines = 3,
            maxLines = 6
        )
        DsOptionRow(
            title = stringResource(R.string.local_automations_field_schedule),
            options = scheduleOptions,
            selected = scheduleType,
            onSelect = { scheduleType = it },
            modifier = Modifier.fillMaxWidth()
        )
        DsSegmentedContent(
            selected = scheduleType,
            indexOf = { t -> scheduleOptions.indexOfFirst { it.value == t } },
            modifier = Modifier.fillMaxWidth(),
            label = "local_automation_schedule_kind"
        ) { selectedType ->
            if (selectedType == AutomationScheduleType.DAILY) {
                AutomationDailyTimeWheels(dailyTime)
            } else {
                AutomationMinutesField(
                    value = intervalText,
                    onValueChange = { intervalText = it },
                    once = selectedType == AutomationScheduleType.ONCE
                )
            }
        }
        AutomationTaskDetailsFields(
            name, { name = it }, workingDir, { workingDir = it },
            detailsExpanded, { detailsExpanded = !detailsExpanded }
        )
        DsActionPair(
            secondaryLabel = stringResource(R.string.local_automations_cancel),
            primaryLabel = stringResource(R.string.local_automations_save),
            primaryEnabled = canCreate,
            onSecondary = onDismiss,
            onPrimary = {
                if (scheduleType == AutomationScheduleType.DAILY && !dailyTime.isReady) return@DsActionPair
                val intervalMins = intervalText.toIntOrNull()?.coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES) ?: 60
                val hour = dailyTime.hour.coerceIn(0, 23)
                val minute = dailyTime.minute.coerceIn(0, 59)
                val onceAt = if (scheduleType == AutomationScheduleType.ONCE) {
                    System.currentTimeMillis() + intervalMins * 60_000L
                } else {
                    0L
                }
                val task = LocalAutomationTask(name = "", prompt = "").copy(
                    name = name.trim().ifBlank { engine.displayName },
                    prompt = prompt.trim(),
                    engine = engine,
                    nativeTarget=nativeTarget,
                    nativeIdentity=nativeTargets.singleOrNull{it.id==nativeTarget}?.identity.orEmpty(),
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
    var nativeTarget by remember { mutableStateOf(initial?.nativeTarget.orEmpty()) }
    val nativeTargets = rememberAutomationTargets(engine,rescheduleTask==null)
    var scheduleType by remember { mutableStateOf(initial?.scheduleType ?: AutomationScheduleType.INTERVAL) }
    var intervalText by remember { mutableStateOf(if (rescheduleTask != null) "" else (initial?.intervalMinutes ?: 60).toString()) }
    val dailyTime = remember { DailyAutomationTime(initial?.dailyHour ?: 9, initial?.dailyMinute ?: 0) }
    var workingDir by remember { mutableStateOf(initial?.workingDir ?: "") }
    var requireWifi by remember { mutableStateOf(initial?.requireWifi ?: false) }
    var requireCharging by remember { mutableStateOf(initial?.requireCharging ?: false) }
    var notifyOnlyOnIssue by remember { mutableStateOf(initial?.notifyOnlyOnIssue ?: false) }
    var detailsExpanded by remember { mutableStateOf(false) }

    val validMinutes = (intervalText.toIntOrNull() ?: 0) >= LocalAutomationTask.MIN_INTERVAL_MINUTES
    val canSave = if (rescheduleTask != null) validMinutes else prompt.isNotBlank() && (!engine.requiresNativeIdentity || nativeTargets.any{it.id==nativeTarget}) && when (scheduleType) {
        AutomationScheduleType.DAILY -> dailyTime.isReady
        else -> validMinutes
    }

    SettingsSheet(
        title = stringResource(
            when {
                rescheduleTask != null -> R.string.local_automations_reschedule
                initial == null -> R.string.local_automations_new_task
                else -> R.string.local_automations_edit_task
            }
        ),
        subtitle = if (rescheduleTask != null) stringResource(R.string.local_automations_reschedule_detail) else null,
        onDismiss = onDismiss,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.local_automations_cancel),
                primaryLabel = stringResource(
                    if (rescheduleTask != null) R.string.local_automations_reschedule_confirm else R.string.local_automations_save
                ),
                primaryEnabled = canSave,
                onSecondary = onDismiss,
                onPrimary = {
                    if (rescheduleTask != null) {
                        val now = System.currentTimeMillis()
                        val minutes = intervalText.toIntOrNull()
                        if (minutes != null && minutes >= LocalAutomationTask.MIN_INTERVAL_MINUTES &&
                            rescheduleTask.requiresReschedule(now)
                        ) onSave(rescheduleTask.rescheduleOnce(now, minutes))
                        return@DsActionPair
                    }
                    if (scheduleType == AutomationScheduleType.DAILY && !dailyTime.isReady) return@DsActionPair
                    val intervalMins = intervalText.toIntOrNull()?.coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES) ?: 60
                    val hour = dailyTime.hour.coerceIn(0, 23)
                    val minute = dailyTime.minute.coerceIn(0, 59)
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
                        nativeTarget=nativeTarget,
                        nativeIdentity=nativeTargets.singleOrNull{it.id==nativeTarget}?.identity.orEmpty(),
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
                }
            )
        }
    ) {
        if (rescheduleTask != null) {
            AutomationMinutesField(intervalText, { intervalText = it }, once = true)
            return@SettingsSheet
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            DsOptionRow(
                title = stringResource(R.string.local_automations_field_engine),
                options = AutomationEngine.entries.filterNot { it == AutomationEngine.INSPECTION }.map { DsSegmentOption(it, it.displayName) },
                selected = engine,
                onSelect = { engine = it; nativeTarget="" },
                modifier = Modifier.fillMaxWidth()
            )
            AutomationNativeTarget(engine,nativeTargets,nativeTarget){nativeTarget=it}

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

            DsOptionRow(
                title = stringResource(R.string.local_automations_field_schedule),
                options = listOf(
                    DsSegmentOption(AutomationScheduleType.INTERVAL, stringResource(R.string.local_automations_sched_interval)),
                    DsSegmentOption(AutomationScheduleType.DAILY, stringResource(R.string.local_automations_sched_daily)),
                    DsSegmentOption(AutomationScheduleType.ONCE, stringResource(R.string.local_automations_sched_once))
                ),
                selected = scheduleType,
                onSelect = { scheduleType = it },
                modifier = Modifier.fillMaxWidth()
            )

            if (scheduleType == AutomationScheduleType.DAILY) {
                AutomationDailyTimeWheels(dailyTime)
            } else {
                AutomationMinutesField(intervalText, { intervalText = it }, once = scheduleType == AutomationScheduleType.ONCE)
            }

            AutomationTaskDetailsFields(
                name, { name = it }, workingDir, { workingDir = it },
                detailsExpanded, { detailsExpanded = !detailsExpanded }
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
                trailing = { DsSwitch(checked = notifyOnlyOnIssue, onCheckedChange = { notifyOnlyOnIssue = it }) }
            )
            DsSectionFooter(stringResource(R.string.local_automations_opt_quiet_desc))
        }
    }
}

@Composable
private fun AutomationTaskDetailsFields(
    name: String,
    onNameChange: (String) -> Unit,
    workingDir: String,
    onWorkingDirChange: (String) -> Unit,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    DsSettingsRow(
        title = stringResource(R.string.local_automations_name_and_directory),
        expanded = expanded,
        onClick = onToggle
    )
    DsExpandableContent(expanded = expanded) {
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.local_automations_field_name),
                value = name,
                onValueChange = onNameChange,
                placeholder = stringResource(R.string.local_automations_field_name_hint),
                imeAction = ImeAction.Next
            )
            DsFormFieldRow(
                label = stringResource(R.string.local_automations_field_workdir),
                value = workingDir,
                onValueChange = onWorkingDirChange,
                placeholder = stringResource(R.string.local_automations_field_workdir_hint),
                imeAction = ImeAction.Done,
                showDivider = false
            )
        }
    }
}

private class DailyAutomationTime(hour: Int = 9, minute: Int = 0) {
    var hour by mutableIntStateOf(hour)
    var minute by mutableIntStateOf(minute)
    var hourScrolling by mutableStateOf(false)
    var minuteScrolling by mutableStateOf(false)
    val isReady: Boolean get() = !hourScrolling && !minuteScrolling && hour in 0..23 && minute in 0..59
}

@Composable
private fun AutomationDailyTimeWheels(time: DailyAutomationTime) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        Column(Modifier.weight(1f)) {
            val label = stringResource(R.string.local_automations_field_hour)
            Text(label, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelMedium)
            DsNumberPicker(
                value = time.hour,
                range = 0..23,
                label = label,
                onValueChange = { time.hour = it },
                onScrollingChange = { time.hourScrolling = it },
                formatValue = { it.toString().padStart(2, '0') },
            )
        }
        Column(Modifier.weight(1f)) {
            val label = stringResource(R.string.local_automations_field_minute)
            Text(label, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelMedium)
            DsNumberPicker(
                value = time.minute,
                range = 0..59,
                label = label,
                onValueChange = { time.minute = it },
                onScrollingChange = { time.minuteScrolling = it },
                formatValue = { it.toString().padStart(2, '0') },
            )
        }
    }
}

@Composable
private fun AutomationMinutesField(value: String, onValueChange: (String) -> Unit, once: Boolean) {
    DsFormGroup {
        DsFormFieldRow(
            label = stringResource(
                if (once) R.string.local_automations_field_delay_mins else R.string.local_automations_field_interval_mins
            ),
            value = value,
            onValueChange = onValueChange,
            unit = "min",
            digitsOnly = true,
            maxLength = 4,
            imeAction = ImeAction.Done,
            showDivider = false
        )
    }
}

@Composable
private fun rememberAutomationTargets(engine:AutomationEngine,shown:Boolean):List<LocalAutomationScheduler.NativeTarget>{
    val app=LocalContext.current.applicationContext
    var choices by remember(engine,shown){mutableStateOf(emptyList<LocalAutomationScheduler.NativeTarget>())}
    LaunchedEffect(engine,shown){
        if(shown&&engine.requiresNativeIdentity){
            choices=try{LocalAutomationScheduler.nativeTargets(app,engine)}
            catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
            catch(_:Exception){emptyList()}
        }
    }
    return choices
}

@Composable
private fun AutomationNativeTarget(engine:AutomationEngine,choices:List<LocalAutomationScheduler.NativeTarget>,selected:String,onSelect:(String)->Unit){
    if(!engine.requiresNativeIdentity)return
    if(choices.isEmpty()) {
        DsSectionFooter(stringResource(R.string.local_automation_native_unavailable))
    } else if(engine.requiresTarget) {
        // A blank "choose" item avoids silently assigning the first provider.
        val options=listOf(DsSegmentOption("",stringResource(R.string.local_automation_choose_native)))+
            choices.map{DsSegmentOption(it.id,it.label)}
        DsOptionRow(title=stringResource(R.string.local_automations_field_engine),options=options,
            selected=selected,onSelect=onSelect,modifier=Modifier.fillMaxWidth())
    } else {
        DsSectionFooter(choices.single().label)
    }
}
