package ai.antigem.ui.components

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.remote.AgyActiveInstance
import ai.antigem.data.remote.BridgeConnectionState

@Composable
fun ConnectionStatusBadge(
    state: BridgeConnectionState,
    bridgeUrl: String,
    activeInstances: List<AgyActiveInstance>,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showDialog by remember { mutableStateOf(false) }

    val neutralColor = MaterialTheme.colorScheme.onSurfaceVariant
    val (dotColor, labelText) = when (state) {
        BridgeConnectionState.CONNECTED_READY -> Pair(neutralColor, "桥接就绪")
        BridgeConnectionState.STREAMING -> Pair(MaterialTheme.colorScheme.onSurface, "正在生成…")
        BridgeConnectionState.SPAWNING_INSTANCE -> Pair(AppColors.warning, "正在预热实例…")
        BridgeConnectionState.CONNECTING -> Pair(neutralColor, "正在连接…")
        BridgeConnectionState.RECONNECTING -> Pair(neutralColor, "正在重新连接…")
        BridgeConnectionState.OFFLINE_ERROR -> Pair(AppColors.danger, "桥接离线")
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable { showDialog = true }
            .padding(horizontal = 6.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .background(dotColor, CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.surface, CircleShape)
        )
    }

    val statusTone = when (state) {
        BridgeConnectionState.SPAWNING_INSTANCE -> DsStatusTone.WARNING
        BridgeConnectionState.OFFLINE_ERROR -> DsStatusTone.DANGER
        else -> DsStatusTone.NEUTRAL
    }

    if (showDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.connection_status_badge_bridge_status),
            confirmLabel = stringResource(R.string.chat_screen_reconnect),
            dismissLabel = stringResource(R.string.accounts_ui_close),
            onConfirm = {
                showDialog = false
                onReconnect()
            },
            onDismiss = { showDialog = false }
        ) {
            DsStatusPill(label = labelText, tone = statusTone)
            Text(
                text = stringResource(R.string.connection_status_badge_endpoint, bridgeUrl),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsHairlineDivider()

            Text(
                text = stringResource(R.string.connection_status_badge_active_worker_instances, activeInstances.size.toString()),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )

            if (activeInstances.isEmpty()) {
                Text(
                    text = stringResource(R.string.connection_status_badge_no_active_warm_processes_in_ram),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                activeInstances.forEach { inst ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = inst.model,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 12.5.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = stringResource(R.string.connection_status_badge_pid, inst.pid.toString()),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.connection_status_badge_chat_uptime_s, (inst.conversationId.take(12)), inst.uptimeSeconds.toString()),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
