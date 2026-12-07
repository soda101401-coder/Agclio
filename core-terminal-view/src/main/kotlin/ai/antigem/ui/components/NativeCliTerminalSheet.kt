package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.local.LocalPtySession
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.data.local.AgyStatuslineLease
import ai.antigem.data.local.AgyNativeFeedbackLease
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private enum class HandoffStage {
    CONFIRM_ACTIVE_TURN,
    CONFIRM_AGY_FEEDBACK,
    RUNNING_TERMINAL
}

/**
 * Full-screen dialog that hosts an agent's official native CLI / TUI
 * inside the app's existing [LocalTerminalContent] PTY renderer, with
 * active-turn handoff safety and return-to-chat refresh semantics.
 */
@Composable
fun NativeCliTerminalDialog(
    agent: AgentKind,
    conversationId: String?,
    workingDir: String?,
    isFrontendTurnActive: Boolean,
    onStopFrontendTurn: () -> Unit,
    onDismissAndRefresh: () -> Unit,
    binaryOverride: String? = null,
    verifySameSessionHandoff: (suspend (String) -> Result<Unit>)? = null,
    sessionRuntimeId: String? = null,
) = ai.antigem.theme.DarkWorkspaceTheme {
    val context = LocalContext.current
    val capability = remember(agent) { NativeCliTuiLauncher.capabilityFor(agent) }
    val canResumeSameSession = remember(conversationId, capability) {
        capability.supportsSameSessionResume && NativeCliTuiLauncher.isResumableSessionId(conversationId)
    }

    var stage by remember(agent, conversationId) {
        mutableStateOf(
            if (isFrontendTurnActive && capability.supportsSameSessionResume) {
                HandoffStage.CONFIRM_ACTIVE_TURN
            } else if (agent == AgentKind.AGY) {
                HandoffStage.CONFIRM_AGY_FEEDBACK
            } else {
                HandoffStage.RUNNING_TERMINAL
            }
        )
    }
    var observeAgyStatusline by remember(agent, conversationId) { mutableStateOf(false) }
    var attachSameSession by remember(agent, conversationId) {
        mutableStateOf(canResumeSameSession)
    }
    var launchAttempt by remember { mutableIntStateOf(0) }
    var ptySession by remember { mutableStateOf<LocalPtySession?>(null) }
    var launchFailed by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    var launchError by remember { mutableStateOf<String?>(null) }
    val latestTurnActive by rememberUpdatedState(isFrontendTurnActive)
    val scope = rememberCoroutineScope()

    var cleanupError by remember { mutableStateOf<String?>(null) }
    val cleanupAndDismiss: () -> Unit = {
        if (!dismissed) {
            val closing = ptySession
            val sameSession = attachSameSession && canResumeSameSession
            if (stage == HandoffStage.RUNNING_TERMINAL && closing == null && !launchFailed) {
                // Do not return while launch/ownership transfer is still in flight.
                cleanupError = "终端正在启动，请等待启动结果后返回。"
            } else {
                dismissed = true
                cleanupError = null
                scope.launch {
                    closing?.close()
                    if (closing != null) {
                        val exited = withTimeoutOrNull(8_000) { closing.isExited.first { it } } == true
                        if (sameSession && (!exited || !closing.dedicatedExitConfirmed())) {
                            cleanupError = "原生终端退出尚未获得进程监管确认，请稍后重试返回。"
                            dismissed = false
                            return@launch
                        }
                    }
                    ptySession = null
                    onDismissAndRefresh()
                }
            }
        }
    }

    LaunchedEffect(stage, attachSameSession, launchAttempt) {
        if (stage != HandoffStage.RUNNING_TERMINAL) return@LaunchedEffect
        ptySession?.close()
        ptySession = null
        launchFailed = false
        launchError = null
        if (attachSameSession && canResumeSameSession && latestTurnActive) {
            val stopped = withTimeoutOrNull(15_000) { snapshotFlow { latestTurnActive }.first { !it } }
            if (stopped == null) {
                launchError = "当前任务尚未确认停止，请停止后重试，或打开独立终端。"
                launchFailed = true
                return@LaunchedEffect
            }
        }

        val targetSessionId = if (attachSameSession && canResumeSameSession) conversationId else null
        val targetRuntimeId = sessionRuntimeId.takeIf { targetSessionId != null }
        val expectedCodexBindingId = if (targetSessionId != null &&
            agent == AgentKind.CODEX && ai.antigem.data.local.RustCodexRuntime.managesLocal(context)) {
            try {
                ai.antigem.data.local.RustCodexRuntime.withExistingBinding(context, targetRuntimeId) { it.bindingId }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                launchError = "Codex 服务实例已失效，请返回聊天重新连接后重试。"
                launchFailed = true
                return@LaunchedEffect
            }
        } else null
        val expectedOpenCodeGeneration = if (targetSessionId != null && agent == AgentKind.OPENCODE &&
            ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(context)) {
            val connection = ai.antigem.data.local.RustOpenCodeRuntime.activeConnection(context, targetRuntimeId)
            if (connection == null) {
                launchError = "OpenCode 服务实例已失效，请返回聊天重新连接后重试。"
                launchFailed = true
                return@LaunchedEffect
            }
            connection.generation
        } else null
        if (targetSessionId != null && verifySameSessionHandoff != null) {
            val result = verifySameSessionHandoff(targetSessionId)
            if (result.isFailure) {
                launchError = result.exceptionOrNull()?.message ?: "无法确认原生会话已停止。"
                launchFailed = true
                return@LaunchedEffect
            }
        }
        val created = NativeCliTuiLauncher.openSession(
            context = context,
            agent = agent,
            sessionId = targetSessionId,
            workingDir = workingDir,
            binaryOverride = binaryOverride,
            expectedCodexBindingId = expectedCodexBindingId,
            sessionRuntimeId = targetRuntimeId,
            expectedOpenCodeGeneration = expectedOpenCodeGeneration,
            observeAgyStatusline = observeAgyStatusline,
        )
        if (created != null) {
            if (dismissed) created.close() else ptySession = created
        } else {
            launchFailed = true
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            ptySession?.close()
            ptySession = null
        }
    }

    if (stage == HandoffStage.CONFIRM_ACTIVE_TURN) {
        DsConfirmDialog(
            title = "切换到 ${capability.displayName}",
            message = "当前统一聊天前端有正在运行的任务，切换到原生 CLI 终端接管同一会话前建议先停止当前轮次，避免并发冲突。\n\n${capability.handoffNote}",
            confirmLabel = "停止并进入",
            dismissLabel = "取消",
            onConfirm = {
                onStopFrontendTurn()
                attachSameSession = canResumeSameSession
                stage = if (agent == AgentKind.AGY) HandoffStage.CONFIRM_AGY_FEEDBACK else HandoffStage.RUNNING_TERMINAL
            },
            onDismiss = cleanupAndDismiss
        ) {
            DsButton(
                text = "仅以独立终端打开",
                onClick = {
                    attachSameSession = false
                    stage = if (agent == AgentKind.AGY) HandoffStage.CONFIRM_AGY_FEEDBACK else HandoffStage.RUNNING_TERMINAL
                },
                kind = DsButtonKind.OUTLINE,
                modifier = Modifier.fillMaxWidth()
            )
        }
        return@DarkWorkspaceTheme
    }

    if (stage == HandoffStage.CONFIRM_AGY_FEEDBACK) {
        DsConfirmDialog(
            title = "AGY 原生状态反馈",
            message = "独立 AGY 终端，不接管当前聊天。可通过 /resume 选择原生历史，但请勿打开仍由其他客户端控制的会话。仅本次可选接收 Statusline，转发原有启用的状态栏命令，不修改全局配置；禁用或不支持时仍普通打开。",
            confirmLabel = "启用并打开",
            dismissLabel = "取消",
            onConfirm = { observeAgyStatusline = true; stage = HandoffStage.RUNNING_TERMINAL },
            onDismiss = cleanupAndDismiss
        ) {
            DsButton(text = "普通打开", kind = DsButtonKind.OUTLINE, modifier = Modifier.fillMaxWidth(),
                onClick = { observeAgyStatusline = false; stage = HandoffStage.RUNNING_TERMINAL })
        }
        return@DarkWorkspaceTheme
    }

    // ui-native: full-screen native CLI terminal modal window
    Dialog(
        onDismissRequest = cleanupAndDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val activePty = ptySession
        val isExited = if (activePty != null) {
            activePty.isExited.collectAsState().value
        } else {
            false
        }
        val exitCode = activePty?.exitCode?.collectAsState()?.value
        val feedbackLease = activePty?.nativeFeedback
        var nativeSnapshot by remember(feedbackLease) {
            mutableStateOf<ai.antigem.data.local.AgyStatuslineLease.Snapshot?>(null)
        }
        var fresh by remember(feedbackLease) { mutableStateOf(false) }
        var nativeHooks by remember(feedbackLease) { mutableStateOf<List<AgyNativeFeedbackLease.HookEvent>>(emptyList()) }
        var nativeDetails by remember(feedbackLease) { mutableStateOf(false) }
        var nativeIdentitySince by remember(feedbackLease) { mutableStateOf(Long.MAX_VALUE) }
        LaunchedEffect(feedbackLease, isExited) {
            if (feedbackLease != null && !isExited) {
                while (true) {
                    feedbackLease.read()?.let { incoming ->
                        val old = nativeSnapshot
                        val sameIdentity = old?.nativeSessionId == incoming.nativeSessionId &&
                            old?.text("email") == incoming.text("email")
                        if (!sameIdentity) {
                            nativeHooks = emptyList()
                            nativeIdentitySince = incoming.observedAtMs
                        }
                        nativeSnapshot = incoming
                    }
                    fresh = nativeSnapshot?.isFresh() == true
                    val snapshot = nativeSnapshot
                    if (snapshot != null && snapshot.text("email") != null) {
                        // Root observations only; TUI subagent summaries have no stable IDs.
                        // Keep hooks separate from the ACP conversation registry.
                        nativeHooks = feedbackLease.readHooks().filter {
                            it.nativeSessionId == snapshot.nativeSessionId &&
                                it.observedAtMs >= nativeIdentitySince &&
                                (it.fields.opt("rootConversationId") as? String)?.let { root ->
                                    root == snapshot.nativeSessionId
                                } != false
                        }.takeLast(12)
                    } else nativeHooks = emptyList()
                    kotlinx.coroutines.delay(1_000)
                }
            } else {
                fresh = false
                nativeSnapshot = null
                nativeHooks = emptyList()
                nativeIdentitySince = Long.MAX_VALUE
            }
        }
        val statusText = when {
            dismissed -> "正在确认终端退出"
            launchFailed -> "启动失败"
            isExited && exitCode == 0 -> "正常退出"
            isExited && exitCode != null -> "退出码：$exitCode"
            isExited -> "已结束"
            activePty == null -> "启动中"
            else -> "运行中"
        }
        val isSameSessionMode = attachSameSession && canResumeSameSession
        val badgeText = if (agent == AgentKind.AGY) "独立原生终端" else if (isSameSessionMode) "同一会话衔接" else "共享工作区"
        val displayDir = workingDir?.trim()?.takeIf { it.isNotEmpty() } ?: "默认工作区"

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(AppColors.terminalBg)
        ) {
            Surface(
                color = AppColors.editorBg,
                shadowElevation = 0.dp,
                tonalElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (agent == AgentKind.AGY && observeAgyStatusline && activePty != null && !isExited) {
                        val snapshot = nativeSnapshot
                        val model = snapshot?.objectValue("model")
                        val run = snapshot?.toNativeRunSnapshot(fresh)
                        val summary = if (snapshot == null) {
                            if (feedbackLease == null) "原生反馈未启用（环境、CLI 或原状态栏配置限制）" else "等待官方 Statusline"
                        } else listOfNotNull(
                            run?.effectiveLabel,
                            model?.optString("display_name")?.takeIf { it.isNotBlank() },
                            model?.optString("effort")?.takeIf { it.isNotBlank() },
                            run?.activeSubagentCount?.takeIf { run?.activeSubagentCountKnown == true }?.let { "子 Agent $it" },
                            run?.backgroundTaskCount?.let { "后台任务 $it" },
                            run?.pendingInputCount?.let { "排队 $it" },
                            "会话 ${snapshot.nativeSessionId.take(8)}"
                        ).joinToString(" · ")
                        Text(summary, color = AppColors.editorText, fontSize = 11.sp,
                            maxLines = 3, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable(enabled = snapshot != null) { nativeDetails = !nativeDetails })
                        if (nativeDetails && snapshot != null) {
                            Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                                Text(if (fresh) "官方原生反馈" else "历史快照（非实时）",
                                    color = AppColors.editorText, fontSize = 12.sp)
                                for (line in snapshot.detailLines()) {
                                    Text(line, color = AppColors.editorText, fontSize = 11.sp)
                                }
                                nativeHooks.forEach { hook ->
                                    val details = listOfNotNull(hook.event, hook.stepIdx?.let { "step $it" },
                                        hook.fields.optJSONObject("toolCall")?.optString("name")?.takeIf { it.isNotBlank() },
                                        hook.fullyIdle?.let { if (it) "全部空闲" else "后台未空闲" },
                                        hook.taskAction?.let { "任务操作：$it" }, hook.taskId,
                                        hook.mcpServer?.let { server -> hook.mcpTool?.let { tool -> "$server/$tool" } },
                                        hook.terminationReason, hook.error).joinToString(" · ")
                                    Text("Hook 观测：$details", color = AppColors.editorText, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        launchFailed || (isExited && exitCode != null && exitCode != 0) -> AppColors.danger
                                        isExited || activePty == null -> AppColors.editorText.copy(alpha = 0.45f)
                                        else -> AppColors.success
                                    }
                                )
                        )

                        Icon(
                            imageVector = DsRoundedIcons.Terminal,
                            contentDescription = null,
                            tint = AppColors.editorText.copy(alpha = 0.85f),
                            modifier = Modifier.size(16.dp)
                        )

                        Text(
                            text = capability.displayName,
                            modifier = Modifier.weight(1f),
                            color = AppColors.editorText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        DsButton(
                            text = "返回聊天",
                            onClick = cleanupAndDismiss,
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Back
                        )
                    }

                    DsStatusPill(
                        label = badgeText,
                        tone = if (isSameSessionMode) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                    )
                    Text(
                        text = "$statusText · $displayDir",
                        color = AppColors.editorText.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            DsHairlineDivider()
            cleanupError?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(AppColors.terminalBg)
            ) {
                when {
                    activePty != null -> {
                        LocalTerminalContent(
                            onClose = cleanupAndDismiss,
                            customSession = activePty,
                            showFloatingPill = false,
                            backgroundColor = AppColors.terminalBg,
                            showSessionHeader = false,
                            focusScreenMode = null,
                            showKeyboardOnOpen = true
                        )
                    }

                    launchFailed -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            DsHintBanner(
                                text = "无法启动 ${capability.displayName} 终端会话\n${launchError ?: capability.handoffNote}",
                                tone = DsStatusTone.DANGER
                            )
                            Spacer(Modifier.height(12.dp))
                            DsActionGroup(actions = buildList {
                                add(DsAction("返回聊天", cleanupAndDismiss, DsButtonKind.TEXT))
                                if (attachSameSession && canResumeSameSession) {
                                    add(DsAction("独立终端", { attachSameSession = false }))
                                }
                                add(DsAction("重试启动", { launchAttempt++ }, DsButtonKind.PRIMARY,
                                    leadingIcon = DsRoundedIcons.Refresh))
                            })
                        }
                    }

                    else -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            DsLoadingRow(label = "正在启动 ${capability.displayName}…")
                        }
                    }
                }
            }
        }
    }
}

