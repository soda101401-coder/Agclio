package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.automation.AutomationEngine
import ai.antigem.data.automation.AutomationScheduleType
import ai.antigem.data.automation.LocalAutomationTask
import ai.antigem.data.automation.LocalAutomationScheduler
import androidx.compose.ui.platform.LocalContext
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsInputDialog
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsNumberPicker
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarIconButton
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.selection.selectableGroup


private enum class AutomationEditorPage { FORM, ENGINE, TARGET }

@Composable
internal fun LocalAutomationEditorDialog(
    initial: LocalAutomationTask?,
    reschedule: Boolean,
    onDismiss: () -> Unit,
    onSave: (LocalAutomationTask) -> Unit,
) {
    if (reschedule && initial != null) {
        LocalAutomationRescheduleDialog(initial, onDismiss, onSave)
        return
    }

    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var prompt by remember(initial?.id) { mutableStateOf(initial?.prompt.orEmpty()) }
    var engine by remember(initial?.id) { mutableStateOf(initial?.engine ?: AutomationEngine.CODEX) }
    var nativeTarget by remember(initial?.id) { mutableStateOf(initial?.nativeTarget.orEmpty()) }
    val nativeTargets = rememberAutomationTargets(engine, shown = true)
    var scheduleType by remember(initial?.id) { mutableStateOf(initial?.scheduleType ?: AutomationScheduleType.INTERVAL) }
    var intervalText by remember(initial?.id) { mutableStateOf((initial?.intervalMinutes ?: 60).toString()) }
    val dailyTime = remember(initial?.id) { DailyAutomationTime(initial?.dailyHour ?: 9, initial?.dailyMinute ?: 0) }
    var workingDir by remember(initial?.id) { mutableStateOf(initial?.workingDir.orEmpty()) }
    var requireWifi by remember(initial?.id) { mutableStateOf(initial?.requireWifi ?: false) }
    var requireCharging by remember(initial?.id) { mutableStateOf(initial?.requireCharging ?: false) }
    var notifyOnlyOnIssue by remember(initial?.id) { mutableStateOf(initial?.notifyOnlyOnIssue ?: false) }
    var page by remember(initial?.id) { mutableStateOf(AutomationEditorPage.FORM) }

    val engineOptions = remember { AutomationEngine.entries.filterNot { it == AutomationEngine.INSPECTION || it.retired } }
    val scheduleOptions = listOf(
        DsSegmentOption(AutomationScheduleType.INTERVAL, stringResource(R.string.local_automations_sched_interval)),
        DsSegmentOption(AutomationScheduleType.DAILY, stringResource(R.string.local_automations_sched_daily)),
        DsSegmentOption(AutomationScheduleType.ONCE, stringResource(R.string.local_automations_sched_once))
    )
    val selectedTarget = nativeTargets.singleOrNull { it.id == nativeTarget }
    val interval = intervalText.toIntOrNull()
    val canSave = !engine.retired && prompt.isNotBlank() && (!engine.requiresNativeIdentity || selectedTarget != null) &&
        if (scheduleType == AutomationScheduleType.DAILY) dailyTime.isReady
        else interval != null && interval >= LocalAutomationTask.MIN_INTERVAL_MINUTES

    fun selectEngine(value: AutomationEngine) {
        if (value != engine) {
            engine = value
            nativeTarget = ""
        }
        page = AutomationEditorPage.FORM
    }

    fun submit() {
        if (!canSave) return
        val mins = interval?.coerceAtLeast(LocalAutomationTask.MIN_INTERVAL_MINUTES) ?: 60
        val now = System.currentTimeMillis()
        val onceAt = if (scheduleType != AutomationScheduleType.ONCE) 0L
            else if (initial != null && initial.scheduleType == scheduleType &&
                initial.intervalMinutes == mins && initial.onceAtMs > now) initial.onceAtMs
            else now + mins * 60_000L
        onSave(
            (initial ?: LocalAutomationTask(name = "", prompt = "")).copy(
                name = name.trim().ifBlank { engine.displayName },
                prompt = prompt.trim(),
                engine = engine,
                nativeTarget = nativeTarget,
                nativeIdentity = selectedTarget?.identity.orEmpty(),
                workingDir = workingDir.trim(),
                scheduleType = scheduleType,
                intervalMinutes = mins,
                dailyHour = dailyTime.hour.coerceIn(0, 23),
                dailyMinute = dailyTime.minute.coerceIn(0, 59),
                onceAtMs = onceAt,
                enabled = initial?.enabled ?: true,
                requireWifi = requireWifi,
                requireCharging = requireCharging,
                notifyOnlyOnIssue = notifyOnlyOnIssue
            )
        )
    }

    val choosing = page != AutomationEditorPage.FORM
    SettingsSheet(
        title = stringResource(
            when (page) {
                AutomationEditorPage.ENGINE -> R.string.local_automations_field_engine
                AutomationEditorPage.TARGET -> R.string.local_automation_choose_native
                AutomationEditorPage.FORM -> if (initial == null) R.string.local_automations_new_task
                    else R.string.local_automations_edit_task
            }
        ),
        onDismiss = onDismiss,
        leading = {
            DsTopBarIconButton(
                icon = if (choosing) DsRoundedIcons.Back else DsRoundedIcons.Close,
                contentDescription = stringResource(
                    if (choosing) R.string.agent_approval_panel_back else R.string.local_automations_cancel
                ),
                onClick = { if (choosing) page = AutomationEditorPage.FORM else onDismiss() }
            )
        },
        headerActions = {
            if (!choosing) {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.local_automations_save),
                    enabled = canSave,
                    onClick = ::submit
                )
            }
        }
    ) {
        BackHandler(enabled = choosing) { page = AutomationEditorPage.FORM }
        DsMorphingContent(
            targetState = page,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to == AutomationEditorPage.FORM) -1 else 1 },
            label = "local_automation_editor_page"
        ) { current ->
            when (current) {
                AutomationEditorPage.ENGINE -> AutomationEditorChoices(
                    entries = engineOptions,
                    selected = engine,
                    label = { it.displayName },
                    onSelect = ::selectEngine
                )
                AutomationEditorPage.TARGET -> AutomationEditorChoices(
                    entries = nativeTargets,
                    selected = selectedTarget,
                    label = { it.label },
                    onSelect = {
                        nativeTarget = it.id
                        page = AutomationEditorPage.FORM
                    }
                )
                AutomationEditorPage.FORM -> Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsSettingsRow(
                        title = stringResource(R.string.local_automations_field_engine),
                        trailingText = engine.displayName,
                        showChevron = true,
                        onClick = { page = AutomationEditorPage.ENGINE }
                    )
                    if (engine.requiresNativeIdentity) {
                        when {
                            nativeTargets.isEmpty() ->
                                DsSectionFooter(stringResource(R.string.local_automation_native_unavailable))
                            !engine.requiresTarget -> DsSectionFooter(nativeTargets.single().label)
                            nativeTargets.size in 2..5 -> DsOptionRow(
                                title = stringResource(R.string.local_automation_choose_native),
                                options = nativeTargets.map { DsSegmentOption(it.id, it.label) },
                                selected = nativeTarget,
                                onSelect = { nativeTarget = it }
                            )
                            else -> DsSettingsRow(
                                title = stringResource(R.string.local_automation_choose_native),
                                trailingText = selectedTarget?.label,
                                showChevron = true,
                                onClick = { page = AutomationEditorPage.TARGET }
                            )
                        }
                    }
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
                        onSelect = { scheduleType = it }
                    )
                    DsSegmentedContent(
                        selected = scheduleType,
                        indexOf = { type -> scheduleOptions.indexOfFirst { it.value == type } },
                        modifier = Modifier.fillMaxWidth(),
                        label = "local_automation_schedule_kind"
                    ) { type ->
                        if (type == AutomationScheduleType.DAILY) AutomationDailyTimeWheels(dailyTime)
                        else AutomationMinutesField(intervalText, { intervalText = it }, once = type == AutomationScheduleType.ONCE)
                    }
                    DsSectionHeader(title = stringResource(R.string.local_automations_name_and_directory))
                    DsFormFieldRow(
                        label = stringResource(R.string.local_automations_field_name),
                        value = name,
                        onValueChange = { name = it },
                        placeholder = stringResource(R.string.local_automations_field_name_hint),
                        imeAction = ImeAction.Next
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.local_automations_field_workdir),
                        value = workingDir,
                        onValueChange = { workingDir = it },
                        placeholder = stringResource(R.string.local_automations_field_workdir_hint),
                        imeAction = ImeAction.Done,
                        showDivider = false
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
    }
}

