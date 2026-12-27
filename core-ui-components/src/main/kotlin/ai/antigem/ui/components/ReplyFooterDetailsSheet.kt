package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Right-aligned completion duration trigger in [AssistantMessageFooter].
 * Displays the telemetry waveform, formatted duration, and chevron; tapping opens [ChatTelemetryContent].
 */
@Composable
internal fun ReplyFooterDurationLink(
    durationMs: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val duration = formatTelemetryDuration(durationMs)
    if (duration.isBlank()) return
    val tint = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.reply_usage_title),
                onClick = onClick,
            )
            .heightIn(min = 32.dp)
            .padding(horizontal = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
    ) {
        Icon(
            imageVector = DsRoundedIcons.Usage,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        DsRollingText(
            text = duration,
            color = tint,
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            imageVector = DsRoundedIcons.Right,
            contentDescription = null,
            tint = tint.copy(alpha = 0.65f),
            modifier = Modifier.size(14.dp),
        )
    }
}