/** TUI snapshots are independent of ACP and never synthesize task outcomes. */
private fun AgyStatuslineLease.Snapshot.toNativeRunSnapshot(fresh: Boolean): AgentRunSnapshot {
    val state = text("agent_state")
    val children = payload.optJSONArray("subagents")
    val running = children?.let { array ->
        (0 until array.length()).count { array.optJSONObject(it)?.optString("status") == "running" }
    }
    val tasks = count("task_count")?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
    val pending = count("pending_input_count")?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
    val approval = payload.opt("tool_confirmation_pending") as? Boolean
    val phase = when {
        !fresh -> AgentRunPhase.IDLE
        approval == true -> AgentRunPhase.WAITING_APPROVAL
        state == "working" || state == "tool_use" || state == "reviewing" -> AgentRunPhase.GENERATING
        (running ?: 0) > 0 -> AgentRunPhase.DELEGATING
        (tasks ?: 0) > 0 -> AgentRunPhase.GENERATING
        state == "initializing" || state == "authenticating" -> AgentRunPhase.RECONNECTING
        else -> AgentRunPhase.IDLE
    }
    val label = when {
        !fresh -> "上次快照 · 实时状态未知"
        approval == true -> "等待权限审批"
        state == "error" -> "原生状态：error（未确认任务结果）"
        state == "idle" && (running ?: 0) + (tasks ?: 0) > 0 -> "主会话空闲 · 后台仍活动"
        state == "idle" -> "主会话空闲"
        else -> state ?: "原生状态未知"
    }
    return AgentRunSnapshot(conversationId = nativeSessionId, agent = AgentKind.AGY,
        phase = phase, label = label, updatedAtMs = observedAtMs,
        activeSubagentCount = if (fresh) running ?: 0 else 0,
        activeSubagentCountKnown = fresh && running != null,
        foregroundActive = if (fresh) when (state) {
            "idle" -> false
            "working", "tool_use", "reviewing" -> true
            else -> null
        } else null,
        backgroundTaskCount = tasks.takeIf { fresh },
        pendingInputCount = pending.takeIf { fresh },
        pendingApprovalCount = if (fresh) approval?.let { if (it) 1 else 0 } else null,
        allTasksIdle = if (fresh && (phase.isActive || (pending ?: 0) > 0)) false else null,
        nativeFeedbackAtMs = observedAtMs)
}

