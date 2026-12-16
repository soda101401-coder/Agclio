@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.theme.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsLogPanel
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSpacedColumn

@Composable
internal fun ScriptExecutionDialog(
    info: ScriptExecutionInfo,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val logs = remember { mutableStateListOf<String>() }
    var isRunning by remember { mutableStateOf(true) }
    var exitCode by remember { mutableStateOf<Int?>(null) }
    var durationMs by remember { mutableStateOf(0L) }
    var executionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val activity = (context as? android.app.Activity) ?: ((context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)
    DisposableEffect(isRunning) {
        val window = activity?.window
        if (isRunning) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(info) {
        executionJob?.cancel()
        executionJob = scope.launch {
            isRunning = true
            logs.clear()
            logs.add("Initializing ${info.scriptName}...")
            val onLine: (String) -> Unit = { line ->
                val trimmed = line.trim()
                val isProgressBar = (trimmed.startsWith("[") || trimmed.contains("%")) && trimmed.contains("/")
                val prevIsProgressBar = logs.isNotEmpty() && logs.last().let { (it.trim().startsWith("[") || it.contains("%")) && it.contains("/") }
                if (isProgressBar && prevIsProgressBar) {
                    logs[logs.size - 1] = line
                } else {
                    logs.add(line)
                }
            }
            val result = try {
                val command = when (info.scriptName) {
                    "backup_projects" -> "project-backup"
                    "restore_projects" -> "project-restore"
                    "backup_chats" -> "chat-backup"
                    "restore_chats" -> "chat-restore"
                    else -> null
                }
                if (command == "project-restore" || command == "chat-restore") {
                    onLine("Waiting for exclusive restore admission...")
                    ai.antigem.data.local.RustPublicServices.restoreArchive(context,
                        if (command == "project-restore") "project" else "chat", info.args).also { restored ->
                        restored.output.lineSequence().filter { it.isNotBlank() }.forEach(onLine)
                    }
                } else if (command != null) {
                    val runtime = RuntimeEnvironments.native(context)
                    runtime.executeArgvLive(
                        listOf(ai.antigem.data.local.RustLocalBridge.componentExecutable(context).absolutePath,
                            command) + info.args,
                        onLine = { line -> kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { onLine(line) } },
                    )
                } else RuntimeEnvironments.current(context).executeScriptLive(info.scriptName, info.args, onLine)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = failure.message ?: "Execution failed"
                onLine(message)
                ai.antigem.data.local.LocalCommandResult(1, message, 0L)
            } finally {
                if (info.scriptName == "backup_projects" && info.args.size == 4 && info.args[2] == "--paths-file") {
                    val targets = File(info.args[3])
                    if (targets.parentFile == context.cacheDir && targets.name.startsWith("backup_targets_")) targets.delete()
                }
            }
            exitCode = result.exitCode
            durationMs = result.durationMs
            isRunning = false
            if (info.scriptName == "restore_projects") {
                withContext(Dispatchers.IO) { IdeDaemonManager.loadProjects() }
            }
        }
    }

    ExecutionStatusDialog(
        title = info.title,
        status = if (isRunning) stringResource(R.string.settings_dialog_executing_in_rootfs_environment)
            else if (exitCode == 0) stringResource(R.string.settings_dialog_completed_in_s_exit_0, ((durationMs / 1000.0)).toString())
            else stringResource(R.string.settings_dialog_finished_with_error_exit, exitCode.toString()),
        isRunning = isRunning,
        exitCode = exitCode,
        logs = logs,
        onDismiss = onDismiss,
        canStop = info.scriptName !in setOf("restore_projects", "restore_chats"),
        onStop = {
            executionJob?.cancel()
            isRunning = false
            exitCode = 130
            logs.add("Execution cancelled by user.")
        }
    )
}

@Composable
private fun ExecutionStatusDialog(
    title: String,
    status: String,
    isRunning: Boolean,
    exitCode: Int?,
    logs: List<String>,
    onDismiss: () -> Unit,
    onStop: () -> Unit,
    canStop: Boolean = true,
) {
    var logsExpanded by remember { mutableStateOf(false) }
    DsBottomSheet(
        onDismiss = { if (!isRunning) onDismiss() },
        skipPartiallyExpanded = true,
        dismissible = !isRunning
    ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                DsSpacedColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalSpacing = AgclioDesign.spacing.md
                ) {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center)
                DsMorphingContent(
                    targetState = isRunning,
                    modifier = Modifier.fillMaxWidth(),
                    label = "backup_execution_status"
                ) { running ->
                    if (running) {
                        DsLoadingRow(status, modifier = Modifier.fillMaxWidth())
                    } else {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            DsStatusPill(
                                label = status,
                                tone = if (exitCode == 0) DsStatusTone.SUCCESS else DsStatusTone.DANGER
                            )
                        }
                    }
                }
                DsSettingsRow(
                    title = stringResource(R.string.agclio_ui_backup_logs),
                    trailing = {
                        Icon(
                            if (logsExpanded) DsRoundedIcons.Up else DsRoundedIcons.Down,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = { logsExpanded = !logsExpanded }
                )
                DsExpandableContent(expanded = logsExpanded) {
                    DsLogPanel(lines = logs) { line ->
                                val cleanLine = line.replace(Regex("\u001B\\[[;?0-9]*[a-zA-Z]"), "")
                                val lineColor = when {
                                    cleanLine.startsWith("\u274C") || cleanLine.contains("error", ignoreCase = true) ||
                                        cleanLine.contains("failed", ignoreCase = true) -> AppColors.danger
                                    cleanLine.startsWith("\u2705") || cleanLine.startsWith("\uD83C\uDF89") ||
                                        cleanLine.contains("success", ignoreCase = true) || cleanLine.contains("\u2713") -> AppColors.success
                                    cleanLine.startsWith("\u26A0\uFE0F") || cleanLine.contains("warning:", ignoreCase = true) -> AppColors.warning
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                                Text(
                                    text = cleanLine,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = lineColor,
                                    lineHeight = 15.sp
                                )
                    }
                }
                }
                DsButton(
                    text = stringResource(if (isRunning) R.string.settings_dialog_stop_execution else R.string.browser_screen_done),
                    onClick = if (isRunning) onStop else onDismiss,
                    enabled = !isRunning || canStop,
                    modifier = Modifier.fillMaxWidth(),
                    kind = if (isRunning) DsButtonKind.DANGER else DsButtonKind.PRIMARY
                )
            }
    }
}
