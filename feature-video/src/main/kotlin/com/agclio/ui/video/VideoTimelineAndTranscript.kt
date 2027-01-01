package com.agclio.ui.video

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.agclio.ui.designsystem.dsBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.core.video.EditPlan
import com.agclio.core.video.Token
import com.agclio.core.video.TokenKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOpacityPressFeedback
import com.agclio.ui.designsystem.dsSoftSelectedFill

/**
 * Compact interactive timeline bar visualizing kept vs. cut regions on the source timeline.
 */
@Composable
internal fun VideoCompactTimeline(
    plan: EditPlan,
    currentSourceMs: Long,
    currentOutputMs: Long,
    isComparingOriginal: Boolean,
    onSeekToSourceMs: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val totalSrcMs = plan.probe.durationMs.coerceAtLeast(1L)
    val displayCurrent = if (isComparingOriginal) currentSourceMs else currentOutputMs
    val displayTotal = if (isComparingOriginal) totalSrcMs else plan.stats.outputDurationMs.coerceAtLeast(1L)

    val keptColor = dsHighContrastFill()
    val brollColor = MaterialTheme.colorScheme.primary
    val overlayMarkerColor = Color(0xFFFFD166)
    val cutColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val playheadColor = MaterialTheme.colorScheme.onSurface

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${VideoStudioUiLogic.formatTimecode(displayCurrent)} / ${VideoStudioUiLogic.formatTimecode(displayTotal)}",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (isComparingOriginal) {
                    stringResource(R.string.video_timeline_source_duration, VideoStudioUiLogic.formatShortDuration(totalSrcMs))
                } else {
                    stringResource(R.string.video_timeline_kept_summary, plan.keptSegments.size, (plan.stats.savedRatio * 100f).toInt())
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp)
                .clip(DsSquircleShape(AgclioDesign.radii.sm))
                .pointerInput(totalSrcMs) {
                    detectTapGestures { offset ->
                        val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onSeekToSourceMs((frac * totalSrcMs).toLong())
                    }
                }
                .pointerInput(totalSrcMs) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        val frac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onSeekToSourceMs((frac * totalSrcMs).toLong())
                    }
                },
        ) {
            val barTop = size.height * 0.25f
            val barHeight = size.height * 0.5f
            val radius = CornerRadius(4.dp.toPx(), 4.dp.toPx())

            // Base cut track
            drawRoundRect(
                color = cutColor,
                topLeft = Offset(0f, barTop),
                size = Size(size.width, barHeight),
                cornerRadius = radius,
            )

            // Kept segments (distinguishing primary vs B-roll asset segments)
            for (seg in plan.keptSegments) {
                val startX = (seg.srcStartMs.toFloat() / totalSrcMs) * size.width
                val endX = (seg.srcEndMs.toFloat() / totalSrcMs) * size.width
                val segWidth = (endX - startX).coerceAtLeast(2.dp.toPx())
                val segTint = if (!seg.isPrimaryAsset) {
                    brollColor.copy(alpha = 0.88f)
                } else {
                    keptColor.copy(alpha = if (seg.scale > 1.01f) 0.96f else 0.72f)
                }
                drawRoundRect(
                    color = segTint,
                    topLeft = Offset(startX, barTop),
                    size = Size(segWidth, barHeight),
                    cornerRadius = radius,
                )
            }

            // Subtle bottom track markers for overlays & PiP items mapped to source coordinates
            val markerTop = barTop + barHeight + 1.5.dp.toPx()
            val markerHeight = 2.dp.toPx()
            val markerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx())
            for (ov in plan.overlays) {
                val sMs = VideoStudioUiLogic.mapOutputToSourceMs(plan, ov.outStartMs)
                val eMs = VideoStudioUiLogic.mapOutputToSourceMs(plan, ov.outEndMs)
                val sx = (sMs.toFloat() / totalSrcMs) * size.width
                val ex = (eMs.toFloat() / totalSrcMs) * size.width
                drawRoundRect(
                    color = overlayMarkerColor.copy(alpha = 0.85f),
                    topLeft = Offset(sx, markerTop),
                    size = Size((ex - sx).coerceAtLeast(3.dp.toPx()), markerHeight),
                    cornerRadius = markerRadius,
                )
            }
            for (pip in plan.pipTracks) {
                val sMs = VideoStudioUiLogic.mapOutputToSourceMs(plan, pip.outStartMs)
                val eMs = VideoStudioUiLogic.mapOutputToSourceMs(plan, pip.outEndMs)
                val sx = (sMs.toFloat() / totalSrcMs) * size.width
                val ex = (eMs.toFloat() / totalSrcMs) * size.width
                drawRoundRect(
                    color = brollColor.copy(alpha = 0.9f),
                    topLeft = Offset(sx, markerTop),
                    size = Size((ex - sx).coerceAtLeast(3.dp.toPx()), markerHeight),
                    cornerRadius = markerRadius,
                )
            }

            // Playhead needle
            val headX = ((currentSourceMs.toFloat() / totalSrcMs).coerceIn(0f, 1f)) * size.width
            drawRoundRect(
                color = playheadColor,
                topLeft = Offset((headX - 1.5.dp.toPx()).coerceIn(0f, size.width - 3.dp.toPx()), 1.dp.toPx()),
                size = Size(3.dp.toPx(), size.height - 2.dp.toPx()),
                cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
            )
        }
    }
}

