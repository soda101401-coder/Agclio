package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow

internal data class DevToolEntry(
    val title: String, val icon: ImageVector, val status: String? = null,
    val ready: Boolean = false, val enabled: Boolean = true, val statusOnly: Boolean = false,
    val onClick: () -> Unit
)

@Composable
internal fun DevToolMenu(entries: List<DevToolEntry>, cardBg: Color) {
    DsSettingsGroup(entries.size, containerColor = cardBg) { index ->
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
    var expanded by remember { mutableStateOf(false) }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = "任务日志",
            trailingText = lines.size.toString(),
            expanded = expanded,
            onClick = { expanded = !expanded }
        )
    }
    DsExpandableContent(expanded = expanded) { LogBox(lines) }
}
