package ai.antigem.ui.dsh
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Box
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.settings.SettingsPageBody

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.TimeZone
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSegmentedContent

@Composable
internal fun DshSchedulePage(backend: DshChatBackend) {
    val connected by backend.connected.collectAsState()
    val schedules by backend.schedules.collectAsState()
    val currentConv by backend.currentConversation.collectAsState()
    val scope = rememberCoroutineScope()

    var loading by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var confirmCleanup by remember(backend, connected) { mutableStateOf(false) }
    val cleanupFailed = stringResource(R.string.dsh_schedule_cleanup_failed)
    val context = androidx.compose.ui.platform.LocalContext.current
    var confirmDelete by remember { mutableStateOf<DshScheduleEntry?>(null) }
    var expandedHistoryId by remember { mutableStateOf<String?>(null) }
    var historyMap by remember { mutableStateOf<Map<String, List<DshScheduleDelivery>>>(emptyMap()) }
    var historyLoadingId by remember { mutableStateOf<String?>(null) }

    fun reload() {
        if (!backend.connected.value) return
        scope.launch {
            loading = true
            backend.refreshSchedules()
                .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_schedule_read_failed)) to false }
            loading = false
        }
    }

    LaunchedEffect(connected) {
        if (connected) reload()
    }

    SettingsPageBody {
        if (!connected) {
            DshNotConnectedCard(
                backend = backend,
                subtitle = stringResource(R.string.agclio_dsh_schedule_connect_first),
                fullWidthButton = true
            )
            return@SettingsPageBody
        }

        DsButton(
            text = stringResource(R.string.agclio_dsh_schedule_new),
            leadingIcon = Icons.Outlined.Add,
            onClick = { showCreateDialog = true },
            modifier = Modifier.fillMaxWidth()
        )

        val endedCount = remember(schedules) { schedules.count { it.isEnded } }

        feedback?.let { (msg, ok) ->
            DsHintBanner(
                text = msg,
                icon = if (ok) DsRoundedIcons.Success else DsRoundedIcons.Warning,
                tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER,
                actionLabel = stringResource(R.string.agclio_dsh_schedule_close),
                onAction = { feedback = null }
            )
        }

        if (loading && schedules.isEmpty()) {
            DsLoadingRow(stringResource(R.string.agclio_dsh_schedule_loading))
        } else if (schedules.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Notifications,
                title = stringResource(R.string.agclio_dsh_schedule_empty),
                subtitle = stringResource(R.string.agclio_dsh_schedule_empty_detail),
                actionLabel = stringResource(R.string.agclio_dsh_schedule_new),
                onAction = { showCreateDialog = true }
            )
        } else {
            schedules.forEach { entry ->
                val isBusy = busyId == entry.id
                val statusLabel = when {
                    entry.executionActive -> stringResource(R.string.agclio_dsh_schedule_running)
                    entry.isActive -> stringResource(R.string.agclio_dsh_schedule_active)
                    entry.isPaused -> stringResource(R.string.agclio_dsh_schedule_paused)
                    else -> stringResource(R.string.agclio_dsh_schedule_ended)
                }
                val statusTone = when {
                    entry.executionActive || entry.isActive -> DsStatusTone.SUCCESS
                    entry.isPaused -> DsStatusTone.WARNING
                    else -> DsStatusTone.NEUTRAL
                }
                val isHistoryExpanded = expandedHistoryId == entry.id

                SettingsContentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = entry.title,
                                    style = AgclioDesign.typography.rowTitle,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                DsStatusPill(label = statusLabel, tone = statusTone)
                            }
                        }
                        if (!entry.isEnded) {
                            DsSwitch(
                                checked = entry.isActive,
                                enabled = !isBusy,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        busyId = entry.id
                                        backend.setScheduleActive(entry.id, enabled, entry.updatedAt)
                                            .onSuccess {
                                                feedback = context.getString(if (enabled) R.string.agclio_dsh_schedule_enabled_title else R.string.agclio_dsh_schedule_paused_title, entry.title) to true
                                            }
                                            .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_schedule_status_failed)) to false }
                                        busyId = null
                                    }
                                }
                            )
                        }
                    }

                    val targetDesc = if (entry.targetKind == "session" && !entry.targetSessionId.isNullOrBlank()) {
                        stringResource(R.string.agclio_dsh_schedule_session_target, entry.targetSessionId!!.take(8))
                    } else {
                        stringResource(R.string.agclio_dsh_schedule_new_chat)
                    }
                    Text(
                        text = listOfNotNull(
                            entry.summary.takeIf { it.isNotBlank() },
                            targetDesc,
                            entry.lastDeliveredAt?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.agclio_dsh_schedule_last_run, it) }
                        ).joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (entry.prompt.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = entry.prompt,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        var schedMenuOpen by remember(entry.id) { mutableStateOf(false) }
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = stringResource(R.string.agclio_dsh_schedule_more),
                                enabled = !isBusy,
                                onClick = { schedMenuOpen = true }
                            )
                            DsAnchoredPopup(
                                expanded = schedMenuOpen,
                                onDismissRequest = { schedMenuOpen = false },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_dsh_schedule_run_now)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Play, contentDescription = null) },
                                    enabled = !isBusy && !entry.executionActive,
                                    onClick = {
                                        schedMenuOpen = false
                                        scope.launch {
                                            busyId = entry.id
                                            backend.runScheduleNow(entry.id)
                                                .onSuccess { feedback = context.getString(R.string.agclio_dsh_schedule_triggered, entry.title) to true }
                                                .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_schedule_trigger_failed)) to false }
                                            busyId = null
                                        }
                                    }
                                )
                                DsActionItem(
                                    text = { Text(if (isHistoryExpanded) stringResource(R.string.agclio_dsh_schedule_hide_history) else stringResource(R.string.agclio_dsh_schedule_history)) },
                                    leadingIcon = { Icon(DsRoundedIcons.History, contentDescription = null) },
                                    onClick = {
                                        schedMenuOpen = false
                                        if (isHistoryExpanded) {
                                            expandedHistoryId = null
                                        } else {
                                            expandedHistoryId = entry.id
                                            scope.launch {
                                                historyLoadingId = entry.id
                                                backend.scheduleHistory(entry.id, limit = 10)
                                                    .onSuccess { list -> historyMap = historyMap + (entry.id to list) }
                                                    .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_schedule_history_failed)) to false }
                                                if (historyLoadingId == entry.id) historyLoadingId = null
                                            }
                                        }
                                    }
                                )
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text(stringResource(R.string.agclio_dsh_schedule_delete)) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                    destructive = true,
                                    enabled = !isBusy,
                                    onClick = {
                                        schedMenuOpen = false
                                        confirmDelete = entry
                                    }
                                )
                            }
                        }
                    }

                    DsExpandableContent(expanded = isHistoryExpanded) {
                        Spacer(Modifier.height(8.dp))
                        DsHairlineDivider()
                        Spacer(Modifier.height(8.dp))
                        val isHistoryLoading = historyLoadingId == entry.id
                        val rows = historyMap[entry.id].orEmpty()
                        val historyPhase = when {
                            isHistoryLoading -> 0
                            rows.isEmpty() -> 1
                            else -> 2
                        }
                        DsMorphingContent(
                            targetState = historyPhase,
                            modifier = Modifier.fillMaxWidth(),
                            label = "dsh_schedule_history"
                        ) { phase ->
                            when (phase) {
                                0 -> DsLoadingRow(stringResource(R.string.agclio_dsh_schedule_history_loading))
                                1 -> Text(
                                    text = stringResource(R.string.agclio_dsh_schedule_history_empty),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                else -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    rows.forEach { d ->
                                        Text(
                                            text = listOfNotNull(
                                                d.deliveredAt.takeIf { it.isNotBlank() } ?: d.scheduledAt.takeIf { it.isNotBlank() },
                                                d.targetSessionId.takeIf { it.isNotBlank() }?.let { stringResource(R.string.agclio_dsh_schedule_chat_id, it.take(8)) }
                                            ).joinToString(" · "),
                                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (endedCount > 0) {
            DsDangerRow(
                label = stringResource(R.string.dsh_schedule_cleanup_action),
                icon = DsRoundedIcons.Delete,
                enabled = busyId == null,
                onClick = { confirmCleanup = true }
            )
        }
    }

    if (showCreateDialog) {
        CreateDshScheduleDialog(
            currentSessionId = currentConv?.id,
            currentSessionTitle = currentConv?.title,
            onDismiss = { showCreateDialog = false },
            onCreate = { title, prompt, timing, targetSessionId ->
                showCreateDialog = false
                scope.launch {
                    busyId = "__create__"
                    backend.createSchedule(
                        title = title,
                        prompt = prompt,
                        timing = timing,
                        targetSessionId = targetSessionId
                    ).onSuccess {
                        feedback = context.getString(R.string.agclio_dsh_schedule_created, title) to true
                    }.onFailure {
                        feedback = (it.message ?: context.getString(R.string.agclio_dsh_schedule_create_failed)) to false
                    }
                    busyId = null
                }
            }
        )
    }

    if (confirmCleanup && connected) {
        DsConfirmDialog(
            title = stringResource(R.string.dsh_schedule_cleanup_title),
            message = stringResource(R.string.dsh_schedule_cleanup_message),
            confirmLabel = stringResource(R.string.dsh_schedule_cleanup_action),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            confirmEnabled = busyId == null,
            onConfirm = {
                confirmCleanup = false
                if (busyId != null || !backend.connected.value) return@DsConfirmDialog
                busyId = "__cleanup__"
                scope.launch {
                    try {
                        backend.deleteInactiveSchedules()
                            .onSuccess { count ->
                                feedback = context.getString(R.string.dsh_schedule_cleanup_result, count) to true
                            }
                            .onFailure { feedback = (it.message ?: cleanupFailed) to false }
                    } finally {
                        busyId = null
                    }
                }
            },
            onDismiss = { confirmCleanup = false }
        )
    }

    confirmDelete?.let { entry ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_schedule_delete),
            message = stringResource(R.string.agclio_dsh_schedule_delete_warning, entry.title),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmDelete = null
                scope.launch {
                    busyId = entry.id
                    backend.deleteSchedule(entry.id, entry.updatedAt)
                        .onSuccess { feedback = context.getString(R.string.agclio_dsh_schedule_deleted, entry.title) to true }
                        .onFailure { feedback = (it.message ?: context.getString(R.string.agclio_dsh_schedule_delete_failed)) to false }
                    busyId = null
                }
            },
            onDismiss = { confirmDelete = null }
        )
    }
}

@Composable
private fun CreateDshScheduleDialog(
    currentSessionId: String?,
    currentSessionTitle: String?,
    onDismiss: () -> Unit,
    onCreate: (title: String, prompt: String, timing: JsonObject, targetSessionId: String?) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("daily") }
    var dailyTime by remember { mutableStateOf("09:00") }
    var intervalMinutes by remember { mutableStateOf("60") }
    var afterMinutes by remember { mutableStateOf("10") }
    var cronExpr by remember { mutableStateOf("0 9 * * 1-5") }
    var useCurrentSession by remember { mutableStateOf(false) }

    val kinds = listOf(
            DsSegmentOption("daily", stringResource(R.string.agclio_dsh_schedule_daily)),
            DsSegmentOption("every", stringResource(R.string.agclio_dsh_schedule_interval)),
            DsSegmentOption("after", stringResource(R.string.agclio_dsh_schedule_once)),
            DsSegmentOption("cron", "Cron")
    )

    val tz = remember { TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" } }

    DsConfirmDialog(
        title = stringResource(R.string.agclio_dsh_schedule_new),
        confirmLabel = stringResource(R.string.agclio_dsh_schedule_create),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = prompt.isNotBlank(),
        onDismiss = onDismiss,
        onConfirm = {
            val trimmedPrompt = prompt.trim()
            val finalTitle = title.trim().ifBlank { trimmedPrompt.take(24) }
            val timing: JsonObject = when (kind) {
                "daily" -> buildJsonObject {
                    put("kind", JsonPrimitive("daily"))
                    put("daily", buildJsonObject {
                        put("time", JsonPrimitive(dailyTime.trim().ifBlank { "09:00" }))
                        put("timeZone", JsonPrimitive(tz))
                    })
                }
                "every" -> {
                    val mins = (intervalMinutes.toIntOrNull() ?: 60).coerceAtLeast(1)
                    buildJsonObject {
                        put("kind", JsonPrimitive("every"))
                        put("every_seconds", JsonPrimitive(mins * 60))
                    }
                }
                "after" -> {
                    val mins = (afterMinutes.toIntOrNull() ?: 10).coerceAtLeast(1)
                    buildJsonObject {
                        put("kind", JsonPrimitive("after"))
                        put("after_seconds", JsonPrimitive(mins * 60))
                    }
                }
                else -> buildJsonObject {
                    put("kind", JsonPrimitive("cron"))
                    put("cron", buildJsonObject {
                        put("expression", JsonPrimitive(cronExpr.trim().ifBlank { "0 9 * * 1-5" }))
                        put("timeZone", JsonPrimitive(tz))
                    })
                }
            }
            onCreate(
                finalTitle,
                trimmedPrompt,
                timing,
                if (useCurrentSession) currentSessionId else null
            )
        }
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
                DsTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = stringResource(R.string.agclio_dsh_schedule_name),
                    placeholder = stringResource(R.string.agclio_dsh_schedule_name_example),
                    singleLine = true
                )
                DsTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = stringResource(R.string.agclio_dsh_schedule_prompt),
                    placeholder = stringResource(R.string.agclio_dsh_schedule_prompt_example),
                    singleLine = false
                )
                DsAdaptiveSlidingSelector(
                    options = kinds,
                    selected = kind,
                    onSelect = { kind = it },
                    style = DsSlidingSelectorStyle.Surface,
                    modifier = Modifier.fillMaxWidth()
                )
                DsSegmentedContent(
                    selected = kind,
                    indexOf = { k -> kinds.indexOfFirst { it.value == k } },
                    modifier = Modifier.fillMaxWidth(),
                    label = "dsh_schedule_kind"
                ) { selectedKind ->
                    when (selectedKind) {
                        "daily" -> DsTextField(
                            value = dailyTime,
                            onValueChange = { dailyTime = it },
                            label = stringResource(R.string.agclio_dsh_schedule_time),
                            placeholder = "09:00",
                            singleLine = true
                        )
                        "every" -> DsTextField(
                            value = intervalMinutes,
                            onValueChange = { intervalMinutes = it.filter(Char::isDigit) },
                            label = stringResource(R.string.agclio_dsh_schedule_minutes),
                            placeholder = "60",
                            singleLine = true
                        )
                        "after" -> DsTextField(
                            value = afterMinutes,
                            onValueChange = { afterMinutes = it.filter(Char::isDigit) },
                            label = stringResource(R.string.agclio_dsh_schedule_after_minutes),
                            placeholder = "10",
                            singleLine = true
                        )
                        "cron" -> DsTextField(
                            value = cronExpr,
                            onValueChange = { cronExpr = it },
                            label = stringResource(R.string.agclio_dsh_schedule_cron_format),
                            placeholder = "0 9 * * 1-5",
                            singleLine = true
                        )
                    }
                }
                if (!currentSessionId.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.agclio_dsh_schedule_current_chat), style = AgclioDesign.typography.rowTitle)
                            Text(
                                text = currentSessionTitle?.takeIf { it.isNotBlank() } ?: currentSessionId.take(8),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        DsSwitch(
                            checked = useCurrentSession,
                            onCheckedChange = { useCurrentSession = it }
                        )
                    }
                }
        }
    }
}