/**
 * Transcript-driven text editor:
 * - Tap a kept word to seek playback to its exact timestamp
 * - Tap a deleted word/filler/retake chip to restore it (emits Rust `EditPatch`)
 * - Long-press a kept word to cut it cleanly, or enable quote mode to select spans for the agent
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VideoTranscriptPanel(
    plan: EditPlan,
    filter: TranscriptFilter,
    currentSourceMs: Long,
    audioSkippedReason: String?,
    quotedTokenIds: Set<Int>,
    anchoredTokenIds: Set<Int> = emptySet(),
    onFilterChange: (TranscriptFilter) -> Unit,
    onTokenSeek: (Long) -> Unit,
    onToggleTokenCut: (tokenId: Int, currentlyDeleted: Boolean) -> Unit,
    onToggleQuoteToken: (Int) -> Unit,
    onClearQuotedTokens: () -> Unit,
    onAskAiWithQuotes: () -> Unit,
    onReplaceTerm: (from: String, to: String) -> Unit = { _, _ -> },
    onRestoreFillers: () -> Unit,
    onResetEdits: () -> Unit,
    onOpenAsrConfig: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var quoteMode by remember(plan.planId) { mutableStateOf(false) }
    var editingToken by remember(plan.planId) { mutableStateOf<Token?>(null) }
    val activeTokenId = remember(plan, currentSourceMs) {
        VideoStudioUiLogic.findActiveTokenId(plan, currentSourceMs)
    }
    val hasEstimatedTiming = remember(plan.tokens) { plan.tokens.any { it.text.isNotBlank() && it.timingAccuracy != "observed_word" } }
    val hasReadableTokens = remember(plan.tokens) {
        plan.tokens.any { it.kind != TokenKind.SILENCE && it.text.isNotBlank() }
    }
    val deletedCount = remember(plan.tokens) {
        plan.tokens.count { it.deleted && it.kind != TokenKind.SILENCE && it.text.isNotBlank() }
    }
    val deletedFillerCount = remember(plan.tokens) {
        plan.tokens.count { it.deleted && it.kind == TokenKind.FILLER && it.text.isNotBlank() }
    }
    val visibleTokens = remember(plan.tokens, filter) {
        plan.tokens.filter { token ->
            if (token.kind == TokenKind.SILENCE || token.text.isBlank()) return@filter false
            when (filter) {
                TranscriptFilter.ALL -> true
                TranscriptFilter.DELETED -> token.deleted
            }
        }
    }

    DsCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
    ) {
        // Filter bar + quick actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(TranscriptFilter.ALL, stringResource(R.string.video_transcript_filter_all)),
                    DsSegmentOption(TranscriptFilter.DELETED, stringResource(R.string.video_transcript_filter_deleted, deletedCount)),
                ),
                selected = filter,
                onSelect = onFilterChange,
                size = DsSlidingSelectorSize.Slim,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasReadableTokens) {
                    val activeTok = remember(plan.tokens, activeTokenId) {
                        plan.tokens.firstOrNull { it.id == activeTokenId && !it.deleted && it.text.isNotBlank() }
                    }
                    if (activeTok != null) {
                        DsButton(
                            text = stringResource(R.string.video_transcript_edit_word),
                            onClick = { editingToken = activeTok },
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                    DsButton(
                        text = stringResource(if (quoteMode) R.string.video_transcript_done_quote else R.string.video_transcript_quote),
                        onClick = { quoteMode = !quoteMode },
                        kind = if (quoteMode) DsButtonKind.SECONDARY else DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
                    )
                }
                if (deletedFillerCount > 0) {
                    DsButton(
                        text = stringResource(R.string.video_transcript_restore_fillers),
                        onClick = onRestoreFillers,
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
                    )
                }
                DsButton(
                    text = stringResource(R.string.video_transcript_reset),
                    onClick = onResetEdits,
                    kind = DsButtonKind.TEXT,
                    size = DsButtonSize.COMPACT,
                )
            }
        }

        if (!hasReadableTokens) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(
                    text = audioSkippedReason ?: stringResource(R.string.video_transcript_no_tokens_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.video_transcript_no_tokens_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
                DsButton(
                    text = stringResource(R.string.video_transcript_open_asr),
                    onClick = onOpenAsrConfig,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                )
            }
        } else if (visibleTokens.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.xl),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.video_transcript_no_deleted),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            if (quotedTokenIds.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(DsSquircleShape(AgclioDesign.radii.sm))
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f))
                        .padding(horizontal = AgclioDesign.spacing.sm, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.video_transcript_quoted_count, quotedTokenIds.size),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsButton(
                            text = stringResource(R.string.video_transcript_clear_quotes),
                            onClick = onClearQuotedTokens,
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                        DsButton(
                            text = stringResource(R.string.video_transcript_send_to_agent),
                            onClick = onAskAiWithQuotes,
                            kind = DsButtonKind.PRIMARY,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                }
            }
            val groups = remember(visibleTokens) { visibleTokens.chunked(48) }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                items(groups, key = { group -> group.first().id }) { group ->
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    group.forEach { token ->
                        TranscriptTokenChip(
                            token = token,
                            isActive = token.id == activeTokenId,
                            isQuoted = token.id in quotedTokenIds,
                            isAnchored = token.id in anchoredTokenIds,
                            quoteMode = quoteMode,
                            onSeek = { onTokenSeek(token.startMs) },
                            onToggleCut = { onToggleTokenCut(token.id, token.deleted) },
                            onToggleQuote = { onToggleQuoteToken(token.id) },
                        )
                    }
                }
                }
                item {
                Text(
                    text = stringResource(
                        if (quoteMode) R.string.video_transcript_hint_quote else R.string.video_transcript_hint_normal,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                )
                if (hasEstimatedTiming) Text(stringResource(R.string.video_transcript_estimated_timing_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    editingToken?.let { tok ->
        DsInputDialog(
            title = stringResource(R.string.video_transcript_edit_dialog_title),
            initialValue = tok.text,
            confirmLabel = stringResource(R.string.video_transcript_edit_dialog_confirm),
            dismissLabel = stringResource(R.string.video_transcript_edit_dialog_cancel),
            placeholder = stringResource(R.string.video_transcript_edit_dialog_placeholder),
            maxLength = 40,
            onConfirm = { newText ->
                val cleaned = newText.trim()
                if (cleaned.isNotEmpty() && cleaned != tok.text) {
                    onReplaceTerm(tok.text, cleaned)
                }
                editingToken = null
            },
            onDismiss = { editingToken = null },
        )
    }
}

@Composable
private fun TranscriptTokenChip(
    token: Token,
    isActive: Boolean,
    isQuoted: Boolean,
    isAnchored: Boolean,
    quoteMode: Boolean,
    onSeek: () -> Unit,
    onToggleCut: () -> Unit,
    onToggleQuote: () -> Unit,
) {
    val chipShape = DsSquircleShape(AgclioDesign.radii.sm)
    val bgColor = when {
        isQuoted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
        isActive -> dsSoftSelectedFill()
        token.deleted -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    val borderColor = when {
        isQuoted -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        isAnchored && !token.deleted -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
        else -> Color.Transparent
    }
    val textColor = when {
        isQuoted -> MaterialTheme.colorScheme.onPrimaryContainer
        token.deleted -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.56f)
        isActive -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
    }

    Box(
        modifier = Modifier
            .clip(chipShape)
            .background(bgColor)
            .dsBorder(width = if (isQuoted || (isAnchored && !token.deleted)) 1.dp else 0.dp, color = borderColor, shape = chipShape)
            .dsOpacityPressFeedback()
            .pointerInput(token.id, token.deleted, quoteMode) {
                detectTapGestures(
                    onTap = {
                        when {
                            quoteMode -> onToggleQuote()
                            token.deleted -> onToggleCut()
                            else -> onSeek()
                        }
                    },
                    onLongPress = {
                        if (quoteMode) onToggleQuote() else onToggleCut()
                    },
                )
            }
            .padding(horizontal = 6.dp, vertical = 3.dp),
    ) {
        Text(
            text = token.text,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                textDecoration = if (token.deleted) TextDecoration.LineThrough else TextDecoration.None,
            ),
            color = textColor,
        )
    }
}

