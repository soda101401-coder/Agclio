package ai.antigem.ui.dsh

import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.ui.components.openAgentSignInBrowser
import androidx.compose.ui.platform.LocalContext
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.draw.clip
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.launch

/**
 * Projects pending DeepSeek Harness (`dsh web`) tool approval requests into shared
 * [ApprovalItem] rows rendered by [ai.antigem.ui.agents.AgentApprovalPanel].
 */
internal fun dshApprovalItems(
    pending: List<DshApprovalRequest>,
    backend: DshChatBackend,
): List<ApprovalItem> {
    val activePreset = backend.activePermissionPreset.value.lowercase()
    val canOfferAuto = activePreset != "auto" && activePreset != "danger-full-access"
    return pending.map { req ->
        val (icon, title) = dshApprovalTitle(req.toolName)
        val command = (req.rawPayload["command"] as? JsonPrimitive)?.contentOrNull
        val path = (req.rawPayload["path"] as? JsonPrimitive)?.contentOrNull
            ?: (req.rawPayload["filePath"] as? JsonPrimitive)?.contentOrNull
        val described = req.describe()
        val preview = when {
            !command.isNullOrBlank() -> "$ $command"
            described.isBlank() && req.rawPayload.isNotEmpty() -> req.rawPayload.toString().take(240)
            else -> null
        }
        val hasAutoPreset = backend.permissionPresets.value.any { it.id.equals("auto", ignoreCase = true) }
        val autoTargetPreset = if (hasAutoPreset) "auto" else "danger-full-access"
        val alwaysChoices = if (canOfferAuto) {
            listOf(
                ApprovalChoice(if (hasAutoPreset) "本次会话自动允许" else "本次会话完全访问") {
                    backend.approveAndEnableAutoPreset(req.eventId, req.sessionId, preset = autoTargetPreset)
                }
            )
        } else {
            emptyList()
        }
        ApprovalItem(
            key = req.eventId,
            agent = AgentKind.DSH,
            icon = icon,
            title = title,
            subtitle = described.takeIf { it.isNotBlank() },
            target = path?.takeIf { it.isNotBlank() },
            preview = preview,
            primary = ApprovalChoice("允许一次") {
                backend.respondApproval(req.eventId, allow = true)
            },
            always = alwaysChoices,
            denyPlaceholder = "告诉 DeepSeek 该怎么做（可选）",
            onDeny = { reason ->
                backend.respondApproval(
                    eventId = req.eventId,
                    allow = false,
                    reason = reason?.takeIf { it.isNotBlank() }
                )
            }
        )
    }
}

/**
 * Projects a `dsh web` `user-questions/request` waterfall prompt (including multi-question
 * batches and `intent.kind == "plan-review"` Markdown plans) into the shared
 * [ChoiceQuestionnaire] model rendered by [ai.antigem.ui.agents.AgentQuestionPanel].
 */
internal fun dshQuestionToQuestionnaire(request: DshUserQuestionRequest): ChoiceQuestionnaire {
    val structured = request.questions
    val hasPlanReview = structured.any { it.isPlanReview }
    val mappedQuestions = if (structured.isNotEmpty()) {
        structured.map { q ->
            val desc = buildList {
                q.header?.takeIf { it.isNotBlank() }?.let(::add)
                q.detail?.takeIf { it.isNotBlank() }?.let(::add)
            }.joinToString("\n\n").takeIf { it.isNotBlank() }
            ChoiceQuestion(
                id = q.id.ifBlank { request.callId.ifBlank { request.eventId } },
                prompt = q.question.ifBlank { "请选择或输入回复以继续当前任务。" },
                description = desc,
                isMultiSelect = q.multiSelect,
                options = q.options.map { opt ->
                    ChoiceOption(
                        id = opt.label,
                        label = opt.label,
                        description = opt.description
                    )
                },
                allowCustomAnswer = true,
            )
        }
    } else {
        listOf(
            ChoiceQuestion(
                id = request.callId.ifBlank { request.eventId },
                prompt = request.question.ifBlank { "请选择或输入回复以继续当前任务。" },
                isMultiSelect = false,
                options = request.options.map { opt -> ChoiceOption(id = opt, label = opt) },
                allowCustomAnswer = true,
            )
        )
    }
    return ChoiceQuestionnaire(
        title = if (hasPlanReview) "请审阅执行计划" else "DeepSeek 需要你的回复",
        questions = mappedQuestions,
        allowCustomNote = true,
        isBlocking = true,
    )
}

