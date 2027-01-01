package com.agclio.ui.ide

import com.agclio.core.resources.R
import com.agclio.data.local.LocalPtySession
import com.agclio.theme.AppColors
import com.agclio.ui.components.LocalTerminalContent
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class IdeExecutionRequest(
    val id: String = UUID.randomUUID().toString(),
    val profileName: String,
    val command: String,
    val workingDir: String? = null
)

@Composable
fun IdeExecutionRunnerSheet(
    request: IdeExecutionRequest,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var sessionKey by remember(request.id) { mutableStateOf(request.id) }

    // Remote mode: the command runs on the server, in its own tmux session reached over SSH (a PC in use only when it
    // allows a shell for this phone; otherwise here)
    val remoteRun = remember(sessionKey) { com.agclio.data.preferences.AuthPreferences.remoteShell }
    val runSessionName = remember(sessionKey) { "agclio-run-" + UUID.randomUUID().toString().take(8) }

    val sessionState = remember(sessionKey) { mutableStateOf<LocalPtySession?>(null) }
    LaunchedEffect(sessionKey) {
        val displayCmd = request.command
        val escapedCmd = displayCmd.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        val wrappedCmd = "echo -e \"\\033[1;32m▶ $escapedCmd\\033[0m\"; $displayCmd"
        val session = if (remoteRun) {
            val prefs = com.agclio.data.preferences.AuthPreferences.getInstance(context)
            val (host, port, user, pass) = withContext(Dispatchers.IO) {
                prefs.sshSettings.first()
            }
            ensureActive()
            val dir = request.workingDir?.takeIf { it.isNotBlank() }
            val cdPart = if (dir != null) "cd '" + dir.replace("'", "'\\''") + "' 2>/dev/null; " else ""
            LocalPtySession(
                id = "ide_run_${UUID.randomUUID()}",
                initialTitle = request.profileName,
                context = context,
                isSsh = true,
                sshHost = host,
                sshPort = port,
                sshUser = user,
                sshPass = pass,
                tmuxSessionName = runSessionName,
                initialCommand = cdPart + wrappedCmd
            )
        } else {
            ensureActive()
            LocalPtySession(
                id = "ide_run_${UUID.randomUUID()}",
                initialTitle = request.profileName,
                context = context,
                forceShell = "bash",
                initialWorkingDir = request.workingDir,
                initialCommand = wrappedCmd
            )
        }
        try {
            sessionState.value = session
            awaitCancellation()
        } finally {
            if (remoteRun) {
                session.close()
                com.agclio.data.remote.RemoteServerManager.killTmuxSession(runSessionName)
            } else {
                closeWithChildren(session)
            }
        }
    }
    val ptySession = sessionState.value
    val isExited = ptySession?.isExited?.collectAsStateWithLifecycle()?.value ?: false

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AppColors.current.editorBg)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header Bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AppColors.current.editorPanel)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (!isExited) AppColors.current.success else AppColors.current.danger)
                    )

                    Column {
                        Text(
                            text = request.profileName,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = AppColors.current.editorText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                ptySession == null -> request.command
                                !isExited -> stringResource(R.string.ide_execution_runner_running, request.command)
                                else -> stringResource(R.string.ide_execution_runner_finished_exited)
                            },
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (!isExited) AppColors.current.success else AppColors.current.danger
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Re-run / Restart
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.codex_settings_screen_restart),
                        enabled = ptySession != null,
                        loading = ptySession == null,
                        onClick = { sessionKey = UUID.randomUUID().toString() },
                        modifier = Modifier.size(32.dp),
                        tint = AppColors.current.terminalFg,
                        iconSize = 18.dp
                    )

                    // Stop / Interrupt (Ctrl+C)
                    DsIconButton(
                        icon = DsRoundedIcons.Stop,
                        label = stringResource(R.string.chat_input_bar_stop),
                        enabled = ptySession != null,
                        onClick = {
                            if (ptySession == null) return@DsIconButton
                            if (!isExited) {
                                ptySession.write("\u0003")
                            } else {
                                ptySession.close()
                            }
                        },
                        modifier = Modifier.size(32.dp),
                        tint = if (!isExited) AppColors.current.danger else AppColors.current.terminalFg.copy(alpha = 0.45f),
                        iconSize = 18.dp
                    )

                    // Clear Screen
                    DsIconButton(
                        icon = DsRoundedIcons.ClearList,
                        label = stringResource(R.string.custom_system_prompt_dialog_clear),
                        onClick = {
                            try {
                                ptySession?.terminalSession?.reset()
                                ptySession?.write("\u000c")
                            } catch (_: Exception) {}
                        },
                        modifier = Modifier.size(32.dp),
                        tint = AppColors.current.terminalFg,
                        iconSize = 18.dp
                    )

                    // Close
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onClose,
                        modifier = Modifier.size(32.dp),
                        tint = AppColors.current.terminalFg,
                        iconSize = 19.dp
                    )
                }
            }
            DsHairlineDivider(color = AppColors.current.editorBorder.copy(alpha = 0.6f))

            // Shared interactive terminal shell + extra keys bar from core-terminal-view
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(AppColors.current.terminalBg)
            ) {
                if (ptySession != null) key(sessionKey) {
                    LocalTerminalContent(
                        onClose = onClose,
                        customSession = ptySession,
                        showFloatingPill = false,
                        backgroundColor = AppColors.current.terminalBg,
                        showSessionHeader = false,
                        focusScreenMode = null,
                        showKeyboardOnOpen = true,
                        applyImePadding = false
                    )
                }
            }
        }
    }
}

/** Kills the command and everything it started (see RunManager.killTree). */
private fun closeWithChildren(session: LocalPtySession) = com.agclio.data.run.RunManager.killTree(session)
