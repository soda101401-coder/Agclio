@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustPublicServices.ArchiveOperation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsLogPanel
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBarIconButton
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
            logs.add("Initializing ${info.operation.name.lowercase()}...")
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
                RustPublicServices.executeArchiveOperation(context, info.operation, info.args) { line ->
                    withContext(Dispatchers.Main.immediate) { onLine(line) }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = failure.message ?: "Execution failed"
                onLine(message)
                ai.antigem.data.local.LocalCommandResult(1, message, 0L)
            }
            exitCode = result.exitCode
            durationMs = result.durationMs
            isRunning = false
            if (info.operation == ArchiveOperation.RESTORE_PROJECTS) {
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
        canStop = !info.operation.restoring,
        onStop = {
            executionJob?.cancel()
            isRunning = false
            exitCode = 130
            logs.add("Execution cancelled by user.")
        }
    )
}

private val backupLogAnsi = Regex("\u001B\\[[;?0-9]*[a-zA-Z]")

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
    var showLogs by remember { mutableStateOf(false) }
    DsBottomSheet(
        onDismiss = { if (!isRunning && !showLogs) onDismiss() },
        dismissible = !isRunning && !showLogs
    ) {
        BackHandler(enabled = showLogs) { showLogs = false }
        Column(
            modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsMorphingContent(
                targetState = showLogs,
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                direction = { _, to -> if (to) 1 else -1 },
                label = "backup_execution_page"
            ) { logsVisible ->
                if (logsVisible) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsSheetHeader(
                            title = stringResource(R.string.agclio_ui_backup_logs),
                            leading = {
                                DsTopBarIconButton(
                                    icon = DsRoundedIcons.Back,
                                    contentDescription = stringResource(R.string.agent_approval_panel_back),
                                    onClick = { showLogs = false }
                                )
                            }
                        )
                        DsLogPanel(lines = logs, containerColor = Color.Transparent) { line ->
                            Text(
                                text = line.replace(backupLogAnsi, ""),
                                style = AgclioDesign.typography.codeBlock,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                } else {
                    DsSheetScrollColumn(
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                    ) {
                        DsSheetHeader(title = title)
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
                            enabled = logs.isNotEmpty(),
                            showChevron = true,
                            onClick = { showLogs = true }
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
