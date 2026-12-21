package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.TokenUsage
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/**
 * Agclio 2x2 geometric block-scan emblem paired with Claude-style turn completion sign-offs.
 * Pulses in theme primary while [isRunning] is true, then settles into a calm stepped-opacity
 * graphite seal once the turn finishes so long histories remain visually quiet.
 */
@Composable
internal fun ReplyCompletionSeal(
    isRunning: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
) {
    val baseColor = if (isRunning) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val phase = if (isRunning) {
        val transition = rememberInfiniteTransition(label = "reply_completion_seal")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1100, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "seal_wave_phase",
        )
        animated
    } else {
        0f
    }

    Canvas(modifier = modifier.size(size)) {
        val pad = this.size.width * 0.10f
        val gap = this.size.width * 0.12f
        val cell = (this.size.width - pad * 2f - gap) / 2f
        val radius = CornerRadius(cell * 0.28f, cell * 0.28f)
        val settledAlphas = floatArrayOf(0.78f, 0.28f, 0.52f, 0.78f)
        val offsets = arrayOf(
            Offset(pad, pad),
            Offset(pad + cell + gap, pad),
            Offset(pad, pad + cell + gap),
            Offset(pad + cell + gap, pad + cell + gap),
        )
        for (i in 0..3) {
            val alpha = if (isRunning) {
                val wave = sin((phase * 2.0 * PI) - i * (PI / 2.2)).toFloat()
                0.28f + 0.70f * ((wave + 1f) * 0.5f)
            } else {
                settledAlphas[i]
            }
            drawRoundRect(
                color = baseColor.copy(alpha = alpha),
                topLeft = offsets[i],
                size = Size(cell, cell),
                cornerRadius = radius,
            )
        }
    }
}

/**
 * Quiet Claude-style completion sign-off rendered directly below an assistant reply.
 * Tapping opens [ReplyActionsAndDetailsSheet] with quick actions and single-turn telemetry.
 */
@Composable
internal fun ReplyCompletionSignoffRow(
    durationMs: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val duration = formatTelemetryDuration(durationMs)
    if (duration.isBlank()) return
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.reply_usage_title),
                onClick = onClick,
            )
            .padding(vertical = AgclioDesign.spacing.xxs, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ReplyCompletionSeal(isRunning = false, size = 14.dp)
        DsRollingText(
            text = duration,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private data class ReplyQuickAction(
    val icon: ImageVector,
    val label: String,
    val active: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
private fun ReplyQuickActionTile(
    action: ReplyQuickAction,
    modifier: Modifier = Modifier,
) {
    val tint = if (action.active) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    DsCard(
        modifier = modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .clickable(role = Role.Button, onClick = action.onClick),
        containerColor = if (action.active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        } else {
            dsGroupedCanvasColor()
        },
        borderColor = Color.Transparent,
        cornerRadius = AgclioDesign.radii.md,
        contentPadding = PaddingValues(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.sm),
        flat = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            Icon(
                imageVector = action.icon,
                contentDescription = action.label,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = action.label,
                style = MaterialTheme.typography.labelSmall,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Unified bottom sheet triggered by tapping the reply completion sign-off or waveform icon.
 * Combines iOS-style quick reply actions (top) with single-turn token & timing telemetry (bottom).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReplyActionsAndDetailsSheet(
    message: ChatMessage,
    usage: TokenUsage?,
    onSelectText: (() -> Unit)?,
    isSpeaking: Boolean,
    onToggleSpeak: (() -> Unit)?,
    onShowArtifacts: (() -> Unit)?,
    artifactsCount: Int,
    onViewPayload: (() -> Unit)?,
    onOpenFullTelemetry: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val nativeCounters = message.nativeReportedTokens
    val responseDurationMs = message.replyDurationMs ?: usage?.durationMs?.takeIf { it > 0L }
    val effectiveSource = usage?.let {
        if (it.isEstimated && it.source == MetricSource.EXACT) MetricSource.ESTIMATED else it.source
    } ?: MetricSource.EXACT

    val quickActions = buildList {
        if (onSelectText != null) {
            add(
                ReplyQuickAction(
                    icon = DsIconKind.SelectAll.vector,
                    label = stringResource(R.string.message_bubble_select_text),
                    onClick = {
                        onDismiss()
                        onSelectText()
                    },
                )
            )
        }
        if (onToggleSpeak != null) {
            add(
                ReplyQuickAction(
                    icon = if (isSpeaking) DsRoundedIcons.Stop else DsRoundedIcons.VolumeUp,
                    label = stringResource(if (isSpeaking) R.string.voice_stop_reading else R.string.voice_read_aloud),
                    active = isSpeaking,
                    onClick = onToggleSpeak,
                )
            )
        }
        if (onShowArtifacts != null && artifactsCount > 0) {
            add(
                ReplyQuickAction(
                    icon = DsRoundedIcons.Runtime,
                    label = stringResource(R.string.message_bubble_view_artifacts, artifactsCount.toString()),
                    onClick = {
                        onDismiss()
                        onShowArtifacts()
                    },
                )
            )
        }
        if (onViewPayload != null) {
            add(
                ReplyQuickAction(
                    icon = DsRoundedIcons.Code,
                    label = stringResource(R.string.token_usage_details_sheet_view_raw_payload),
                    onClick = {
                        onDismiss()
                        onViewPayload()
                    },
                )
            )
        }
    }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true, imePadding = false) {
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.lg,
                end = AgclioDesign.spacing.lg,
                bottom = AgclioDesign.spacing.lg,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                ReplyCompletionSeal(isRunning = false, size = 15.dp)
                Text(
                    text = stringResource(R.string.reply_usage_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (nativeCounters == null && effectiveSource != MetricSource.EXACT) {
                    MetricSourceBadge(effectiveSource)
                }
            }

            if (quickActions.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    quickActions.forEach { action ->
                        ReplyQuickActionTile(
                            action = action,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            if (nativeCounters != null || usage != null || (responseDurationMs != null && responseDurationMs > 0L)) {
                TurnUsageTotals(usage, nativeCounters)
                TurnUsageDetailsBody(
                    usage = usage,
                    onViewPayload = null,
                    onDismiss = onDismiss,
                    stepCount = usage?.stepCount ?: 0,
                    nativeCounters = nativeCounters,
                    responseDurationMs = responseDurationMs,
                )
            }

            if (onOpenFullTelemetry != null) {
                CleanStatRow(
                    label = stringResource(R.string.reply_usage_short),
                    value = "›",
                    onClick = {
                        onDismiss()
                        onOpenFullTelemetry()
                    },
                )
            }
        }
    }
}
