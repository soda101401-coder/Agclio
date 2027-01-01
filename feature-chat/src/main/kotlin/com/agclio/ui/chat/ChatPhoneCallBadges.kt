package com.agclio.ui.chat

import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import com.agclio.core.resources.R
import com.agclio.core.voice.VoiceCallThinkingTier
import com.agclio.core.voice.VoiceSessionState
import com.agclio.ui.designsystem.DsStatusPill
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhoneCallBadges(state: VoiceSessionState, onToggleDiscussOnly: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(
                    if (state.discussOnly) colors.primaryContainer else colors.surfaceContainerHigh,
                    CircleShape,
                )
                .clickable(role = Role.Button, onClick = onToggleDiscussOnly)
        ) {
            Text(
                text = stringResource(
                    if (state.discussOnly) R.string.voice_call_discuss_only_on else R.string.voice_call_discuss_only_off
                ),
                style = MaterialTheme.typography.labelSmall,
                color = if (state.discussOnly) colors.onPrimaryContainer else colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
        when (state.activeThinkingTier) {
            VoiceCallThinkingTier.OFF -> DsStatusPill(
                label = stringResource(R.string.voice_call_thinking_off_badge), dotColor = colors.primary
            )
            VoiceCallThinkingTier.LOW -> DsStatusPill(
                label = stringResource(R.string.voice_call_thinking_low_badge), dotColor = colors.primary
            )
            VoiceCallThinkingTier.MEDIUM -> DsStatusPill(
                label = stringResource(R.string.voice_call_thinking_medium_badge), dotColor = colors.primary
            )
            null -> Unit
        }
        if (state.activeTeamTasks > 0) {
            DsStatusPill(
                label = stringResource(R.string.voice_call_team_active_badge, state.activeTeamTasks),
                dotColor = colors.tertiary
            )
        }
    }
}
