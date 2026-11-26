package ai.antigem.ui.components

import ai.antigem.data.local.LocalPtySession
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppColors
import ai.antigem.theme.ClaudeTerracotta
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
    binaryOverride: String? = null
) {
    val context = LocalContext.current
    val capability = remember(agent) { NativeCliTuiLauncher.capabilityFor(agent) }
    val canResumeSameSession = remember(conversationId, capability) {
        capability.supportsSameSessionResume && NativeCliTuiLauncher.isResumableSessionId(conversationId)
    }

    var stage by remember(agent, conversationId) {
        mutableStateOf(
            if (isFrontendTurnActive && capability.supportsSameSessionResume) {
                HandoffStage.CONFIRM_ACTIVE_TURN
            } else {
                HandoffStage.RUNNING_TERMINAL
            }
        )
    }
    var attachSameSession by remember(agent, conversationId) {
        mutableStateOf(canResumeSameSession)
    }
    var launchAttempt by remember { mutableIntStateOf(0) }
    var ptySession by remember { mutableStateOf<LocalPtySession?>(null) }
    var launchFailed by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }

    val cleanupAndDismiss: () -> Unit = {
        if (!dismissed) {
            dismissed = true
            ptySession?.close()
            ptySession = null
            onDismissAndRefresh()
        }
    }

    LaunchedEffect(stage, attachSameSession, launchAttempt) {
        if (stage != HandoffStage.RUNNING_TERMINAL) return@LaunchedEffect
        ptySession?.close()
        ptySession = null
        launchFailed = false

        val targetSessionId = if (attachSameSession && canResumeSameSession) conversationId else null
        val created = NativeCliTuiLauncher.openSession(
            context = context,
            agent = agent,
            sessionId = targetSessionId,
            workingDir = workingDir,
            binaryOverride = binaryOverride
        )
        if (created != null) {
            ptySession = created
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
        AlertDialog(
            onDismissRequest = cleanupAndDismiss,
            shape = RoundedCornerShape(18.dp),
            containerColor = AppColors.editorBg,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(ClaudeTerracotta.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = ClaudeTerracotta,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "切换到 ${capability.displayName}",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.editorText
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "当前统一聊天前端有正在运行的任务，切换到原生 CLI 终端接管同一会话前建议先停止当前轮次，避免并发冲突。",
                        fontSize = 13.sp,
                        color = AppColors.editorText,
                        lineHeight = 19.sp
                    )
                    Text(
                        text = capability.handoffNote,
                        fontSize = 12.sp,
                        color = AppColors.editorText.copy(alpha = 0.72f),
                        lineHeight = 17.sp
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Button(
                            onClick = {
                                onStopFrontendTurn()
                                attachSameSession = canResumeSameSession
                                stage = HandoffStage.RUNNING_TERMINAL
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "停止当前任务并进入原生终端",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                attachSameSession = false
                                stage = HandoffStage.RUNNING_TERMINAL
                            },
                            border = BorderStroke(1.dp, AppColors.editorText.copy(alpha = 0.28f)),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "仅以独立终端打开",
                                color = AppColors.editorText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = cleanupAndDismiss,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "取消",
                        color = AppColors.editorText.copy(alpha = 0.75f),
                        fontSize = 13.sp
                    )
                }
            }
        )
        return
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
        val isSameSessionMode = attachSameSession && canResumeSameSession
        val badgeText = if (isSameSessionMode) "同一会话衔接" else "共享工作区"
        val badgeColor = if (isSameSessionMode) AppColors.success else ClaudeTerracotta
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
                                        launchFailed || isExited -> AppColors.danger
                                        else -> AppColors.success
                                    }
                                )
                        )

                        Icon(
                            imageVector = Icons.Default.Terminal,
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

                        Surface(
                            color = badgeColor.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(0.5.dp, badgeColor.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = badgeText,
                                color = badgeColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        Surface(
                            color = ClaudeTerracotta.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.5.dp, ClaudeTerracotta.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { cleanupAndDismiss() }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "返回统一聊天",
                                    tint = ClaudeTerracotta,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "返回统一聊天",
                                    color = ClaudeTerracotta,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }

                    Text(
                        text = displayDir,
                        color = AppColors.editorText.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            HorizontalDivider(
                color = AppColors.editorText.copy(alpha = 0.12f),
                thickness = 0.5.dp
            )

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
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = AppColors.danger,
                                modifier = Modifier.size(32.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "无法启动 ${capability.displayName} 终端会话",
                                color = AppColors.editorText,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = capability.handoffNote,
                                color = AppColors.editorText.copy(alpha = 0.72f),
                                fontSize = 12.sp,
                                lineHeight = 18.sp
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = { launchAttempt++ },
                                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("重试启动", color = Color.White, fontSize = 13.sp)
                                }
                                OutlinedButton(
                                    onClick = cleanupAndDismiss,
                                    border = BorderStroke(1.dp, AppColors.editorText.copy(alpha = 0.3f)),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("返回统一聊天", color = AppColors.editorText, fontSize = 13.sp)
                                }
                            }
                        }
                    }

                    else -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                color = ClaudeTerracotta,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