@Composable
private fun <T> AutomationEditorChoices(
    entries: List<T>,
    selected: T?,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        if (entries.size >= 10) {
            DsSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.agclio_settings_picker_search),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        val visible = if (query.isBlank()) entries else entries.filter { label(it).contains(query.trim(), ignoreCase = true) }
        if (visible.isEmpty()) {
            DsSectionFooter(stringResource(R.string.agclio_settings_picker_empty))
        }
        Column(modifier = Modifier.selectableGroup()) {
            visible.forEach { item ->
                DsChoiceRow(title = label(item), selected = item == selected, onClick = { onSelect(item) })
            }
        }
    }
}

@Composable
private fun LocalAutomationRescheduleDialog(
    task: LocalAutomationTask,
    onDismiss: () -> Unit,
    onSave: (LocalAutomationTask) -> Unit,
) {
    val delay = stringResource(R.string.local_automations_field_delay_mins)
    DsInputDialog(
        title = stringResource(R.string.local_automations_reschedule),
        label = delay,
        supportingText = stringResource(R.string.local_automations_reschedule_detail),
        initialValue = "",
        confirmLabel = stringResource(R.string.local_automations_reschedule_confirm),
        dismissLabel = stringResource(R.string.local_automations_cancel),
        unit = "min",
        digitsOnly = true,
        maxLength = 4,
        validator = { value ->
            if ((value.toIntOrNull() ?: 0) < LocalAutomationTask.MIN_INTERVAL_MINUTES) delay else null
        },
        onConfirm = { value ->
            val now = System.currentTimeMillis()
            val mins = value.toIntOrNull()
            if (mins != null && mins >= LocalAutomationTask.MIN_INTERVAL_MINUTES &&
                task.requiresReschedule(now)
            ) onSave(task.rescheduleOnce(now, mins))
        },
        onDismiss = onDismiss
    )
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
