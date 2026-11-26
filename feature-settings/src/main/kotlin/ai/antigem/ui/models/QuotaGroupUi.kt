package ai.antigem.ui.models

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.QuotaGroup
import ai.antigem.domain.model.QuotaPillWindow
import ai.antigem.domain.model.QuotaWindowUi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.text.font.FontFamily
import ai.antigem.domain.model.quotaPercentText
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.designsystem.DsSegmentedSelector

/** "5h  ▬▬▬▬▬▭  86%  4小时16分": clean flat quota bar row inside a consolidated card. */
@Composable
fun QuotaMeter(window: QuotaWindowUi, modifier: Modifier = Modifier) {
    val pctText = quotaPercentText(window.remaining, window.oneDecimal)
    val color = if (window.remaining > 0.5f) QuotaGreen else quotaIndicatorColor(window.remaining)
    val fill by animateFloatAsState(window.remaining.coerceIn(0f, 1f), label = "quota_meter")
    val time = formatCleanCountdown(window.resetIso, window.countdown)
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = window.label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = muted,
            modifier = Modifier.widthIn(min = 26.dp),
            softWrap = false
        )
        Box(
            Modifier
                .weight(1f)
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(onSurface.copy(alpha = 0.10f))
        ) {
            Box(
                Modifier
                    .fillMaxWidth(fill)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(color)
            )
        }
        Text(
            text = pctText,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = color,
            softWrap = false
        )
        if (time.isNotBlank()) {
            Text(
                text = time,
                fontSize = 12.sp,
                color = muted,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/** Section header of a quota group: accent dot, name, model count, then its limits. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuotaGroupHeader(
    title: String,
    accent: Color,
    count: Int,
    windows: List<QuotaWindowUi>,
    modifier: Modifier = Modifier
) {
    Column(modifier.fillMaxWidth().padding(top = 18.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
            Spacer(Modifier.width(8.dp))
            Text(
                title.uppercase(),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (count == 1) stringResource(R.string.quota_group_ui_1_model) else stringResource(R.string.quota_group_ui_models, count.toString()),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
            )
        }
        if (windows.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                windows.forEach { QuotaMeter(it) }
            }
        }
    }
}

/** "聊天中显示 [5h] [7d]": compact monochrome toggle inside the quota card. */
@Composable
fun PillWindowRow(selected: QuotaPillWindow, accent: Color, modifier: Modifier = Modifier, onSelect: (QuotaPillWindow) -> Unit) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.quota_group_ui_shown_in_chat),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = muted,
            modifier = Modifier.weight(1f)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(QuotaPillWindow.FIVE_HOUR to "5h", QuotaPillWindow.WEEKLY to "7d").forEach { (win, label) ->
                val isSelected = selected == win
                Surface(
                    onClick = { onSelect(win) },
                    shape = CircleShape,
                    color = if (isSelected) ai.antigem.ui.designsystem.dsSoftSelectedFill() else Color.Transparent
                ) {
                    Text(
                        text = label,
                        fontSize = 12.5.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isSelected) onSurface else muted,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

/** Header button that turns group editing on and off. */
@Composable
fun EditGroupsAction(editing: Boolean, accent: Color, onToggle: () -> Unit) {
    val bg by animateColorAsState(if (editing) ai.antigem.ui.designsystem.dsSoftSelectedFill() else Color.Transparent, label = "edit_groups_bg")
    IconButton(onClick = onToggle, modifier = Modifier.size(38.dp)) {
        Box(Modifier.size(32.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            Icon(
                if (editing) Icons.Filled.Check else Icons.Outlined.Edit,
                contentDescription = if (editing) stringResource(R.string.quota_group_ui_done_editing_groups) else stringResource(R.string.quota_group_ui_edit_quota_groups),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** Shown while editing groups. */
@Composable
fun EditGroupsBanner(accent: Color, modifier: Modifier = Modifier, onDone: () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(top = 10.dp),
        shape = RoundedCornerShape(14.dp),
        color = ai.antigem.ui.designsystem.dsSoftSelectedFill(),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Tune, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.quota_group_ui_edit_quota_groups),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onDone) { Text(stringResource(R.string.browser_screen_done), color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** "⇄ Gemini 4 Argon ▾": moves a model to another quota group, or back to the automatic one. */
@Composable
fun GroupMoveButton(
    current: QuotaGroup?,
    automatic: QuotaGroup?,
    isMoved: Boolean,
    groups: List<QuotaGroup>,
    accent: Color,
    onPick: (String?) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Box {
        Surface(
            onClick = { open = true },
            shape = RoundedCornerShape(8.dp),
            color = ai.antigem.ui.designsystem.dsSoftSelectedFill(),
            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ) {
            Row(Modifier.padding(start = 8.dp, end = 4.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.SwapHoriz, null, tint = onSurface, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text(current?.title ?: stringResource(R.string.quota_group_ui_no_group), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = onSurface, maxLines = 1)
                if (isMoved) Text(stringResource(R.string.quota_group_ui_moved), fontSize = 10.5.sp, color = muted)
                Icon(Icons.Filled.ArrowDropDown, null, tint = onSurface, modifier = Modifier.size(18.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(R.string.quota_group_ui_automatic), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(automatic?.title ?: stringResource(R.string.quota_group_ui_no_group), fontSize = 11.5.sp, color = muted)
                    }
                },
                leadingIcon = { CheckSlot(!isMoved, onSurface) },
                onClick = { open = false; onPick(null) }
            )
            HorizontalDivider(color = onSurface.copy(alpha = 0.08f))
            groups.forEach { g ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(g.title, fontSize = 14.sp)
                            val limits = g.headerWindows.joinToString(" · ") { "${it.label} ${quotaPercentText(it.remaining, it.oneDecimal)}" }
                            if (limits.isNotBlank()) Text(limits, fontSize = 11.5.sp, color = muted)
                        }
                    },
                    leadingIcon = { CheckSlot(isMoved && g.id == current?.id, onSurface) },
                    onClick = { open = false; onPick(g.id) }
                )
            }
        }
    }
}

@Composable
private fun CheckSlot(on: Boolean, accent: Color) {
    Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
        if (on) Icon(Icons.Filled.Check, null, tint = accent, modifier = Modifier.size(18.dp))
    }
}

/** "✓ Active" badge on the selected model. */
@Composable
fun ActiveModelBadge(accent: Color) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Row(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(ai.antigem.ui.designsystem.dsSoftSelectedFill())
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Filled.Check, null, tint = onSurface, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(3.dp))
        Text(stringResource(R.string.project_picker_bottom_sheet_active), fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = onSurface)
    }
}
