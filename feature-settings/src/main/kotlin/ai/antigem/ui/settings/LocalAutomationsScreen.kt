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
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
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
    var permsExpanded by remember { mutableStateOf(false) }
    var detailTaskId by remember { mutableStateOf<String?>(null) }
    var editingTask by remember { mutableStateOf<LocalAutomationTask?>(null) }
    var rescheduling by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<LocalAutomationTask?>(null) }
    var expandedRunId by remember { mutableStateOf<String?>(null) }

    val missingPermIndices = remember(permStatus) {
        buildList {
            if (!permStatus.canScheduleExactAlarms) add(0)
            if (!permStatus.ignoringBatteryOptimizations) add(1)
            if (!permStatus.notificationsEnabled) add(3)
        }
    }
    val allPermsGranted = missingPermIndices.isEmpty()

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

    DsSettingsSubPage {
        // 1. Missing Background Permissions (only shown concisely at top when any permission is missing)
        if (!allPermsGranted) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(
                    title = stringResource(R.string.local_automations_perms_title),
                    subtitle = stringResource(R.string.local_automations_perms_subtitle)
                )
                DsSettingsGroup(count = missingPermIndices.size, containerColor = cardBg) { i ->
                    LocalAutomationPermissionRow(missingPermIndices[i], permStatus, context)
                }
            }
        }

        if (failed) DsHintBanner(
            text = stringResource(R.string.local_automations_error),
            tone = DsStatusTone.WARNING
        )

        // 2. Scheduled Tasks List (appears immediately on screen 1)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = stringResource(R.string.local_automations_tasks_title),
                subtitle = stringResource(R.string.local_automations_tasks_subtitle),
                trailingAction = if (tasks.isNotEmpty()) {
                    {
                        DsIconButton(
                            icon = DsRoundedIcons.Add,
                            label = stringResource(R.string.local_automations_new_task),
                            onClick = { openEditor() }
                        )
                    }
                } else null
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
                DsSettingsGroup(count = tasks.size, containerColor = cardBg) { index ->
                    val task = tasks[index]
                    LocalAutomationTaskCard(
                        task = task,
                        isRunning = runningTaskId == task.id,
                        onToggle = { enabled ->
                            if (enabled && task.requiresReschedule(System.currentTimeMillis())) openEditor(task, reschedule = true)
                            else LocalAutomationScheduler.toggleTask(context, task.id, enabled)
                        },
                        onReschedule = { openEditor(task, reschedule = true) },
                        onOpenDetail = { detailTaskId = task.id }
                    )
                }
            }
        }

        LocalProjectReviewEntry(cardBg, codex)
        ExternalMcpSettings(cardBg)

        // 3. Background Permissions (auto-collapsed into a single compact status row below Tasks when all granted)
        if (allPermsGranted) {
            DsGroupedCard(containerColor = cardBg) {
                DsSettingsRow(
                    title = stringResource(R.string.local_automations_perms_title),
                    icon = DsRoundedIcons.Security,
                    trailing = {
                        DsStatusPill(
                            label = stringResource(R.string.local_automations_perm_granted),
                            tone = DsStatusTone.SUCCESS
                        )
                    },
                    expanded = permsExpanded,
                    onClick = { permsExpanded = !permsExpanded }
                )
                DsExpandableContent(expanded = permsExpanded) {
                    Column(Modifier.fillMaxWidth()) {
                        for (idx in 0 until 4) {
                            DsHairlineDivider()
                            LocalAutomationPermissionRow(idx, permStatus, context)
                        }
                    }
                }
            }
        }

        // 4. Recent Execution History
        if (runs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(
                    title = stringResource(R.string.local_automations_history_title),
                    subtitle = stringResource(R.string.local_automations_history_subtitle),
                    trailingAction = {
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

    }

    val detailTask = detailTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
    if (detailTask != null) {
        LocalAutomationTaskDetailSheet(
            task = detailTask,
            isRunning = runningTaskId == detailTask.id,
            onDismiss = { detailTaskId = null },
            onRunNow = {
                if (runningTaskId == detailTask.id || detailTask.manualPending) LocalAutomationScheduler.stop(context, detailTask.id)
                else LocalAutomationScheduler.runNow(context, detailTask.id)
            },
            onEdit = {
                detailTaskId = null
                openEditor(detailTask)
            },
            onReschedule = {
                detailTaskId = null
                openEditor(detailTask, reschedule = true)
            },
            onDelete = {
                detailTaskId = null
                confirmDelete = detailTask
            }
        )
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

@Composable
private fun LocalAutomationPermissionRow(
    idx: Int,
    permStatus: LocalAutomationPermissions.Status,
    context: Context
) {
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

@Composable
private fun LocalAutomationTaskCard(
    task: LocalAutomationTask,
    isRunning: Boolean,
    onToggle: (Boolean) -> Unit,
    onReschedule: () -> Unit,
    onOpenDetail: () -> Unit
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
    val tileTint = if (task.enabled || isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val tileBg = if (task.enabled || isRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)

    val schedulePart = if (needsReschedule) stringResource(R.string.local_automations_summary_once_elapsed)
        else formatScheduleSummary(task)
    val statusPart = when {
        isRunning -> stringResource(R.string.local_automations_status_running)
        task.pausedByCircuitBreaker -> stringResource(R.string.local_automations_blocked)
        task.lastStatus != null -> runStatusLabel(task.lastStatus!!)
        task.enabled && task.nextRunAtMs > 0L -> stringResource(R.string.local_automations_next_run, formatShortTime(task.nextRunAtMs))
        else -> null
    }
    val summaryLine = listOfNotNull(schedulePart, statusPart).joinToString(" · ")

    DsSettingsRow(
        title = task.name,
        subtitle = summaryLine,
        leading = {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tileBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Clock,
                    contentDescription = null,
                    tint = tileTint,
                    modifier = Modifier.size(18.dp)
                )
            }
        },
        trailing = {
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
        },
        onClick = onOpenDetail
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LocalAutomationTaskDetailSheet(
    task: LocalAutomationTask,
    isRunning: Boolean,
    onDismiss: () -> Unit,
    onRunNow: () -> Unit,
    onEdit: () -> Unit,
    onReschedule: () -> Unit,
    onDelete: () -> Unit
) {
    val needsReschedule = task.requiresReschedule(System.currentTimeMillis())
    val scheduleText = if (needsReschedule) stringResource(R.string.local_automations_summary_once_elapsed)
        else formatScheduleSummary(task)

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.lg,
                end = AgclioDesign.spacing.lg,
                bottom = AgclioDesign.spacing.lg
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(
                title = task.name,
                subtitle = scheduleText
            )

            if (task.pausedByCircuitBreaker) {
                DsHintBanner(
                    text = stringResource(R.string.local_automations_circuit_breaker_hint),
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.WARNING
                )
            }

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

            DsGroupedCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.cardPadding),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    Text(
                        text = stringResource(R.string.local_automations_field_prompt),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SelectionContainer {
                        Text(
                            text = if (task.engine == AutomationEngine.INSPECTION) stringResource(R.string.local_project_review_title) else task.prompt,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    if (task.workingDir.isNotBlank()) {
                        Spacer(Modifier.height(AgclioDesign.spacing.xs))
                        Text(
                            text = task.workingDir,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                if (needsReschedule) {
                    DsButton(
                        text = stringResource(R.string.local_automations_reschedule),
                        kind = DsButtonKind.PRIMARY,
                        enabled = !isRunning && !task.manualPending,
                        onClick = onReschedule,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsButton(
                        text = stringResource(
                            if (isRunning || task.manualPending) R.string.local_automations_stop
                            else R.string.local_automations_run_now
                        ),
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = if (isRunning || task.manualPending) null else DsRoundedIcons.Play,
                        onClick = onRunNow,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (task.engine != AutomationEngine.INSPECTION) {
                    DsButton(
                        text = stringResource(R.string.local_automations_edit),
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Edit,
                        enabled = !isRunning,
                        onClick = onEdit,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                DsDangerRow(
                    label = stringResource(R.string.local_automations_delete_confirm),
                    icon = DsRoundedIcons.Delete,
                    enabled = !isRunning,
                    onClick = onDelete
                )
            }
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
