package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsIconButton

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.*
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlin.math.roundToInt

@Composable
fun LocalServerOutputDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val status by LocalServerManager.status.collectAsState()
    val serverSession by LocalServerManager.serverSession.collectAsState()

    val authPreferences = remember { AuthPreferences.getInstance(context) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val initialFontSizeSp = remember { authPreferences.getTerminalFontSizeSync() }
    var terminalTextSize by remember {
        mutableIntStateOf((initialFontSizeSp * density.density).roundToInt().coerceIn(16, 60))
    }
    var currentTerminalView by remember { mutableStateOf<TerminalView?>(null) }

    // Live terminal redraw hook: listen to pty text updates and trigger onScreenUpdated/invalidate
    DisposableEffect(serverSession, currentTerminalView) {
        val tv = currentTerminalView
        val session = serverSession
        if (tv != null && session != null) {
            val listener: () -> Unit = {
                tv.post {
                    tv.onScreenUpdated()
                    tv.invalidate()
                }
            }
            session.addTextChangedListener(listener)
            // Immediately draw current buffer state
            tv.post {
                tv.onScreenUpdated()
                tv.invalidate()
            }
            onDispose {
                session.removeTextChangedListener(listener)
            }
        } else {
            onDispose {}
        }
    }

    val dialogBg = dsGroupedCardColor()
    val dialogBorder = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant)
    val consoleBg = ai.antigem.theme.AppColors.terminalBg
    val textPrimary = MaterialTheme.colorScheme.onSurface

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.85f)
                .clip(RoundedCornerShape(AntiGemDesign.radii.sheet)),
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dialogBg,
            border = dialogBorder,
            tonalElevation = 0.dp,
            shadowElevation = 16.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AntiGemDesign.spacing.md)
            ) {
                // Header Bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                    ) {
                        // Static Status Dot (no animation/blinking)
                        val dotColor = when (status) {
                            is LocalServerStatus.Running -> ai.antigem.theme.AppColors.success
                            is LocalServerStatus.Starting -> ai.antigem.theme.AppColors.warning
                            is LocalServerStatus.Stopping -> ai.antigem.theme.AppColors.warning
                            is LocalServerStatus.Stopped -> MaterialTheme.colorScheme.onSurfaceVariant
                            is LocalServerStatus.Error -> ai.antigem.theme.AppColors.danger
                            is LocalServerStatus.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
                        }

                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )

                        Column {
                            Text(
                                text = if (AuthPreferences.currentRemoteMode) stringResource(R.string.local_server_output_dialog_server_logs_ssh) else stringResource(R.string.local_server_output_dialog_local_server_logs),
                                style = AntiGemDesign.typography.rowTitle,
                                color = textPrimary
                            )

                            val statusText = when (val s = status) {
                                is LocalServerStatus.Running -> "运行中"
                                is LocalServerStatus.Starting -> "启动中…"
                                is LocalServerStatus.Stopping -> "停止中…"
                                is LocalServerStatus.Stopped -> "已停止"
                                is LocalServerStatus.Error -> "错误：${s.message.take(25)}"
                                is LocalServerStatus.Idle -> "空闲"
                            }

                            Text(
                                text = statusText,
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = dotColor
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        // Copy Button: copies the whole log shown below
                        DsIconButton(
                            icon = DsRoundedIcons.Copy,
                            label = stringResource(R.string.local_server_output_dialog_copy_log),
                            onClick = {
                                val session = serverSession
                                val text = if (session != null) {
                                    session.terminalSession.emulator?.screen?.getTranscriptText() ?: ""
                                } else {
                                    ai.antigem.data.remote.RemoteServerManager.log.value
                                }
                                if (text.isBlank()) {
                                    AppToastHelper.showToast("日志为空", ChatToastType.INFO)
                                } else {
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Server log", text))
                                    AppToastHelper.showToast("日志已复制", ChatToastType.SUCCESS)
                                }
                            },
                            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget),
                            tint = textPrimary,
                            iconSize = DsRoundedIcons.toolbarSize
                        )

                        // Start Button (only while the server is not running)
                        if (status !is LocalServerStatus.Running && status !is LocalServerStatus.Starting) {
                            DsIconButton(
                                icon = DsRoundedIcons.Play,
                                label = stringResource(R.string.local_server_output_dialog_start_server),
                                onClick = { LocalServerManager.restartServer(context) },
                                enabled = status !is LocalServerStatus.Stopping,
                                modifier = Modifier.size(AntiGemDesign.sizes.touchTarget),
                                tint = DsRoundedIcons.foreground(),
                                iconSize = DsRoundedIcons.toolbarSize
                            )
                        }

                        // Stop Button (Ctrl+C / terminate child processes)
                        if (status is LocalServerStatus.Running || status is LocalServerStatus.Starting) {
                            DsIconButton(
                                icon = DsRoundedIcons.Stop,
                                label = stringResource(R.string.local_server_output_dialog_stop_server),
                                onClick = { LocalServerManager.stopServer() },
                                modifier = Modifier.size(AntiGemDesign.sizes.touchTarget),
                                tint = ai.antigem.theme.AppColors.danger,
                                iconSize = DsRoundedIcons.toolbarSize
                            )
                        }

                        // Close Dialog Button
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.accounts_ui_close),
                            onClick = onDismiss,
                            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget),
                            tint = textPrimary,
                            iconSize = DsRoundedIcons.toolbarSize
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Terminal Console Area (Exact matching style as the terminal one)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(AntiGemDesign.radii.md)),
                    color = consoleBg,
                    border = BorderStroke(1.dp, ai.antigem.theme.AppColors.editorBorder)
                ) {
                    val currentSession = serverSession
                    if (currentSession != null) {
                        AndroidView(
                            factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    setTextSize(terminalTextSize)
                                    isFocusable = false
                                    isFocusableInTouchMode = false
                                    setTerminalViewClient(object : TerminalViewClient {
                                        override fun onScale(scale: Float): Float {
                                            if (scale < 0.9f || scale > 1.1f) {
                                                val doIncrease = scale > 1.0f
                                                val newSize = if (doIncrease) terminalTextSize + 1 else terminalTextSize - 1
                                                if (newSize in 14..60) {
                                                    terminalTextSize = newSize
                                                    this@apply.setTextSize(terminalTextSize)
                                                }
                                                return 1.0f
                                            }
                                            return scale
                                        }

                                        override fun onSingleTapUp(e: MotionEvent) {
                                            // No soft keyboard popup on tap
                                        }

                                        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
                                        override fun shouldEnforceCharBasedInput(): Boolean = true
                                        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
                                        override fun isTerminalViewSelected(): Boolean = true
                                        override fun copyModeChanged(copyMode: Boolean) {}
                                        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
                                        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
                                        override fun onLongPress(event: MotionEvent): Boolean = false
                                        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
                                        override fun readControlKey(): Boolean = false
                                        override fun readAltKey(): Boolean = false
                                        override fun readShiftKey(): Boolean = false
                                        override fun readFnKey(): Boolean = false
                                        override fun onEmulatorSet() {
                                            post {
                                                onScreenUpdated()
                                                invalidate()
                                            }
                                        }
                                        override fun logError(tag: String, message: String) {}
                                        override fun logWarn(tag: String, message: String) {}
                                        override fun logInfo(tag: String, message: String) {}
                                        override fun logDebug(tag: String, message: String) {}
                                        override fun logVerbose(tag: String, message: String) {}
                                        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
                                        override fun logStackTrace(tag: String, e: Exception) {}
                                    })
                                    setTerminalSizeListener { cols, rows, widthPx, heightPx ->
                                        currentSession.updateSize(cols, rows, widthPx, heightPx)
                                    }
                                    attachSession(currentSession.terminalSession)
                                    currentTerminalView = this
                                }
                            },
                            update = { tv ->
                                currentTerminalView = tv
                                tv.setTextSize(terminalTextSize)
                                tv.setTerminalSizeListener { cols, rows, widthPx, heightPx ->
                                    currentSession.updateSize(cols, rows, widthPx, heightPx)
                                }
                                if (tv.currentSession != currentSession.terminalSession) {
                                    tv.attachSession(currentSession.terminalSession)
                                }
                                tv.post {
                                    tv.onScreenUpdated()
                                    tv.invalidate()
                                }
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .background(consoleBg)
                                .padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    } else if (AuthPreferences.currentRemoteMode) {
                        // the bridge runs on the server: show its log, read over SSH
                        val remoteLog by ai.antigem.data.remote.RemoteServerManager.log.collectAsState()
                        val sshState by ai.antigem.data.remote.RemoteServerManager.sshState.collectAsState()
                        LaunchedEffect(Unit) {
                            while (true) {
                                ai.antigem.data.remote.RemoteServerManager.refreshLog(context)
                                kotlinx.coroutines.delay(3000)
                            }
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(consoleBg)
                                .padding(10.dp)
                                .verticalScroll(androidx.compose.foundation.rememberScrollState(), reverseScrolling = true)
                        ) {
                            Text(
                                text = remoteLog.ifBlank { "SSH：${sshState.message}\n\n还没有日志。点上方「重启」在服务器上启动桥接。" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                lineHeight = 13.sp,
                                color = ai.antigem.theme.AppColors.editorText
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(consoleBg)
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.local_server_output_dialog_no_bridge_process_running_tap_restart_above),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                color = ai.antigem.theme.AppColors.editorMuted,
                                lineHeight = 18.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
