package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import android.content.res.Resources

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.protocol.dsh.DshAccountAlert
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshApprovalRequest
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshUserQuestionRequest
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.agents.ApprovalChoice
import ai.antigem.ui.agents.ApprovalItem
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsConnectionNotice
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextLogPanel
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.dsAnimatedSelectionFill
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Projects pending DeepSeek Harness (`dsh web`) tool approval requests into shared
 * [ApprovalItem] rows rendered by [ai.antigem.ui.agents.AgentApprovalPanel].
 */
internal fun dshApprovalItems(
    res: Resources,
    pending: List<DshApprovalRequest>,
    activePermissionPreset: String,
    hasAutoPreset: Boolean,
    onApproveAndEnableAuto: (eventId: String, sessionId: String, preset: String) -> Unit,
    onRespond: (eventId: String, allow: Boolean, reason: String?) -> Unit,
): List<ApprovalItem> {
    val activePreset = activePermissionPreset.lowercase()
    val canOfferAuto = activePreset != "auto" && activePreset != "danger-full-access"
    return pending.map { req ->
        val (icon, title) = dshApprovalTitle(res, req.toolName)
        val command = (req.rawPayload["command"] as? JsonPrimitive)?.contentOrNull
        val path = (req.rawPayload["path"] as? JsonPrimitive)?.contentOrNull
            ?: (req.rawPayload["filePath"] as? JsonPrimitive)?.contentOrNull
        val described = req.describe()
        val preview = when {
            !command.isNullOrBlank() -> "$ $command"
            described.isBlank() && req.rawPayload.isNotEmpty() -> req.rawPayload.toString().take(240)
            else -> null
        }
        val autoTargetPreset = if (hasAutoPreset) "auto" else "danger-full-access"
        val alwaysChoices = if (canOfferAuto) {
            listOf(
                ApprovalChoice(if (hasAutoPreset) res.getString(R.string.agclio_chat_approval_session_auto_review) else res.getString(R.string.agclio_chat_approval_session_full_access)) {
                    onApproveAndEnableAuto(req.eventId, req.sessionId, autoTargetPreset)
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
            primary = ApprovalChoice(res.getString(R.string.agclio_chat_approval_allow_once)) {
                onRespond(req.eventId, true, null)
            },
            always = alwaysChoices,
            denyPlaceholder = res.getString(R.string.agclio_chat_approval_deny_hint, "DeepSeek"),
            onDeny = { reason ->
                onRespond(req.eventId, false, reason?.takeIf { it.isNotBlank() })
            }
        )
    }
}

/**
 * Projects a `dsh web` `user-questions/request` waterfall prompt (including multi-question
 * batches and `intent.kind == "plan-review"` Markdown plans) into the shared
 * [ChoiceQuestionnaire] model rendered by [ai.antigem.ui.agents.AgentQuestionPanel].
 */
internal fun dshQuestionToQuestionnaire(res: Resources, request: DshUserQuestionRequest): ChoiceQuestionnaire {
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
                prompt = q.question.ifBlank { res.getString(R.string.agclio_chat_dsh_reply_prompt) },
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
                prompt = request.question.ifBlank { res.getString(R.string.agclio_chat_dsh_reply_prompt) },
                isMultiSelect = false,
                options = request.options.map { opt -> ChoiceOption(id = opt, label = opt) },
                allowCustomAnswer = true,
            )
        )
    }
    return ChoiceQuestionnaire(
        title = if (hasPlanReview) res.getString(R.string.agclio_chat_dsh_plan_review) else res.getString(R.string.agclio_chat_dsh_reply_needed),
        questions = mappedQuestions,
        allowCustomNote = true,
        isBlocking = request.rawPayload["state"] != kotlinx.serialization.json.JsonPrimitive("continued"),
    )
}

