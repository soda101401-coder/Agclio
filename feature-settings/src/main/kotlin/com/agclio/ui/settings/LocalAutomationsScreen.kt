package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.automation.AutomationEngine
import com.agclio.data.automation.AutomationRunStatus
import com.agclio.data.automation.AutomationScheduleType
import com.agclio.data.automation.LOCAL_REVIEW
import com.agclio.data.automation.captureInspectionDraftScope
import com.agclio.data.automation.matchesInspection
import com.agclio.data.automation.LocalAutomationPermissions
import com.agclio.data.automation.LocalAutomationRun
import com.agclio.data.automation.LocalAutomationScheduler
import com.agclio.data.automation.AutomationDeferralReason
import com.agclio.data.automation.LocalAutomationTask
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsBottomNoticeCard
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalAutomationsScreen(cardBg: Color, codex: CodexSessionFacade?, onAskAgent: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val failed by LocalAutomationScheduler.error.collectAsStateWithLifecycle()
    val tasks by LocalAutomationScheduler.tasks.collectAsStateWithLifecycle()
    val runs by LocalAutomationScheduler.runs.collectAsStateWithLifecycle()
    val runningTaskId by LocalAutomationScheduler.runningTaskId.collectAsStateWithLifecycle()

    var permStatus by remember { mutableStateOf(LocalAutomationPermissions.check(context)) }
    var showPermissions by remember { mutableStateOf(false) }
    var detailTaskId by remember { mutableStateOf<String?>(null) }
    var editingTask by remember { mutableStateOf<LocalAutomationTask?>(null) }
    var rescheduling by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<LocalAutomationTask?>(null) }
    var confirmClearHistory by remember { mutableStateOf(false) }
    var selectedRunId by remember { mutableStateOf<String?>(null) }
    var showSelectedRunDetails by remember { mutableStateOf(false) }

    val missingPermIndices = remember(permStatus) {
        buildList {
            if (!permStatus.canScheduleExactAlarms) add(0)
            if (!permStatus.ignoringBatteryOptimizations) add(1)
            if (!permStatus.notificationsEnabled) add(3)
        }
    }
    val allPermsGranted = missingPermIndices.isEmpty()

    fun openEditor(task: LocalAutomationTask, reschedule: Boolean = false) {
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
        // 1. Missing Background Permissions (only shown concisely at top when any permission is missing)
        if (!allPermsGranted) {
            SettingsSection(
                title = stringResource(R.string.local_automations_perms_title),
                footer = stringResource(R.string.local_automations_perms_subtitle)
            ) {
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
        SettingsSection(
            title = stringResource(R.string.local_automations_tasks_title),
            footer = stringResource(R.string.local_automations_tasks_subtitle)
        ) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(
                    title = stringResource(R.string.local_automations_new_task),
                    subtitle = stringResource(R.string.local_automations_agent_entry_detail),
                    icon = DsRoundedIcons.Agent,
                    onClick = onAskAgent,
                )
            }
            if (tasks.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Clock,
                    title = stringResource(R.string.local_automations_empty_title),
                    subtitle = stringResource(R.string.local_automations_empty_subtitle),
                )
            } else {
                DsSettingsGroup(count = tasks.size, containerColor = cardBg, itemKey = { tasks[it].id }) { index ->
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

        // Background permission controls remain reachable after the grants are in place.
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
                    showChevron = true,
                    onClick = { showPermissions = true }
                )
            }
        }

        // 4. Recent Execution History
        if (runs.isNotEmpty()) {
            SettingsSection(
                title = stringResource(R.string.local_automations_history_title),
                footer = stringResource(R.string.local_automations_history_subtitle),
                action = {
                    DsButton(
                        text = stringResource(R.string.local_automations_clear_history),
                        kind = DsButtonKind.TEXT,
                        onClick = { confirmClearHistory = true }
                    )
                }
            ) {
                SettingsContentCard(containerColor = cardBg) {
                    runs.take(20).forEachIndexed { index, run ->
                        if (index > 0) DsHairlineDivider()
                        LocalAutomationRunRow(run = run, onOpen = {
                            showSelectedRunDetails = run.status !in setOf(
                                AutomationRunStatus.FAILED, AutomationRunStatus.TIMEOUT,
                                AutomationRunStatus.BLOCKED, AutomationRunStatus.UNKNOWN,
                            )
                            selectedRunId = run.id
                        })
                    }
                }
            }
        }

    }

    if (showPermissions) {
        SettingsSheet(
            title = stringResource(R.string.local_automations_perms_title),
            onDismiss = { showPermissions = false }
        ) {
            for (idx in 0 until 4) {
                if (idx > 0) DsHairlineDivider()
                LocalAutomationPermissionRow(idx, permStatus, context)
            }
        }
    }

    selectedRunId?.let { id -> runs.firstOrNull { it.id == id } }?.let { run ->
        if (showSelectedRunDetails) {
            LocalAutomationRunDetail(run = run, onDismiss = { selectedRunId = null })
        } else {
            androidx.compose.runtime.key(run.id) {
                DsBottomNoticeCard(
                    title = run.taskName,
                    summary = "${runStatusLabel(run.status)} · ${runDetailsSubtitle(run)}",
                    onDismiss = { selectedRunId = null },
                    dismissLabel = stringResource(R.string.ds_bottom_notice_not_now),
                    logPreview = runFailureNoticePreview(run),
                    detailsLabel = stringResource(R.string.ds_bottom_notice_details),
                    onDetails = {
                        showSelectedRunDetails = true
                        selectedRunId = run.id
                    },
                )
            }
        }
    }

    val detailTask = detailTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
    if (detailTask != null && !showEditor && confirmDelete == null) {
        LocalAutomationTaskDetailSheet(
            task = detailTask,
            isRunning = runningTaskId == detailTask.id,
            onDismiss = { detailTaskId = null },
            onRunNow = {
                if (runningTaskId == detailTask.id || detailTask.manualPending) {
                    LocalAutomationScheduler.stop(context, detailTask.id)
                } else {
                    LocalAutomationScheduler.runNow(context, detailTask.id)
                }
            },
            onEdit = {
                openEditor(detailTask)
            },
            onReschedule = {
                openEditor(detailTask, reschedule = true)
            },
            onDelete = { confirmDelete = detailTask }
        )
    }

    editingTask?.takeIf { showEditor }?.let { taskToEdit ->
        LocalAutomationEditorDialog(
            initial = taskToEdit,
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
                if (detailTaskId == target.id) detailTaskId = null
                LocalAutomationScheduler.deleteTask(context, target.id)
                confirmDelete = null
            },
            onDismiss = { confirmDelete = null }
        )
    }

    if (confirmClearHistory) {
        DsConfirmDialog(
            title = stringResource(R.string.local_automations_history_title),
            message = stringResource(R.string.local_automations_clear_history),
            confirmLabel = stringResource(R.string.local_automations_clear_history),
            dismissLabel = stringResource(R.string.local_automations_cancel),
            destructive = true,
            onConfirm = {
                confirmClearHistory = false
                LocalAutomationScheduler.clearRuns(context)
            },
            onDismiss = { confirmClearHistory = false }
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
    val schedulePart = if (needsReschedule) stringResource(R.string.local_automations_summary_once_elapsed)
        else formatScheduleSummary(task)
    val statusPart = when {
        isRunning -> stringResource(R.string.local_automations_status_running)
        task.pausedByCircuitBreaker -> stringResource(R.string.local_automations_blocked)
        task.deferredUntilMs > 0L -> automationNextAttemptLabel(task)
        task.lastStatus != null -> runStatusLabel(task.lastStatus!!)
        else -> automationNextAttemptLabel(task)
    }
    val summaryLine = listOfNotNull(schedulePart, statusPart).joinToString(" · ")

    DsSettingsRow(
        title = task.name,
        subtitle = summaryLine,
        icon = DsRoundedIcons.Clock,
        trailing = {
            if (needsReschedule) {
                DsButton(
                    text = stringResource(R.string.local_automations_reschedule),
                    kind = DsButtonKind.TEXT,
                    enabled = !isRunning && !task.manualPending,
                    onClick = onReschedule
                )
            } else if (task.engine != AutomationEngine.INSPECTION || task.scheduleType != AutomationScheduleType.ONCE) {
                DsSwitch(checked = task.enabled, onCheckedChange = onToggle, enabled = !isRunning && !task.manualPending)
            }
        },
        onClick = onOpenDetail
    )
}

@Composable
private fun automationNextAttemptLabel(task: LocalAutomationTask): String? {
    val now = System.currentTimeMillis()
    val at = task.effectiveRunAtMs(now) ?: return null
    if (task.deferredUntilMs > 0L) {
        val retry = stringResource(R.string.local_automations_retry_at, formatShortTime(at))
        val reason = when (task.deferralReason) {
            AutomationDeferralReason.WIFI -> stringResource(R.string.local_automations_defer_wifi)
            AutomationDeferralReason.CHARGING -> stringResource(R.string.local_automations_defer_charging)
            AutomationDeferralReason.BACKGROUND_EXECUTION -> stringResource(R.string.local_automations_defer_background)
            null -> null
        }
        return listOfNotNull(retry, reason).joinToString(" · ")
    }
    return if (task.manualPending) null
        else stringResource(R.string.local_automations_next_run, formatShortTime(at))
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
    val pendingOrActive = isRunning || task.manualPending
    val nextAttemptLabel = automationNextAttemptLabel(task)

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
                subtitle = "${task.engine.displayName} · $scheduleText"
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
                if (isRunning) {
                    DsStatusPill(
                        label = stringResource(R.string.local_automations_status_running),
                        tone = DsStatusTone.SUCCESS,
                        lifecycleDot = true
                    )
                } else if (nextAttemptLabel != null) {
                    DsStatusPill(
                        label = nextAttemptLabel,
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

            DsSectionHeader(title = stringResource(R.string.local_automations_field_prompt))
            SelectionContainer {
                Text(
                    text = if (task.engine == AutomationEngine.INSPECTION)
                        stringResource(R.string.local_project_review_title) else task.prompt,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            if (task.workingDir.isNotBlank()) {
                DsSectionFooter(text = task.workingDir)
            }

            DsHairlineDivider()
            when {
                pendingOrActive -> DsButton(
                    text = stringResource(R.string.local_automations_stop),
                    kind = DsButtonKind.DANGER,
                    onClick = onRunNow,
                    modifier = Modifier.fillMaxWidth()
                )
                needsReschedule -> DsButton(
                    text = stringResource(R.string.local_automations_reschedule),
                    kind = DsButtonKind.PRIMARY,
                    onClick = onReschedule,
                    modifier = Modifier.fillMaxWidth()
                )
                else -> DsButton(
                    text = stringResource(R.string.local_automations_run_now),
                    kind = DsButtonKind.PRIMARY,
                    leadingIcon = DsRoundedIcons.Play,
                    onClick = onRunNow,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (task.engine != AutomationEngine.INSPECTION) {
                DsSettingsRow(
                    title = stringResource(R.string.local_automations_edit),
                    icon = DsRoundedIcons.Edit,
                    enabled = !pendingOrActive,
                    showChevron = true,
                    onClick = onEdit
                )
            }
            DsDangerRow(
                label = stringResource(R.string.local_automations_delete_confirm),
                icon = DsRoundedIcons.Delete,
                enabled = !pendingOrActive,
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun LocalAutomationRunRow(run: LocalAutomationRun, onOpen: () -> Unit) {
    DsSettingsRow(
        title = run.taskName,
        subtitle = runDetailsSubtitle(run),
        trailing = {
            DsStatusPill(label = runStatusLabel(run.status), tone = runStatusTone(run.status))
        },
        showChevron = true,
        onClick = onOpen
    )
}

@Composable
private fun LocalAutomationRunDetail(run: LocalAutomationRun, onDismiss: () -> Unit) {
    SettingsSheet(title = run.taskName, subtitle = runDetailsSubtitle(run), onDismiss = onDismiss) {
        DsStatusPill(label = runStatusLabel(run.status), tone = runStatusTone(run.status))
        SelectionContainer {
            Text(
                text = if (run.engine == AutomationEngine.INSPECTION) inspectionSummary(run)
                    else run.summary.ifBlank { "exit=${run.exitCode}" },
                style = AgclioDesign.typography.codeBlock,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

private fun runDetailsSubtitle(run: LocalAutomationRun): String =
    "${run.engine.displayName} · ${formatShortTime(run.startedAtMs)} · ${(run.durationMs / 1000L).coerceAtLeast(1L)}s"

@Composable
private fun runFailureNoticePreview(run: LocalAutomationRun): List<String> {
    if (run.engine == AutomationEngine.INSPECTION && run.summary.isNotBlank()) {
        val reason = inspectionSummary(run, includeScopedDetails = false).trim()
        if (reason.isNotEmpty()) {
            val preview = if (reason.length <= 180) reason
                else reason.take(179).dropLastWhile { it.isHighSurrogate() } + "…"
            return listOf(preview)
        }
    }
    return run.exitCode.takeIf { it >= 0 }?.let { listOf("exit=$it") }.orEmpty()
}

/** History is app-wide. Only expose relative paths to the original local scope. */
@Composable
private fun inspectionSummary(run: LocalAutomationRun, includeScopedDetails: Boolean = true): String {
    if (!includeScopedDetails) return run.summary.lineSequence().first()
    if ('\n' !in run.summary) return run.summary.ifBlank { runStatusLabel(run.status) }
    val context = LocalContext.current.applicationContext
    val tasks by LocalAutomationScheduler.tasks.collectAsStateWithLifecycle()
    val task = tasks.singleOrNull { it.id == run.taskId } ?: return run.summary.substringBefore('\n')
    val verified by produceState<String?>(null, task, run.id) {
        value = withContext(Dispatchers.IO) {
            run.id.takeIf { task.matchesInspection(captureInspectionDraftScope(context, task.workingDir, LOCAL_REVIEW)) }
        }
    }
    return if (verified == run.id) run.summary else run.summary.substringBefore('\n')
}

@Composable
private fun formatScheduleSummary(task: LocalAutomationTask): String = when (task.scheduleType) {
    AutomationScheduleType.INTERVAL -> stringResource(R.string.local_automations_summary_interval, task.intervalMinutes)
    AutomationScheduleType.DAILY -> stringResource(
        R.string.local_automations_summary_daily,
        "%02d:%02d".format(Locale.US, task.dailyHour, task.dailyMinute)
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