private fun dshApprovalTitle(toolName: String): Pair<ImageVector, String> {
    val lower = toolName.lowercase()
    return when {
        lower.contains("bash") || lower.contains("shell") || lower.contains("exec") || lower.contains("command") ->
            DsRoundedIcons.Terminal to "要执行命令吗？"
        lower.contains("edit") || lower.contains("patch") || lower.contains("replace") ->
            DsRoundedIcons.Edit to "要修改文件吗？"
        lower.contains("write") || lower.contains("create") ->
            DsRoundedIcons.Add to "要写入文件吗？"
        lower.contains("fetch") || lower.contains("http") || lower.contains("url") ->
            DsRoundedIcons.Globe to "要访问网络吗？"
        lower.contains("search") ->
            DsRoundedIcons.Search to "要执行搜索吗？"
        lower.contains("read") || lower.contains("list") || lower.contains("glob") || lower.contains("grep") ->
            DsRoundedIcons.FolderOpen to "要读取文件吗？"
        else ->
            DsRoundedIcons.Security to "允许 ${toolName.ifBlank { "工具" }}？"
    }
}

/**
 * DSH recommendation / action card strip rendered above the composer using the shared
 * [AgentRequestFrame] + [DsActionPair] V1 contract (neutral card, full wrapped text,
 * equal-width pill actions).
 */
