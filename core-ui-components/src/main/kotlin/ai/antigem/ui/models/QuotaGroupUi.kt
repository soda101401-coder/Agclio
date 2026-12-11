package ai.antigem.ui.models

import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.theme.AntiGemDesign
import androidx.compose.runtime.rememberUpdatedState

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.QuotaGroup
import ai.antigem.domain.model.quotaPercentText

/** Header button that turns group editing on and off. */
@Composable
fun EditGroupsAction(editing: Boolean, accent: Color, onToggle: () -> Unit) {
    val bg by ai.antigem.ui.designsystem.dsAnimatedSelectionFill(editing)
    Box(Modifier.size(38.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        DsIconButton(
            icon = if (editing) DsRoundedIcons.Check else DsRoundedIcons.Edit,
            label = if (editing) stringResource(R.string.quota_group_ui_done_editing_groups) else stringResource(R.string.quota_group_ui_edit_quota_groups),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            iconSize = 18.dp,
            onClick = onToggle
        )
    }
}

/** Shown while editing groups. */
@Composable
fun EditGroupsBanner(accent: Color, modifier: Modifier = Modifier, onDone: () -> Unit) {
    DsHintBanner(
        text = stringResource(R.string.quota_group_ui_edit_quota_groups),
        icon = DsRoundedIcons.Appearance,
        actionLabel = stringResource(R.string.browser_screen_done),
        onAction = onDone,
        modifier = modifier.padding(top = 10.dp)
    )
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
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val currentOnPick by rememberUpdatedState(onPick)
    fun pickAfterClose(id: String?) {
        if (open && pendingAction == null) {
            pendingAction = { currentOnPick(id) }
            open = false
        }
    }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Box {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                .background(ai.antigem.ui.designsystem.dsSoftSelectedFill())
                .border(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(AntiGemDesign.radii.sm))
                .clickable { if (pendingAction == null) open = true }
        ) {
            Row(Modifier.padding(start = 8.dp, end = 4.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.RouteSwitch, null, tint = onSurface, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text(current?.title ?: stringResource(R.string.quota_group_ui_no_group), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = onSurface, maxLines = 1)
                if (isMoved) Text(stringResource(R.string.quota_group_ui_moved), fontSize = 10.5.sp, color = muted)
                Icon(DsRoundedIcons.Down, null, tint = onSurface, modifier = Modifier.size(18.dp))
            }
        }
        DsAnchoredPopup(
            expanded = open,
            onDismissRequest = { open = false },
            fitContent = true,
            onClosed = {
                val action = pendingAction
                pendingAction = null
                action?.invoke()
            }
        ) {
            DsActionItem(
                text = {
                    Column {
                        Text(stringResource(R.string.quota_group_ui_automatic), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(automatic?.title ?: stringResource(R.string.quota_group_ui_no_group), fontSize = 11.5.sp, color = muted)
                    }
                },
                selected = !isMoved,
                onClick = { pickAfterClose(null) }
            )
            DsHairlineDivider()
            groups.forEach { g ->
                DsActionItem(
                    text = {
                        Column {
                            Text(g.title, fontSize = 14.sp)
                            val limits = g.headerWindows.joinToString(" · ") { "${it.label} ${quotaPercentText(it.remaining, it.oneDecimal)}" }
                            if (limits.isNotBlank()) Text(limits, fontSize = 11.5.sp, color = muted)
                        }
                    },
                    selected = isMoved && g.id == current?.id,
                    onClick = { pickAfterClose(g.id) }
                )
            }
        }
    }
}
