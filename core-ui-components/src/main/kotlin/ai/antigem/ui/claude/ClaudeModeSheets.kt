package ai.antigem.ui.claude

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsChoiceSurface
import ai.antigem.ui.designsystem.DsChoiceSurfaceKind
import androidx.compose.ui.text.style.TextOverflow
import ai.antigem.ui.designsystem.DsAnimatedSelectionCheck
import androidx.compose.foundation.layout.heightIn

/** Bottom sheet shell shared by the chat pickers (Claude Code's, and OpenCode's with [agent]). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClaudePickerSheet(title: String, detail: String, onDismiss: () -> Unit, agent: AgentKind = AgentKind.CLAUDE, content: @Composable ColumnScope.() -> Unit) {
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.padding(start = 18.dp, end = 18.dp, bottom = 10.dp)) {
                AgentSheetHeader(agent, title, detail)
            }
            DsSheetScrollColumn(
                modifier = Modifier.weight(1f, fill = false),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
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
    DsChoiceSurface(
        selected = selected,
        onClick = onClick,
        kind = DsChoiceSurfaceKind.PICKER
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(DsRoundedIcons.settingsSize), contentAlignment = Alignment.Center) {
                if (leading != null) leading() else if (icon != null) Icon(icon, null, tint = DsRoundedIcons.foreground(), modifier = Modifier.size(DsRoundedIcons.settingsSize))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (description.isNotBlank()) {
                    Text(
                        text = description,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            DsAnimatedSelectionCheck(selected = selected)
        }
    }
}
