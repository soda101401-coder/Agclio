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
import ai.antigem.ui.designsystem.DsSlidingSelector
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
                .onFailure { feedback = (it.message ?: "读取定时任务失败") to false }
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
                subtitle = "定时任务需要连接到本地或远程 DSH 引擎后才能查看与管理。",
                fullWidthButton = true
            )
            return@SettingsPageBody
        }

        DsButton(
            text = "新建定时任务",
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
                actionLabel = "关闭",
                onAction = { feedback = null }
            )
        }

        if (loading && schedules.isEmpty()) {
            DsLoadingRow("正在读取 DSH 定时任务…")
        } else if (schedules.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Notifications,
                title = "暂无定时任务",
                subtitle = "可配置每天、周期、延迟单次或 Cron 定时触发提示词，自动向指定或新建会话投递执行结果。",
                actionLabel = "新建定时任务",
                onAction = { showCreateDialog = true }
            )
        } else {
            schedules.forEach { entry ->
                val isBusy = busyId == entry.id
                val statusLabel = when {
                    entry.executionActive -> "执行中"
                    entry.isActive -> "已启用"
                    entry.isPaused -> "已暂停"
                    else -> "已结束"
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
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                DsStatusPill(label = statusLabel, tone = statusTone)
                            }
                            val targetDesc = if (entry.targetKind == "session" && !entry.targetSessionId.isNullOrBlank()) {
                                "投递到会话 ${entry.targetSessionId!!.take(8)}"
                            } else {
                                "投递到新会话"
                            }
                            Text(
                                text = listOfNotNull(
                                    entry.summary.takeIf { it.isNotBlank() },
                                    targetDesc,
                                    entry.lastDeliveredAt?.takeIf { it.isNotBlank() }?.let { "上次执行：$it" }
                                ).joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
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
                                                feedback = (if (enabled) "已启用「${entry.title}」" else "已暂停「${entry.title}」") to true
                                            }
                                            .onFailure { feedback = (it.message ?: "更新状态失败") to false }
                                        busyId = null
                                    }
                                }
                            )
                        }
                    }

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
                                label = "更多操作",
                                enabled = !isBusy,
                                onClick = { schedMenuOpen = true }
                            )
                            DsAnchoredPopup(
                                expanded = schedMenuOpen,
                                onDismissRequest = { schedMenuOpen = false },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text("立即执行") },
                                    leadingIcon = { Icon(DsRoundedIcons.Play, contentDescription = null) },
                                    enabled = !isBusy && !entry.executionActive,
                                    onClick = {
                                        schedMenuOpen = false
                                        scope.launch {
                                            busyId = entry.id
                                            backend.runScheduleNow(entry.id)
                                                .onSuccess { feedback = "已触发「${entry.title}」立即执行" to true }
                                                .onFailure { feedback = (it.message ?: "触发执行失败") to false }
                                            busyId = null
                                        }
                                    }
                                )
                                DsActionItem(
                                    text = { Text(if (isHistoryExpanded) "收起记录" else "投递记录") },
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
                                                    .onFailure { feedback = (it.message ?: "读取投递记录失败") to false }
                                                if (historyLoadingId == entry.id) historyLoadingId = null
                                            }
                                        }
                                    }
                                )
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text("删除定时任务") },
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
                                0 -> DsLoadingRow("正在读取投递记录…")
                                1 -> Text(
                                    text = "暂无投递记录",
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                else -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    rows.forEach { d ->
                                        Text(
                                            text = listOfNotNull(
                                                d.deliveredAt.takeIf { it.isNotBlank() } ?: d.scheduledAt.takeIf { it.isNotBlank() },
                                                d.targetSessionId.takeIf { it.isNotBlank() }?.let { "会话 ${it.take(8)}" }
                                            ).joinToString(" · "),
                                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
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
                detail = "需确认",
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
                        feedback = "已创建定时任务「$title」" to true
                    }.onFailure {
                        feedback = (it.message ?: "创建定时任务失败") to false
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
            title = "删除定时任务",
            message = "确定要删除定时任务「${entry.title}」吗？删除后将不再触发。",
            confirmLabel = "删除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                confirmDelete = null
                scope.launch {
                    busyId = entry.id
                    backend.deleteSchedule(entry.id, entry.updatedAt)
                        .onSuccess { feedback = "已删除「${entry.title}」" to true }
                        .onFailure { feedback = (it.message ?: "删除失败") to false }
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

    val kinds = remember {
        listOf(
            DsSegmentOption("daily", "每天"),
            DsSegmentOption("every", "周期"),
            DsSegmentOption("after", "单次"),
            DsSegmentOption("cron", "Cron")
        )
    }

    val tz = remember { TimeZone.getDefault().id.ifBlank { "Asia/Shanghai" } }

    DsConfirmDialog(
        title = "新建定时任务",
        confirmLabel = "创建",
        dismissLabel = "取消",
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
                    label = "任务名称（可选）",
                    placeholder = "例如：每日热点简报",
                    singleLine = true
                )
                DsTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = "执行提示词",
                    placeholder = "输入定时触发时发送给 DeepSeek 的指令…",
                    singleLine = false
                )
                DsSlidingSelector(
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
                            label = "每天执行时间 (HH:mm)",
                            placeholder = "09:00",
                            singleLine = true
                        )
                        "every" -> DsTextField(
                            value = intervalMinutes,
                            onValueChange = { intervalMinutes = it.filter(Char::isDigit) },
                            label = "间隔分钟数",
                            placeholder = "60",
                            singleLine = true
                        )
                        "after" -> DsTextField(
                            value = afterMinutes,
                            onValueChange = { afterMinutes = it.filter(Char::isDigit) },
                            label = "多少分钟后执行（单次）",
                            placeholder = "10",
                            singleLine = true
                        )
                        "cron" -> DsTextField(
                            value = cronExpr,
                            onValueChange = { cronExpr = it },
                            label = "Cron 表达式（5 段）",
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
                            Text("投递到当前会话", style = AgclioDesign.typography.rowTitle)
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
