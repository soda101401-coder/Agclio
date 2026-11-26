package ai.antigem.ui.claude

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoMode
import androidx.compose.material.icons.outlined.DoNotDisturbOn
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.components.ClaudeAccent
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill

/** Color of a permission mode (chip, picker icon). */
@Composable
fun permissionModeColor(mode: String): Color = when (mode) {
    "plan" -> ai.antigem.theme.AppColors.accentTeal
    "acceptEdits" -> ai.antigem.theme.AppColors.success
    "auto" -> ai.antigem.theme.AppColors.accentAlt
    "bypassPermissions" -> ai.antigem.theme.AppColors.danger
    "dontAsk" -> ai.antigem.theme.AppColors.warning
    else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
}

fun permissionModeIcon(mode: String): ImageVector = when (mode) {
    "plan" -> Icons.Outlined.Map
    "acceptEdits" -> Icons.Outlined.EditNote
    "auto" -> Icons.Outlined.AutoMode
    "bypassPermissions" -> Icons.Outlined.WarningAmber
    "dontAsk" -> Icons.Outlined.DoNotDisturbOn
    else -> Icons.Outlined.PanTool
}

/** Bottom sheet shell shared by the chat pickers (Claude Code's, and OpenCode's with [agent]). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClaudePickerSheet(title: String, detail: String, onDismiss: () -> Unit, agent: AgentKind = AgentKind.CLAUDE, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = dsGroupedCanvasColor(),
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = AntiGemDesign.radii.sheet, topEnd = AntiGemDesign.radii.sheet)
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 22.dp).navigationBarsPadding()
        ) {
            AgentSheetHeader(agent, title, detail)
            Spacer(Modifier.height(14.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

/** One choice in a picker sheet: soft 14dp selected highlight + crisp checkmark (Grok-inspired). */
@Composable
fun PickerOption(
    title: String,
    description: String,
    color: Color,
    selected: Boolean,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null
) {
    val isDark = isAppInDarkTheme()
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) dsSoftSelectedFill() else dsGroupedCardColor(),
        border = BorderStroke(
            width = if (selected) 1.dp else AntiGemDesign.borders.hairline,
            color = if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.25f)
        ),
        shadowElevation = if (isDark || selected) 0.dp else 0.5.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                if (leading != null) leading() else if (icon != null) Icon(icon, null, tint = color, modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (selected) {
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/** How Claude asks before acting in this chat. */
@Composable
fun ClaudePermissionModeSheet(
    current: String,
    modes: List<Pair<String, String>>,
    note: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    ClaudePickerSheet(
        stringResource(R.string.claude_mode_sheets_permission_mode),
        stringResource(R.string.claude_mode_sheets_permission_mode_detail),
        onDismiss
    ) {
        modes.forEach { (value, _) ->
            PickerOption(
                title = permissionModeLabel(value),
                description = permissionModeDescription(value),
                color = permissionModeColor(value).takeIf { value != "default" } ?: ClaudeAccent,
                selected = value == current,
                icon = permissionModeIcon(value),
                onClick = {
                    onSelect(value)
                    onDismiss()
                }
            )
        }
        note?.let {
            Row(Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Outlined.Info, null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f), modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(it, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
            }
        }
    }
}

@Composable
private fun effortDescription(level: String?): String = when (level) {
    null -> stringResource(R.string.claude_mode_sheets_effort_default)
    "minimal" -> "最少推理，响应最快"
    "low" -> stringResource(R.string.claude_mode_sheets_effort_low)
    "medium" -> stringResource(R.string.claude_mode_sheets_effort_medium)
    "high" -> stringResource(R.string.claude_mode_sheets_effort_high)
    "xhigh" -> stringResource(R.string.claude_mode_sheets_effort_xhigh)
    "max" -> stringResource(R.string.claude_mode_sheets_effort_max)
    else -> ""
}

/** Signal-style meter: [filled] of [total] bars. */
@Composable
private fun EffortBars(filled: Int, total: Int, color: Color) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (i in 1..total) {
            Box(
                Modifier
                    .width(3.dp)
                    .height((5 + i * 13 / total).dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(if (i <= filled) color else color.copy(alpha = 0.22f))
            )
        }
    }
}

/** How much work Claude puts into each reply. */
@Composable
fun ClaudeEffortSheet(
    levels: List<String>,
    current: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
    // other agents (OpenCode) show the same sheet in their own colour and words
    agent: AgentKind = AgentKind.CLAUDE,
    color: Color = ClaudeAccent,
    detail: String? = null
) {
    ClaudePickerSheet(stringResource(R.string.claude_mode_sheets_effort),
        detail ?: stringResource(R.string.claude_mode_sheets_effort_detail), onDismiss, agent = agent) {
        (listOf<String?>(null) + levels).forEachIndexed { index, level ->
            PickerOption(
                title = effortLabel(level),
                description = effortDescription(level),
                color = color,
                selected = level == current,
                leading = {
                    if (level == null) Icon(Icons.Outlined.AutoMode, null, tint = color, modifier = Modifier.size(18.dp))
                    else EffortBars(index, levels.size, color)
                },
                onClick = {
                    onSelect(level)
                    onDismiss()
                }
            )
        }
    }
}
