package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.data.local.LocalPtySession
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.ui.graphics.Color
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
    verifySameSessionHandoff: (suspend (String) -> Result<Unit>)? = null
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

    val cleanupAndDismiss: () -> Unit = {
        if (!dismissed) {
            dismissed = true
            val closing = ptySession
            scope.launch {
                closing?.close()
                if (closing != null) {
                    withTimeoutOrNull(8_000) { closing.isExited.first { it } }
                }
                ptySession = null
                onDismissAndRefresh()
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
        val expectedCodexBindingId = if (targetSessionId != null &&
            agent == AgentKind.CODEX && ai.antigem.data.local.RustCodexRuntime.managesLocal(context)) {
            try {
                ai.antigem.data.local.RustCodexRuntime.withExistingBinding(context) { it.bindingId }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                launchError = "Codex 服务实例已失效，请返回聊天重新连接后重试。"
                launchFailed = true
                return@LaunchedEffect
            }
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
            message = "仅本次终端接收官方 Statusline 状态，不发送模型请求、不修改全局配置。已配置的自定义状态栏保持原样；不支持时仍正常打开终端。",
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
        LaunchedEffect(feedbackLease, isExited) {
            if (feedbackLease != null && !isExited) {
                while (true) {
                    feedbackLease.read()?.let { nativeSnapshot = it }
                    fresh = nativeSnapshot?.isFresh() == true
                    kotlinx.coroutines.delay(1_000)
                }
            } else {
                fresh = false
                nativeSnapshot = null
            }
        }
        val statusText = when {
            launchFailed -> "启动失败"
            isExited && exitCode == 0 -> "正常退出"
            isExited && exitCode != null -> "退出码：$exitCode"
            isExited -> "已结束"
            activePty == null -> "启动中"
            else -> "运行中"
        }
        val isSameSessionMode = attachSameSession && canResumeSameSession
        val badgeText = if (isSameSessionMode) "同一会话衔接" else "共享工作区"
        val badgeColor = if (isSameSessionMode) AppColors.success else AppColors.primary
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
                        val status = snapshot?.text("agent_state")
                        val tasks = snapshot?.count("task_count")
                        val pending = snapshot?.count("pending_input_count")
                        val subagents = snapshot?.payload?.optJSONArray("subagents")
                        val running = subagents?.let { array ->
                            (0 until array.length()).count { array.optJSONObject(it)?.optString("status") == "running" }
                        }
                        val summary = if (snapshot == null) {
                            if (feedbackLease == null) "原生反馈未启用（环境、CLI 或原状态栏配置限制）" else "等待官方 Statusline"
                        } else listOfNotNull(
                            if (fresh) status ?: "状态未知" else "上次快照 · 实时状态未知",
                            model?.optString("display_name")?.takeIf { it.isNotBlank() },
                            model?.optString("effort")?.takeIf { it.isNotBlank() },
                            running?.let { "子 Agent $it" }, tasks?.let { "后台任务 $it" },
                            pending?.let { "排队 $it" },
                            "会话 ${snapshot.nativeSessionId.take(8)}"
                        ).joinToString(" · ")
                        Text(summary, color = AppColors.editorText, fontSize = 11.sp,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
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
                            color = AppColors.editorText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        DsStatusPill(
                            label = badgeText,
                            tone = if (isSameSessionMode) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                        )

                        Spacer(modifier = Modifier.weight(1f))

                        Surface(
                            color = AppColors.primary.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                            border = BorderStroke(0.5.dp, AppColors.primary.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                .clickable { cleanupAndDismiss() }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Back,
                                    contentDescription = "返回统一聊天",
                                    tint = AppColors.primary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "返回统一聊天",
                                    color = AppColors.primary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }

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
                            DsEmptyState(
                                icon = DsRoundedIcons.Warning,
                                title = "无法启动 ${capability.displayName} 终端会话",
                                subtitle = launchError ?: capability.handoffNote
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                DsButton(
                                    text = "重试启动",
                                    onClick = { launchAttempt++ },
                                    kind = DsButtonKind.PRIMARY,
                                    leadingIcon = DsRoundedIcons.Refresh
                                )
                                if (attachSameSession && canResumeSameSession) DsButton(
                                    text = "独立终端",
                                    onClick = { attachSameSession = false },
                                    kind = DsButtonKind.OUTLINE
                                )
                                DsButton(
                                    text = "返回统一聊天",
                                    onClick = cleanupAndDismiss,
                                    kind = DsButtonKind.OUTLINE
                                )
                            }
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
