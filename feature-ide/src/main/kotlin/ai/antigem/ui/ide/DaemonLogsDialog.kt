package ai.antigem.ui.ide

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.daemon.DaemonStatus
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.DsModalDialog
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DaemonLogsDialog(
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val status by IdeDaemonManager.status.collectAsState()
    val statusMessage by IdeDaemonManager.statusMessage.collectAsState()
    val logs by IdeDaemonManager.logs.collectAsState()
    val listState = rememberLazyListState()

    // Auto scroll logs to bottom when new logs arrive
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.size - 1)
        }
    }

    DsModalDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = DsRoundedIcons.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.daemon_logs_dialog_go_daemon_status_logs),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    DsIconButton(
                        icon = DsIconKind.Close.vector,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(360.dp)
                ) {
                    // Status Header Card
                    val statusTone = when (status) {
                        DaemonStatus.RUNNING -> DsStatusTone.SUCCESS
                        DaemonStatus.STARTING -> DsStatusTone.WARNING
                        else -> DsStatusTone.DANGER
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            DsStatusPill(
                                label = status.name,
                                tone = statusTone
                            )
                            if (statusMessage.isNotBlank()) {
                                Text(
                                    text = statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        DsButton(
                            text = stringResource(R.string.chat_screen_retry),
                            onClick = {
                                coroutineScope.launch {
                                    IdeDaemonManager.ensureDaemonStarted()
                                }
                            },
                            kind = DsButtonKind.SECONDARY,
                            leadingIcon = DsRoundedIcons.Refresh,
                            minHeight = 36.dp
                        )
                    }

                    Text(
                        text = stringResource(R.string.daemon_logs_dialog_live_log_output),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )

                    // Terminal Log Console
                    Surface(
                        shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                        color = ai.antigem.theme.AppColors.editorBg,
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                    ) {
                        if (logs.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                DsEmptyState(
                                    icon = DsRoundedIcons.Terminal,
                                    title = stringResource(R.string.daemon_logs_dialog_no_log_entries_yet)
                                )
                            }
                        } else {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(8.dp)
                            ) {
                                items(logs) { logLine ->
                                    Text(
                                        text = logLine,
                                        style = LocalTextStyle.current.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            color = when {
                                                logLine.contains("🎉") || logLine.contains("✅") -> ai.antigem.theme.AppColors.success
                                                logLine.contains("❌") -> ai.antigem.theme.AppColors.danger
                                                logLine.contains("SSH Execution Output") -> ai.antigem.theme.AppColors.info
                                                else -> ai.antigem.theme.AppColors.editorText
                                            }
                                        ),
                                        modifier = Modifier.padding(vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    DsButton(
                        text = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        kind = DsButtonKind.SECONDARY
                    )
                }
            }
        }
    }
}