private fun AgyStatuslineLease.Snapshot.detailLines(): List<String> = buildList {
    fun value(obj: org.json.JSONObject?, key: String): String =
        obj?.opt(key)?.takeUnless { it == org.json.JSONObject.NULL }?.toString() ?: "未知"
    add("CLI 版本：${text("version") ?: "未知"}")
    add("原生会话：$nativeSessionId")
    add("账号：${text("email") ?: "未知"}")
    add("采集时间：${java.time.Instant.ofEpochMilli(observedAtMs)}")
    add("套餐：${text("plan_tier") ?: "未知"}")
    val context = objectValue("context_window")
    val size = (context?.opt("context_window_size") as? Number)?.toLong()?.takeIf { it > 0 }
    add("上下文窗口：${size ?: "未知"} · 已用 ${value(context, "used_percentage")}%")
    add("累计输入：${value(context, "total_input_tokens")} · 输出：${value(context, "total_output_tokens")}")
    val current = context?.optJSONObject("current_usage")
    add("本次输入：${value(current, "input_tokens")} · 输出：${value(current, "output_tokens")}")
    add("缓存读取：${value(current, "cache_read_input_tokens")} · 创建：${value(current, "cache_creation_input_tokens")}")
    add("后台任务：${count("task_count") ?: "未知"} · 排队输入：${count("pending_input_count") ?: "未知"}")
    add("审批：${when (payload.opt("tool_confirmation_pending")) { true -> "等待"; false -> "无"; else -> "未知" }}")
    val quota = objectValue("quota")
    if (quota == null) add("额度：未知")
    else if (quota.length() == 0) add("额度：未返回额度组")
    else for (key in quota.keys().asSequence().sorted()) {
        val bucket = quota.optJSONObject(key)
        val fraction = (bucket?.opt("remaining_fraction") as? Number)?.toDouble()?.takeIf { it.isFinite() && it in 0.0..1.0 }
        val remaining = fraction?.let { String.format(java.util.Locale.ROOT, "%.2f%%", it * 100) }
            ?: value(bucket, "remaining_amount")
        add("$key · 剩余 $remaining · 重置 ${value(bucket, "reset_time")} · ${value(bucket, "reset_in_seconds")} 秒 · 禁用 ${value(bucket, "disabled")}")
    }
}