private fun dshApprovalTitle(res: Resources, toolName: String): Pair<ImageVector, String> {
    val lower = toolName.lowercase()
    return when {
        lower.contains("bash") || lower.contains("shell") || lower.contains("exec") || lower.contains("command") ->
            DsRoundedIcons.Terminal to res.getString(R.string.agclio_chat_approval_run_command)
        lower.contains("edit") || lower.contains("patch") || lower.contains("replace") ->
            DsRoundedIcons.Edit to res.getString(R.string.agclio_chat_approval_edit_file)
        lower.contains("write") || lower.contains("create") ->
            DsRoundedIcons.Add to res.getString(R.string.agclio_chat_approval_write_file)
        lower.contains("fetch") || lower.contains("http") || lower.contains("url") ->
            DsRoundedIcons.Globe to res.getString(R.string.agclio_chat_approval_network)
        lower.contains("search") ->
            DsRoundedIcons.Search to res.getString(R.string.agclio_chat_approval_search)
        lower.contains("read") || lower.contains("list") || lower.contains("glob") || lower.contains("grep") ->
            DsRoundedIcons.FolderOpen to res.getString(R.string.agclio_chat_approval_read_file)
        else ->
            DsRoundedIcons.Security to res.getString(R.string.agclio_chat_approval_allow_target, toolName.ifBlank { res.getString(R.string.agclio_chat_approval_this_tool) })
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
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        cards.forEach { card ->
            var busyVerb by remember(card.cardId, card.phase) { mutableStateOf<String?>(null) }
            val isPluginRec = card.action == "enable_official_plugin"
            val primaryLabel = when {
                busyVerb == "enable" -> stringResource(R.string.agclio_dsh_chat_runtime_enabling)
                isPluginRec -> stringResource(R.string.agclio_dsh_chat_runtime_enable_plugin)
                else -> stringResource(R.string.agclio_dsh_chat_runtime_run)
            }
            AgentRequestFrame(
                title = card.title,
                subtitle = if (isPluginRec) stringResource(R.string.agclio_dsh_chat_runtime_rec_plugin) else stringResource(R.string.agclio_dsh_chat_runtime_rec_action),
                icon = if (isPluginRec) DsRoundedIcons.Extensions else DsRoundedIcons.Bolt,
                tone = DsStatusTone.NEUTRAL,
                actions = {
                    DsActionPair(
                        secondaryLabel = if (busyVerb == "dismiss") stringResource(R.string.agclio_dsh_chat_runtime_working) else stringResource(R.string.agclio_dsh_chat_runtime_dismiss_rec),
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
 * Compact DSH live status strip above the composer (shown only when active):
 * - Background jobs (`ui-jobs`) with live streaming output & kill control
 * - Shared agent team task board (`ui-agent-team`) & teamwork toggle
 *
 * Secondary tools (`@引用会话`, `轨迹账本`) live inside the composer `+` menu.
 */
@Composable
internal fun DshSessionToolsStrip(
    jobs: List<DshBackgroundJob>,
    teamState: DshAgentTeamState?,
    onFollowJobOutput: (String) -> kotlinx.coroutines.flow.Flow<ai.antigem.protocol.dsh.DshJobOutputFrame>?,
    onKillJob: suspend (String) -> Unit,
    onSetAgentTeamEnabled: suspend (Boolean) -> Unit,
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
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (jobs.isNotEmpty()) {
            DshDockChip(
                icon = DsRoundedIcons.Terminal,
                label = if (liveJobCount > 0) stringResource(R.string.agclio_dsh_chat_runtime_jobs_running, liveJobCount) else stringResource(R.string.agclio_dsh_chat_runtime_jobs_count, jobs.size),
                live = liveJobCount > 0,
                onClick = { showJobsDialog = true }
            )
        }
        if (teamTasks.isNotEmpty() || teamState?.enabled == true) {
            DshDockChip(
                icon = DsRoundedIcons.Branch,
                label = if (teamTasks.isNotEmpty()) stringResource(R.string.agclio_dsh_chat_runtime_shared_tasks, teamDoneCount, teamTasks.size) else stringResource(R.string.agclio_dsh_chat_runtime_team_on),
                live = teamTasks.any { it.status == "in_progress" },
                onClick = { showTeamDialog = true }
            )
        }
    }

    if (showJobsDialog) {
        DshJobsDialog(
            jobs = jobs,
            onFollowJobOutput = onFollowJobOutput,
            onKillJob = onKillJob,
            onDismiss = { showJobsDialog = false }
        )
    }
    if (showTeamDialog) {
        DshTeamBoardDialog(
            teamState = teamState ?: DshAgentTeamState(),
            onSetAgentTeamEnabled = onSetAgentTeamEnabled,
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
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = AgclioDesign.spacing.md,
                vertical = AgclioDesign.spacing.xs + AgclioDesign.spacing.xxs
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs + AgclioDesign.spacing.xxs)
        ) {
            if (live) {
                Box(
                    modifier = Modifier
                        .size(AgclioDesign.spacing.xs + AgclioDesign.spacing.xxs)
                        .clip(CircleShape)
                        .background(AppColors.success)
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(AgclioDesign.iconSizes.xs)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DshJobsDialog(
    jobs: List<DshBackgroundJob>,
    onFollowJobOutput: (String) -> kotlinx.coroutines.flow.Flow<ai.antigem.protocol.dsh.DshJobOutputFrame>?,
    onKillJob: suspend (String) -> Unit,
    onDismiss: () -> Unit
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var selectedJobId by remember { mutableStateOf<String?>(jobs.firstOrNull { it.isLive }?.id ?: jobs.firstOrNull()?.id) }
    var viewingJobId by remember { mutableStateOf<String?>(null) }
    val jobListState = rememberLazyListState()
    var outputText by remember(selectedJobId) { mutableStateOf("") }
    var streamError by remember(selectedJobId) { mutableStateOf<String?>(null) }
    var killingId by remember { mutableStateOf<String?>(null) }
    var confirmKillJob by remember { mutableStateOf<DshBackgroundJob?>(null) }

    fun showJobList() {
        viewingJobId = null
    }

    LaunchedEffect(jobs) {
        if (viewingJobId != null && jobs.none { it.id == viewingJobId }) showJobList()
        if (selectedJobId == null || jobs.none { it.id == selectedJobId }) {
            selectedJobId = jobs.firstOrNull { it.isLive }?.id ?: jobs.firstOrNull()?.id
        }
    }

    LaunchedEffect(selectedJobId) {
        val jid = selectedJobId ?: return@LaunchedEffect
        val flow = onFollowJobOutput(jid) ?: return@LaunchedEffect
        val maxChars = 24_000
        val truncatedNotice = resources.getString(R.string.agclio_dsh_chat_runtime_output_truncated)
        val lock = Any()
        val sb = StringBuilder(maxChars)
        var dirty = false
        val flusher = launch(Dispatchers.Default) {
            while (isActive) {
                delay(50L)
                val snapshot = synchronized(lock) {
                    if (!dirty) null else {
                        dirty = false
                        sb.toString()
                    }
                }
                if (snapshot != null) {
                    withContext(Dispatchers.Main.immediate) {
                        outputText = snapshot
                    }
                }
            }
        }
        try {
            withContext(Dispatchers.Default) {
                flow.collect { frame ->
                    if (!frame.droppedGap && frame.text.isEmpty()) return@collect
                    synchronized(lock) {
                        if (frame.droppedGap) sb.append(truncatedNotice)
                        if (frame.text.isNotEmpty()) sb.append(frame.text)
                        val overflow = sb.length - maxChars
                        if (overflow > 0) sb.delete(0, overflow)
                        dirty = true
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            streamError = e.message
        } finally {
            flusher.cancel()
            val finalSnapshot = synchronized(lock) {
                if (!dirty) null else {
                    dirty = false
                    sb.toString()
                }
            }
            if (finalSnapshot != null) {
                outputText = finalSnapshot
            }
        }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
    ) {
        BackHandler(enabled = viewingJobId != null, onBack = ::showJobList)
        val detailJob = jobs.firstOrNull { it.id == viewingJobId }
        val horizontalPadding = AgclioDesign.spacing.lg
        if (detailJob == null) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agclio_dsh_chat_runtime_jobs_title),
                detail = if (jobs.isEmpty()) stringResource(R.string.agclio_dsh_chat_runtime_jobs_empty)
                    else stringResource(R.string.agclio_dsh_chat_runtime_jobs_total, jobs.size),
                modifier = Modifier.padding(horizontal = horizontalPadding),
            )
        } else {
            DsSheetHeader(
                title = detailJob.label.ifBlank { detailJob.id },
                subtitle = stringResource(R.string.agclio_dsh_chat_runtime_jobs_title),
                modifier = Modifier.padding(horizontal = horizontalPadding),
                leading = {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Back,
                        contentDescription = stringResource(R.string.agent_approval_panel_back),
                        onClick = ::showJobList,
                    )
                },
            )
        }
        DsMorphingContent(
            targetState = viewingJobId,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to == null) -1 else 1 },
            label = "dsh_job_output",
        ) { visibleJobId ->
            if (visibleJobId == null) {
                if (jobs.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Terminal,
                        title = stringResource(R.string.agclio_dsh_chat_runtime_jobs_none_in_session),
                        kind = DsEmptyStateKind.INLINE,
                        modifier = Modifier.padding(horizontal = horizontalPadding, vertical = AgclioDesign.spacing.md),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().dsSheetHeightCap(0.74f),
                        state = jobListState,
                        contentPadding = PaddingValues(horizontal = horizontalPadding, vertical = AgclioDesign.spacing.md),
                    ) {
                        itemsIndexed(jobs, key = { _, job -> job.id }) { index, job ->
                            if (index > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            val active = job.id == selectedJobId
                            val rowBg by dsAnimatedSelectionFill(active)
                            val interaction = remember { MutableInteractionSource() }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(rowBg)
                                    .clickable(
                                        interactionSource = interaction,
                                        indication = LocalIndication.current,
                                        enabled = viewingJobId == null,
                                        role = Role.Button,
                                        onClick = {
                                            selectedJobId = job.id
                                            viewingJobId = job.id
                                        },
                                    )
                                    .semantics { selected = active }
                                    .heightIn(min = AgclioDesign.sizes.touchTarget)
                                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
                                ) {
                                    Text(
                                        text = job.label,
                                        style = AgclioDesign.typography.rowTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = buildString {
                                            append(job.kind)
                                            job.progress?.let { append(" · ").append(it) }
                                            job.exitCode?.let { append(" · exit ").append(it) }
                                        },
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                DsStatusPill(
                                    label = when (job.status) {
                                        "running" -> stringResource(R.string.agclio_dsh_chat_runtime_running)
                                        "stopping" -> stringResource(R.string.agclio_dsh_chat_runtime_stopping)
                                        "completed", "succeeded" -> stringResource(R.string.agclio_dsh_chat_runtime_completed)
                                        "failed" -> stringResource(R.string.agclio_dsh_chat_runtime_failed)
                                        else -> job.status
                                    },
                                    tone = when (job.status) {
                                        "running" -> DsStatusTone.WARNING
                                        "completed", "succeeded" -> DsStatusTone.SUCCESS
                                        "failed" -> DsStatusTone.DANGER
                                        else -> DsStatusTone.NEUTRAL
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                jobs.firstOrNull { it.id == visibleJobId }?.let { job ->
                    key(job.id) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = horizontalPadding)
                                .padding(bottom = AgclioDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            val waiting = stringResource(R.string.agclio_dsh_chat_runtime_output_wait)
                            val visibleText = if (job.id == selectedJobId) {
                                outputText.ifBlank { job.summary ?: waiting }
                            } else {
                                job.summary ?: waiting
                            }
                            DsTextLogPanel(text = visibleText)
                            if (job.id == selectedJobId) {
                                streamError?.let { error ->
                                    DsHintBanner(
                                        text = stringResource(R.string.agclio_dsh_chat_runtime_stream_lost, error),
                                        tone = DsStatusTone.DANGER,
                                    )
                                }
                            }
                            if (job.id == viewingJobId && job.isLive) {
                                DsButton(
                                    text = stringResource(
                                        if (killingId == job.id) R.string.agclio_dsh_chat_runtime_terminating
                                        else R.string.agclio_dsh_chat_runtime_terminate,
                                    ),
                                    onClick = { confirmKillJob = job },
                                    kind = DsButtonKind.DANGER,
                                    enabled = killingId == null,
                                    loading = killingId == job.id,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    confirmKillJob?.let { job ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_dsh_chat_runtime_terminate_title),
            message = stringResource(R.string.agclio_dsh_chat_runtime_terminate_confirm, job.label.ifBlank { job.id }),
            confirmLabel = stringResource(R.string.agclio_dsh_chat_runtime_terminate),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            confirmEnabled = killingId == null,
            onDismiss = { confirmKillJob = null },
            onConfirm = {
                confirmKillJob = null
                scope.launch {
                    killingId = job.id
                    onKillJob(job.id)
                    killingId = null
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DshTeamBoardDialog(
    teamState: DshAgentTeamState,
    onSetAgentTeamEnabled: suspend (Boolean) -> Unit,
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
                .dsSheetHeightCap(0.82f)
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agclio_dsh_chat_runtime_team_board),
                detail = if (teamState.enabled) stringResource(R.string.agclio_dsh_chat_runtime_team_enabled) else stringResource(R.string.agclio_dsh_chat_runtime_team_disabled)
            )

            DsGroupedCard {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_dsh_chat_runtime_team_enable),
                    trailing = {
                        DsSwitch(
                            checked = teamState.enabled,
                            enabled = !toggling,
                            onCheckedChange = { next ->
                                scope.launch {
                                    toggling = true
                                    onSetAgentTeamEnabled(next)
                                    toggling = false
                                }
                            }
                        )
                    }
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (teamState.tasks.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Branch,
                        title = stringResource(R.string.agclio_dsh_chat_runtime_team_empty),
                        kind = DsEmptyStateKind.INLINE
                    )
                } else {
                    DsGroupedCard {
                        teamState.tasks.forEachIndexed { index, task ->
                            if (index > 0) DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        horizontal = AgclioDesign.spacing.lg,
                                        vertical = AgclioDesign.spacing.md
                                    ),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                ) {
                                    Text(
                                        text = task.subject,
                                        style = AgclioDesign.typography.rowTitle,
                                        modifier = Modifier.weight(1f)
                                    )
                                    val blocked = task.status == "pending" && !task.ready
                                    DsStatusPill(
                                        label = when {
                                            blocked -> stringResource(R.string.agclio_dsh_chat_runtime_dependencies)
                                            task.status == "in_progress" -> stringResource(R.string.agclio_dsh_chat_runtime_in_progress)
                                            task.status == "completed" -> stringResource(R.string.agclio_dsh_chat_runtime_completed)
                                            else -> stringResource(R.string.agclio_dsh_chat_runtime_unclaimed)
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
                                        text = stringResource(R.string.agclio_dsh_chat_runtime_owner, owner),
                                        style = AgclioDesign.typography.rowSubtitle,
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
        }
    }
}

/**
 * DSH account alert notice rendered above the chat composer via [DsConnectionNotice]
 * when the official account runs out of quota, expires, or requires sign-in.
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
        DshAccountAlert.Kind.QUOTA_EXHAUSTED -> stringResource(R.string.agclio_dsh_chat_runtime_low_balance)
        DshAccountAlert.Kind.SESSION_EXPIRED -> stringResource(R.string.agclio_dsh_chat_runtime_expired)
        DshAccountAlert.Kind.SIGN_IN_REQUIRED -> stringResource(R.string.agclio_dsh_chat_runtime_need_signin)
    }
    val primaryLabel = when {
        isQuota -> stringResource(R.string.agclio_dsh_chat_runtime_top_up)
        alert.kind == DshAccountAlert.Kind.SESSION_EXPIRED -> stringResource(R.string.agclio_dsh_chat_runtime_sign_again)
        else -> stringResource(R.string.agclio_dsh_chat_runtime_sign_in)
    }

    DsConnectionNotice(
        title = title,
        detail = alert.message.takeIf { it.isNotBlank() },
        actionLabel = primaryLabel,
        onAction = {
            if (isQuota) {
                val effectiveUrl = topUpUrl?.takeIf { it.isNotBlank() } ?: "https://platform.deepseek.com/top_up"
                openAgentSignInBrowser(context, effectiveUrl)
            } else {
                onSignIn()
            }
            onDismiss()
        },
        detailActionLabel = stringResource(R.string.agclio_dsh_chat_runtime_ignore),
        onDetailAction = onDismiss,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
    )
}
