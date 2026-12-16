package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.automation.AutomationEngine
import ai.antigem.data.automation.AutomationRunStatus
import ai.antigem.data.automation.AutomationScheduleType
import ai.antigem.data.automation.LOCAL_REVIEW
import ai.antigem.data.automation.captureInspectionDraftScope
import ai.antigem.data.automation.matchesInspection
import ai.antigem.data.automation.LocalAutomationPermissions
import ai.antigem.data.automation.LocalAutomationRun
import ai.antigem.data.automation.LocalAutomationScheduler
import ai.antigem.data.automation.LocalAutomationTask
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalAutomationsScreen(cardBg: Color, codex: CodexChatBackend?) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val failed by LocalAutomationScheduler.error.collectAsState()
    val tasks by LocalAutomationScheduler.tasks.collectAsState()
    val runs by LocalAutomationScheduler.runs.collectAsState()
    val runningTaskId by LocalAutomationScheduler.runningTaskId.collectAsState()

    var permStatus by remember { mutableStateOf(LocalAutomationPermissions.check(context)) }
    var editingTask by remember { mutableStateOf<LocalAutomationTask?>(null) }
    var rescheduling by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<LocalAutomationTask?>(null) }
    var expandedRunId by remember { mutableStateOf<String?>(null) }

    fun openEditor(task: LocalAutomationTask? = null, reschedule: Boolean = false) {
        editingTask = task
        rescheduling = reschedule
        showEditor = true
    }

    LaunchedEffect(Unit) {
        LocalAutomationScheduler.initialize(context)
        permStatus = LocalAutomationPermissions.check(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permStatus = LocalAutomationPermissions.check(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SettingsPageBody {
        // 1. Background Wake-up Permissions Checklist (Android + Xiaomi/OEM AutoStart)
        DsSectionHeader(
            title = stringResource(R.string.local_automations_perms_title),
            subtitle = stringResource(R.string.local_automations_perms_subtitle)
        )
        DsSettingsGroup(count = 4, containerColor = cardBg) { idx ->
            when (idx) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.local_automations_perm_exact_alarm),
                    subtitle = stringResource(R.string.local_automations_perm_exact_alarm_desc),
                    icon = DsRoundedIcons.Clock,
                    trailing = {
                        DsStatusPill(
                            label = stringResource(
                                if (permStatus.canScheduleExactAlarms) R.string.local_automations_perm_granted
                                else R.string.local_automations_perm_needed
                            ),
                            tone = if (permStatus.canScheduleExactAlarms) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                        )
                    },
                    onClick = { LocalAutomationPermissions.openExactAlarmSettings(context) }
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.local_automations_perm_battery),
                    subtitle = stringResource(R.string.local_automations_perm_battery_desc),
                    icon = DsRoundedIcons.Power,
                    trailing = {
                        DsStatusPill(
                            label = stringResource(
                                if (permStatus.ignoringBatteryOptimizations) R.string.local_automations_perm_granted
                                else R.string.local_automations_perm_needed
                            ),
                            tone = if (permStatus.ignoringBatteryOptimizations) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                        )
                    },
                    onClick = { LocalAutomationPermissions.openBatteryOptimizationSettings(context) }
                )
                2 -> DsSettingsRow(
                    title = stringResource(
                        if (permStatus.isXiaomiFamily) R.string.local_automations_perm_autostart_xiaomi
                        else R.string.local_automations_perm_autostart
                    ),
                    subtitle = stringResource(R.string.local_automations_perm_autostart_desc),
                    icon = DsRoundedIcons.Bolt,
                    showChevron = true,
                    onClick = { LocalAutomationPermissions.openAutoStartSettings(context) }
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.local_automations_perm_notifications),
                    subtitle = stringResource(R.string.local_automations_perm_notifications_desc),
                    icon = DsRoundedIcons.Security,
                    trailing = {
                        DsStatusPill(
                            label = stringResource(
                                if (permStatus.notificationsEnabled) R.string.local_automations_perm_granted
                                else R.string.local_automations_perm_needed
                            ),
                            tone = if (permStatus.notificationsEnabled) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                        )
                    },
                    onClick = { LocalAutomationPermissions.openNotificationSettings(context) }
                )
            }
        }

        if (failed) DsHintBanner(
            text = stringResource(R.string.local_automations_error),
            tone = DsStatusTone.WARNING
        )
        // 2. Primary Create Action
        if (tasks.isNotEmpty()) DsButton(
            text = stringResource(R.string.local_automations_new_task),
            leadingIcon = DsRoundedIcons.Add,
            onClick = { openEditor() },
            modifier = Modifier.fillMaxWidth()
        )

        LocalProjectReviewEntry(cardBg, codex)
        ExternalMcpSettings(cardBg)

        // 3. Scheduled Tasks List
        DsSectionHeader(
            title = stringResource(R.string.local_automations_tasks_title),
            subtitle = stringResource(R.string.local_automations_tasks_subtitle)
        )
        if (tasks.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Clock,
                title = stringResource(R.string.local_automations_empty_title),
                subtitle = stringResource(R.string.local_automations_empty_subtitle),
                actionLabel = stringResource(R.string.local_automations_new_task),
                onAction = { openEditor() }
            )
        } else {
            tasks.forEach { task ->
                LocalAutomationTaskCard(
                    task = task,
                    isRunning = runningTaskId == task.id,
                    cardBg = cardBg,
                    onToggle = { enabled ->
                        if (enabled && task.requiresReschedule(System.currentTimeMillis())) openEditor(task, reschedule = true)
                        else LocalAutomationScheduler.toggleTask(context, task.id, enabled)
                    },
                    onRunNow = {
                        if (runningTaskId == task.id || task.manualPending) LocalAutomationScheduler.stop(context, task.id)
                        else LocalAutomationScheduler.runNow(context, task.id)
                    },
                    onEdit = { openEditor(task) },
                    onReschedule = { openEditor(task, reschedule = true) },
                    onDelete = { confirmDelete = task }
                )
            }
        }

        // 4. Recent Execution History
        if (runs.isNotEmpty()) {
            DsSectionHeader(
                title = stringResource(R.string.local_automations_history_title),
                subtitle = stringResource(R.string.local_automations_history_subtitle),
                trailing = {
                    DsButton(
                        text = stringResource(R.string.local_automations_clear_history),
                        kind = DsButtonKind.TEXT,
                        onClick = { LocalAutomationScheduler.clearRuns(context) }
                    )
                }
            )
            SettingsContentCard(containerColor = cardBg) {
                runs.take(20).forEachIndexed { index, run ->
                    if (index > 0) DsHairlineDivider()
                    val expanded = expandedRunId == run.id
                    LocalAutomationRunRow(
                        run = run,
                        expanded = expanded,
                        onToggleExpand = {
                            expandedRunId = if (expanded) null else run.id
                        }
                    )
                }
            }
        }

    }

    if (showEditor) {
        LocalAutomationEditorDialog(
            initial = editingTask,
            reschedule = rescheduling,
            onDismiss = { showEditor = false },
            onSave = { task ->
                LocalAutomationScheduler.upsertTask(context, task, keepBinding = rescheduling)
                showEditor = false
            }
        )
    }

    confirmDelete?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.local_automations_delete_title),
            message = stringResource(R.string.local_automations_delete_message, target.name),
            confirmLabel = stringResource(R.string.local_automations_delete_confirm),
            dismissLabel = stringResource(R.string.local_automations_cancel),
            destructive = true,
            onConfirm = {
                LocalAutomationScheduler.deleteTask(context, target.id)
                confirmDelete = null
            },
            onDismiss = { confirmDelete = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalAutomationTaskCard(
    task: LocalAutomationTask,
    isRunning: Boolean,
    cardBg: Color,
    onToggle: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onEdit: () -> Unit,
    onReschedule: () -> Unit,
    onDelete: () -> Unit
) {
    // Disabled one-time schedules do not get a scheduler event when their original time expires.
    var scheduleClock by remember(task.onceAtMs, task.enabled) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(task) {
        if (!task.enabled && task.engine != AutomationEngine.INSPECTION &&
            task.scheduleType == AutomationScheduleType.ONCE
        ) {
            val remaining = task.onceAtMs - System.currentTimeMillis()
            if (remaining > 0L) delay(remaining)
            scheduleClock = System.currentTimeMillis()
        }
    }
    val needsReschedule = task.requiresReschedule(scheduleClock)
    SettingsContentCard(containerColor = cardBg) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = task.name,
                    style = AgclioDesign.typography.rowTitle,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (needsReschedule) stringResource(R.string.local_automations_summary_once_elapsed)
                    else formatScheduleSummary(task),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (needsReschedule) {
                DsButton(
                    text = stringResource(R.string.local_automations_reschedule),
                    kind = DsButtonKind.TEXT,
                    enabled = !isRunning && !task.manualPending,
                    onClick = onReschedule
                )
            } else if (task.engine != AutomationEngine.INSPECTION || task.scheduleType != AutomationScheduleType.ONCE) {
                DsSwitch(checked = task.enabled, onCheckedChange = onToggle, enabled = !isRunning)
            }
        }

        if (task.pausedByCircuitBreaker) {
            Spacer(Modifier.height(AgclioDesign.spacing.xs))
            DsHintBanner(
                text = stringResource(R.string.local_automations_circuit_breaker_hint),
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING
            )
        }

        Spacer(Modifier.height(AgclioDesign.spacing.xs))
        Text(
            text = if (task.engine == AutomationEngine.INSPECTION) stringResource(R.string.local_project_review_title) else task.prompt,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.height(AgclioDesign.spacing.sm))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            DsStatusPill(label = task.engine.displayName, tone = DsStatusTone.NEUTRAL)
            if (isRunning) {
                DsStatusPill(
                    label = stringResource(R.string.local_automations_status_running),
                    tone = DsStatusTone.SUCCESS,
                    lifecycleDot = true
                )
            } else if (task.enabled && task.nextRunAtMs > 0L) {
                DsStatusPill(
                    label = stringResource(R.string.local_automations_next_run, formatShortTime(task.nextRunAtMs)),
                    tone = DsStatusTone.NEUTRAL
                )
            }
            if (task.requireWifi) {
                DsStatusPill(label = "Wi-Fi", tone = DsStatusTone.NEUTRAL)
            }
            if (task.requireCharging) {
                DsStatusPill(label = stringResource(R.string.local_automations_tag_charging), tone = DsStatusTone.NEUTRAL)
            }
            task.lastStatus?.let { st ->
                DsStatusPill(
                    label = runStatusLabel(st),
                    tone = runStatusTone(st)
                )
            }
        }

        Spacer(Modifier.height(AgclioDesign.spacing.sm))
        DsHairlineDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End
        ) {
            DsButton(
                text = stringResource(if (isRunning || task.manualPending) R.string.local_automations_stop
                    else R.string.local_automations_run_now),
                kind = DsButtonKind.TEXT,
                leadingIcon = if (isRunning || task.manualPending) null else DsRoundedIcons.Play,
                onClick = onRunNow
            )
            if (task.engine != AutomationEngine.INSPECTION) DsIconButton(
                icon = DsRoundedIcons.Edit,
                label = stringResource(R.string.local_automations_edit),
                enabled = !isRunning,
                onClick = onEdit
            )
            DsIconButton(
                icon = DsRoundedIcons.Delete,
                label = stringResource(R.string.local_automations_delete_confirm),
                tint = MaterialTheme.colorScheme.error,
                enabled = !isRunning,
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun LocalAutomationRunRow(
    run: LocalAutomationRun,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DsSettingsRow(
            title = run.taskName,
            subtitle = "${run.engine.displayName} · ${formatShortTime(run.startedAtMs)} · ${(run.durationMs / 1000L).coerceAtLeast(1L)}s",
            trailing = {
                DsStatusPill(label = runStatusLabel(run.status), tone = runStatusTone(run.status))
            },
            expanded = expanded,
            onClick = onToggleExpand
        )
        DsExpandableContent(expanded = expanded) {
            Text(
                text = if (run.engine == AutomationEngine.INSPECTION) inspectionSummary(run)
                    else run.summary.ifBlank { "exit=${run.exitCode}" },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** History is app-wide. Only expose relative paths to the original local scope. */
@Composable
private fun inspectionSummary(run: LocalAutomationRun): String {
    if ('\n' !in run.summary) return run.summary.ifBlank { runStatusLabel(run.status) }
    val context = LocalContext.current.applicationContext
    val tasks by LocalAutomationScheduler.tasks.collectAsState()
    val task = tasks.singleOrNull { it.id == run.taskId } ?: return run.summary.substringBefore('\n')
    val verified by produceState<String?>(null, task, run.id) {
        value = withContext(Dispatchers.IO) {
            run.id.takeIf { task.matchesInspection(captureInspectionDraftScope(context, task.workingDir, LOCAL_REVIEW)) }
        }
    }
    return if (verified == run.id) run.summary else run.summary.substringBefore('\n')
}

@Composable
private fun LocalAutomationEditorDialog(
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

@Composable
private fun formatScheduleSummary(task: LocalAutomationTask): String = when (task.scheduleType) {
    AutomationScheduleType.INTERVAL -> stringResource(R.string.local_automations_summary_interval, task.intervalMinutes)
    AutomationScheduleType.DAILY -> stringResource(
        R.string.local_automations_summary_daily,
        "%02d:%02d".format(task.dailyHour, task.dailyMinute)
    )
    AutomationScheduleType.ONCE -> stringResource(R.string.local_automations_summary_once)
}

@Composable
private fun runStatusLabel(status: AutomationRunStatus): String = when (status) {
    AutomationRunStatus.REVIEW -> stringResource(R.string.local_project_review_attention)
    AutomationRunStatus.SUCCESS -> stringResource(R.string.local_automations_status_success)
    AutomationRunStatus.FAILED -> stringResource(R.string.local_automations_status_failed)
    AutomationRunStatus.TIMEOUT -> stringResource(R.string.local_automations_status_timeout)
    AutomationRunStatus.DEFERRED -> stringResource(R.string.local_automations_status_deferred)
    AutomationRunStatus.UNKNOWN -> stringResource(R.string.local_automations_unknown)
    AutomationRunStatus.BLOCKED -> stringResource(R.string.local_automations_blocked)
    AutomationRunStatus.CANCELLED -> stringResource(R.string.local_automations_status_cancelled)
}

private fun runStatusTone(status: AutomationRunStatus): DsStatusTone = when (status) {
    AutomationRunStatus.SUCCESS -> DsStatusTone.SUCCESS
    AutomationRunStatus.FAILED, AutomationRunStatus.TIMEOUT -> DsStatusTone.DANGER
    AutomationRunStatus.REVIEW, AutomationRunStatus.BLOCKED, AutomationRunStatus.UNKNOWN, AutomationRunStatus.DEFERRED -> DsStatusTone.WARNING
    AutomationRunStatus.CANCELLED -> DsStatusTone.NEUTRAL
}

private fun formatShortTime(epochMs: Long): String {
    if (epochMs <= 0L) return "--"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
}