@Composable
internal fun DshActionCardsPanel(
    cards: List<DshActionCard>,
    onAct: (cardId: String, verb: String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        cards.forEach { card ->
            var busyVerb by remember(card.cardId, card.phase) { mutableStateOf<String?>(null) }
            val isPluginRec = card.action == "enable_official_plugin"
            val primaryLabel = when {
                busyVerb == "enable" -> "正在启用…"
                isPluginRec -> "启用插件"
                else -> "执行"
            }
            AgentRequestFrame(
                title = card.title,
                subtitle = if (isPluginRec) "DSH · 插件推荐" else "DSH · 推荐操作",
                icon = if (isPluginRec) DsRoundedIcons.Extensions else DsRoundedIcons.Bolt,
                tone = DsStatusTone.NEUTRAL,
                actions = {
                    DsActionPair(
                        secondaryLabel = if (busyVerb == "dismiss") "处理中…" else "暂不需要",
                        primaryLabel = primaryLabel,
                        onSecondary = {
                            busyVerb = "dismiss"
                            onAct(card.cardId, "dismiss")
                        },
                        onPrimary = {
                            busyVerb = "enable"
                            onAct(card.cardId, "enable")
                        },
                        secondaryEnabled = busyVerb == null,
                        primaryEnabled = busyVerb == null,
                        primaryLoading = busyVerb == "enable"
                    )
                }
            ) {
                if (card.brief.isNotBlank()) {
                    Text(
                        text = card.brief,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * Compact DSH Goal status strip (`ui-goal`) docked above the composer when a
 * session has an active, paused, or blocked long-horizon goal.
 */
@Composable
internal fun DshGoalBar(
    goal: DshGoalState,
    onEdit: suspend (String) -> Result<DshGoalState?>,
    onPause: suspend () -> Result<DshGoalState?>,
    onResume: suspend () -> Result<DshGoalState?>,
    onClear: suspend () -> Result<Unit>,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val (phaseLabel, phaseTone) = when (goal.phase) {
        "paused" -> "已暂停" to DsStatusTone.WARNING
        "blocked" -> "已阻塞" to DsStatusTone.DANGER
        else -> "目标" to DsStatusTone.SUCCESS
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(AntiGemDesign.radii.md),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DsStatusPill(label = phaseLabel, tone = phaseTone)
                Text(
                    text = goal.objective,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable(enabled = !busy) { showEditDialog = true }
                )
                Icon(
                    imageVector = if (goal.phase == "paused") DsRoundedIcons.Play else DsRoundedIcons.Pause,
                    contentDescription = if (goal.phase == "paused") "恢复目标" else "暂停目标",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .size(18.dp)
                        .clickable(enabled = !busy) {
                            scope.launch {
                                busy = true
                                errorMsg = null
                                val res = if (goal.phase == "paused") onResume() else onPause()
                                res.onFailure { errorMsg = it.message ?: "操作失败" }
                                busy = false
                            }
                        }
                )
                Icon(
                    imageVector = DsRoundedIcons.Edit,
                    contentDescription = "编辑目标",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(17.dp)
                        .clickable(enabled = !busy) { showEditDialog = true }
                )
                Icon(
                    imageVector = DsRoundedIcons.Close,
                    contentDescription = "清除目标",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(17.dp)
                        .clickable(enabled = !busy) {
                            scope.launch {
                                busy = true
                                errorMsg = null
                                onClear().onFailure { errorMsg = it.message ?: "清除目标失败" }
                                busy = false
                            }
                        }
                )
            }
            errorMsg?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }

    if (showEditDialog) {
        var draft by remember(goal.id, goal.revision) { mutableStateOf(goal.objective) }
        DsConfirmDialog(
            title = "编辑当前目标",
            confirmLabel = "保存",
            dismissLabel = "取消",
            confirmEnabled = !busy && draft.isNotBlank(),
            onDismiss = { if (!busy) showEditDialog = false },
            onConfirm = {
                scope.launch {
                    busy = true
                    errorMsg = null
                    onEdit(draft.trim())
                        .onSuccess { showEditDialog = false }
                        .onFailure { errorMsg = it.message ?: "更新目标失败" }
                    busy = false
                }
            }
        ) {
            DsTextField(
                value = draft,
                onValueChange = { draft = it },
                label = "目标描述",
                singleLine = false,
                minLines = 3,
                maxLines = 6,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * Compact DSH live status strip above the composer (shown only when active):
 * - Background jobs (`ui-jobs`) with live streaming output & kill control
 * - Shared agent team task board (`ui-agent-team`) & teamwork toggle
 *
 * Secondary tools (`@引用会话`, `轨迹账本`) live inside the composer `+` menu.
 */
@Composable
internal fun DshSessionToolsStrip(
    backend: DshChatBackend,
    jobs: List<DshBackgroundJob>,
    teamState: DshAgentTeamState?,
    modifier: Modifier = Modifier
) {
    val teamTasks = teamState?.tasks.orEmpty()
    val hasLiveContent = jobs.isNotEmpty() || teamTasks.isNotEmpty() || teamState?.enabled == true
    if (!hasLiveContent) return

    var showJobsDialog by remember { mutableStateOf(false) }
    var showTeamDialog by remember { mutableStateOf(false) }

    val liveJobCount = remember(jobs) { jobs.count { it.isLive } }
    val teamDoneCount = remember(teamTasks) { teamTasks.count { it.status == "completed" } }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (jobs.isNotEmpty()) {
            DshDockChip(
                icon = DsRoundedIcons.Terminal,
                label = if (liveJobCount > 0) "后台任务 $liveJobCount 运行中" else "后台任务 (${jobs.size})",
                live = liveJobCount > 0,
                onClick = { showJobsDialog = true }
            )
        }
        if (teamTasks.isNotEmpty() || teamState?.enabled == true) {
            DshDockChip(
                icon = DsRoundedIcons.Branch,
                label = if (teamTasks.isNotEmpty()) "共享任务 $teamDoneCount/${teamTasks.size}" else "团队协作已开",
                live = teamTasks.any { it.status == "in_progress" },
                onClick = { showTeamDialog = true }
            )
        }
    }

    if (showJobsDialog) {
        DshJobsDialog(
            backend = backend,
            jobs = jobs,
            onDismiss = { showJobsDialog = false }
        )
    }
    if (showTeamDialog) {
        DshTeamBoardDialog(
            backend = backend,
            teamState = teamState ?: DshAgentTeamState(),
            onDismiss = { showTeamDialog = false }
        )
    }
}

/** Neutral V1 status pill chip: neutral tonal surface without colored borders; semantic color is confined to the live dot. */
@Composable
private fun DshDockChip(
    icon: ImageVector,
    label: String,
    live: Boolean,
    onClick: () -> Unit
) {
    val fg = MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (live) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(AppColors.success)
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DshJobsDialog(
    backend: DshChatBackend,
    jobs: List<DshBackgroundJob>,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedJobId by remember { mutableStateOf<String?>(jobs.firstOrNull { it.isLive }?.id ?: jobs.firstOrNull()?.id) }
    var outputText by remember(selectedJobId) { mutableStateOf("") }
    var streamError by remember(selectedJobId) { mutableStateOf<String?>(null) }
    var killingId by remember { mutableStateOf<String?>(null) }

    val selectedJob = jobs.firstOrNull { it.id == selectedJobId }

    LaunchedEffect(selectedJobId) {
        val jid = selectedJobId ?: return@LaunchedEffect
        val flow = backend.followJobOutput(jid) ?: return@LaunchedEffect
        val sb = StringBuilder()
        try {
            flow.collect { frame ->
                if (frame.droppedGap) sb.append("\n……较早的输出已截断……\n")
                if (frame.text.isNotEmpty()) {
                    sb.append(frame.text)
                    outputText = sb.toString().takeLast(24_000)
                }
            }
        } catch (e: Exception) {
            streamError = e.message
        }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AntiGemDesign.spacing.lg)
                .padding(bottom = AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = "后台任务与实时日志",
                detail = if (jobs.isEmpty()) "暂无任务" else "共 ${jobs.size} 个任务"
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                if (jobs.isEmpty()) {
                    Text(
                        text = "当前会话没有后台任务。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    jobs.forEach { job ->
                        val active = job.id == selectedJobId
                        Surface(
                            onClick = { selectedJobId = job.id },
                            shape = RoundedCornerShape(AntiGemDesign.radii.md),
                            color = if (active) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = job.label,
                                        style = AntiGemDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = buildString {
                                            append(job.kind)
                                            job.progress?.let { append(" · ").append(it) }
                                            job.exitCode?.let { append(" · exit ").append(it) }
                                        },
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                DsStatusPill(
                                    label = when (job.status) {
                                        "running" -> "运行中"
                                        "stopping" -> "停止中"
                                        "completed", "succeeded" -> "已完成"
                                        "failed" -> "失败"
                                        else -> job.status
                                    },
                                    tone = when (job.status) {
                                        "running" -> DsStatusTone.WARNING
                                        "completed", "succeeded" -> DsStatusTone.SUCCESS
                                        "failed" -> DsStatusTone.DANGER
                                        else -> DsStatusTone.NEUTRAL
                                    }
                                )
                            }
                        }
                    }

                    selectedJob?.let { job ->
                        Surface(
                            shape = RoundedCornerShape(AntiGemDesign.radii.md),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = outputText.ifBlank { job.summary ?: "等待输出…" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                        streamError?.let { err ->
                            Text(
                                text = "输出流中断：$err",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            if (selectedJob != null && selectedJob.isLive) {
                DsActionPair(
                    secondaryLabel = "关闭",
                    primaryLabel = if (killingId == selectedJob.id) "正在终止…" else "终止该任务",
                    onSecondary = onDismiss,
                    onPrimary = {
                        scope.launch {
                            killingId = selectedJob.id
                            backend.killJob(selectedJob.id)
                            killingId = null
                        }
                    },
                    destructive = true,
                    primaryEnabled = killingId == null,
                    primaryLoading = killingId == selectedJob.id
                )
            } else {
                DsButton(
                    text = "关闭",
                    onClick = onDismiss,
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DshTeamBoardDialog(
    backend: DshChatBackend,
    teamState: DshAgentTeamState,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var toggling by remember { mutableStateOf(false) }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AntiGemDesign.spacing.lg)
                .padding(bottom = AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = "团队共享任务板",
                detail = if (teamState.enabled) "协作模式已开启" else "协作模式已关闭"
            )

            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("启用团队协作模式", style = AntiGemDesign.typography.rowTitle)
                    DsSwitch(
                        checked = teamState.enabled,
                        enabled = !toggling,
                        onCheckedChange = { next ->
                            scope.launch {
                                toggling = true
                                backend.setAgentTeamEnabled(next)
                                toggling = false
                            }
                        }
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                if (teamState.tasks.isEmpty()) {
                    Text(
                        text = "当前还没有共享任务条目。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    teamState.tasks.forEach { task ->
                        Surface(
                            shape = RoundedCornerShape(AntiGemDesign.radii.md),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = task.subject,
                                        style = AntiGemDesign.typography.rowTitle,
                                        modifier = Modifier.weight(1f)
                                    )
                                    val blocked = task.status == "pending" && !task.ready
                                    DsStatusPill(
                                        label = when {
                                            blocked -> "等待依赖"
                                            task.status == "in_progress" -> "进行中"
                                            task.status == "completed" -> "已完成"
                                            else -> "待认领"
                                        },
                                        tone = when {
                                            blocked -> DsStatusTone.WARNING
                                            task.status == "in_progress" -> DsStatusTone.WARNING
                                            task.status == "completed" -> DsStatusTone.SUCCESS
                                            else -> DsStatusTone.NEUTRAL
                                        }
                                    )
                                }
                                task.owner?.let { owner ->
                                    Text(
                                        text = "负责人：$owner",
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (task.description.isNotBlank()) {
                                    Text(
                                        text = task.description,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            DsButton(
                text = "关闭",
                onClick = onDismiss,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DshSessionRefPickerDialog(
    backend: DshChatBackend,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var items by remember { mutableStateOf<List<DshSessionRefCandidate>>(emptyList()) }

    LaunchedEffect(query) {
        loading = true
        items = backend.sessionRefCandidates(query.trim()).getOrElse { emptyList() }
        loading = false
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AntiGemDesign.spacing.lg)
                .padding(bottom = AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = "引用历史会话",
                detail = "@session"
            )

            DsTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索历史会话标题…",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                if (loading && items.isEmpty()) {
                    Text(
                        text = "正在检索可引用会话…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (items.isEmpty()) {
                    Text(
                        text = "未找到匹配的 DSH 会话。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    items.forEach { item ->
                        Surface(
                            onClick = { onSelect(item.mention) },
                            shape = RoundedCornerShape(AntiGemDesign.radii.md),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Text(
                                    text = item.title,
                                    style = AntiGemDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.mention + (if (!item.sameWorkspace && !item.cwd.isNullOrBlank()) " · ${item.cwd}" else ""),
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            DsButton(
                text = "关闭",
                onClick = onDismiss,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * DSH account alert card rendered above the chat composer using the shared
 * [AgentRequestFrame] + [DsActionPair] V1 contract when the official account
 * runs out of quota, expires, or requires sign-in for the selected model.
 */
@Composable
internal fun DshAccountAlertBanner(
    alert: DshAccountAlert,
    topUpUrl: String?,
    onSignIn: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isQuota = alert.kind == DshAccountAlert.Kind.QUOTA_EXHAUSTED
    val title = when (alert.kind) {
        DshAccountAlert.Kind.QUOTA_EXHAUSTED -> "DeepSeek 账号余额不足"
        DshAccountAlert.Kind.SESSION_EXPIRED -> "DeepSeek 登录状态已过期"
        DshAccountAlert.Kind.SIGN_IN_REQUIRED -> "需要登录 DeepSeek 官方账号"
    }
    val primaryLabel = when {
        isQuota -> "前往充值"
        alert.kind == DshAccountAlert.Kind.SESSION_EXPIRED -> "重新登录"
        else -> "立即登录"
    }
    val tone = if (isQuota || alert.kind == DshAccountAlert.Kind.SESSION_EXPIRED) {
        DsStatusTone.DANGER
    } else {
        DsStatusTone.WARNING
    }

    AgentRequestFrame(
        title = title,
        subtitle = "DSH · 账户状态",
        icon = DsRoundedIcons.Warning,
        tone = tone,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        actions = {
            DsActionPair(
                secondaryLabel = "忽略",
                primaryLabel = primaryLabel,
                onSecondary = onDismiss,
                onPrimary = {
                    if (isQuota) {
                        val effectiveUrl = topUpUrl?.takeIf { it.isNotBlank() } ?: "https://platform.deepseek.com/top_up"
                        openAgentSignInBrowser(context, effectiveUrl)
                    } else {
                        onSignIn()
                    }
                    onDismiss()
                }
            )
        }
    ) {
        if (alert.message.isNotBlank()) {
            Text(
                text = alert.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
