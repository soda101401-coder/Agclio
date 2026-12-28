package com.agclio.ui.settings

import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

internal data class DevToolEntry(
    val title: String, val icon: ImageVector, val status: String? = null,
    val ready: Boolean = false, val enabled: Boolean = true, val statusOnly: Boolean = false,
    val onClick: () -> Unit
)

@Composable
internal fun DevToolMenu(entries: List<DevToolEntry>, cardBg: Color) {
    DsSettingsGroup(entries.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        val entry = entries[index]
        DsSettingsRow(title = entry.title, icon = entry.icon, enabled = entry.enabled,
            trailing = entry.status?.let { status ->
                @Composable {
                    DsStatusPill(label = status, tone = if (entry.ready) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL)
                }
            },
            showChevron = false, onClick = if (entry.statusOnly) null else entry.onClick)
    }
}

/** Completed logs are secondary; active tasks retain live progress and stop actions. */
@Composable
internal fun DevToolLog(lines: List<String>) {
    if (lines.isEmpty()) return
    var showLog by remember { mutableStateOf(false) }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = "任务日志",
            trailingText = lines.size.toString(),
            showChevron = true,
            onClick = { showLog = true }
        )
    }
    if (showLog) {
        SettingsSheet(title = "任务日志", onDismiss = { showLog = false }) {
            DsLogPanel(lines = lines, containerColor = Color.Transparent) { line ->
                Text(text = line, style = AgclioDesign.typography.codeBlock)
            }
        }
    }
}
