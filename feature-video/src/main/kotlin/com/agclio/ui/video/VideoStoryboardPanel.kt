package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.PRIMARY_ASSET_ID
import com.agclio.core.video.ShotCard
import com.agclio.core.video.ShotKind
import com.agclio.core.video.ShotScale
import com.agclio.core.video.ShotEntryStatus
import com.agclio.core.video.ShotSheet
import com.agclio.core.video.ShotSheetEntry
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCategoryStrip
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import com.agclio.ui.designsystem.dsSoftSelectedFill
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

/**
 * Reviewable Shot-Sheet checkpoint panel allowing per-sentence approve / replace / skip
 * decisions before compiling into an immutable `EditPlan` version.
 */
@Composable
internal fun VideoStoryboardPanel(
    shotSheet: ShotSheet?,
    shotCards: List<ShotCard>,
    contactSheetCount: Int = 0,
    isApplying: Boolean,
    isIndexingShots: Boolean = false,
    onIndexAssetPool: () -> Unit = {},
    onApproveEntry: (String) -> Unit,
    onSkipEntry: (String) -> Unit,
    onReplaceEntry: (String) -> Unit,
    onSeekOutputMs: (Long) -> Unit,
    onCompileSheet: () -> Unit,
    onAskAiForStoryboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DsCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(AgclioDesign.spacing.md),
    ) {
        if (shotSheet == null || shotSheet.entries.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(
                    text = stringResource(R.string.video_storyboard_empty_title),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (shotCards.isNotEmpty()) {
                        stringResource(R.string.video_storyboard_empty_desc_indexed, shotCards.size)
                    } else {
                        stringResource(R.string.video_storyboard_empty_desc_unindexed)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isIndexingShots) {
                        DsBlockScanIndicator(
                            color = MaterialTheme.colorScheme.primary,
                            blockCount = 4,
                        )
                        Text(
                            text = stringResource(R.string.video_storyboard_scanning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        DsButton(
                            text = if (shotCards.isEmpty()) stringResource(R.string.video_storyboard_scan_build) else stringResource(R.string.video_storyboard_rescan),
                            onClick = onIndexAssetPool,
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                        DsButton(
                            text = stringResource(R.string.video_storyboard_generate_agent),
                            onClick = onAskAiForStoryboard,
                            kind = DsButtonKind.PRIMARY,
                            size = DsButtonSize.COMPACT,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        } else {
            val activeCount = remember(shotSheet.entries) {
                shotSheet.entries.count { it.status != ShotEntryStatus.SKIPPED }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = shotSheet.title.ifBlank { stringResource(R.string.video_storyboard_default_title) },
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (contactSheetCount > 0) stringResource(R.string.video_storyboard_stats_with_sheets, activeCount, shotSheet.entries.size, shotCards.size, contactSheetCount) else stringResource(R.string.video_storyboard_stats_no_sheets, activeCount, shotSheet.entries.size, shotCards.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isApplying) {
                    DsBlockScanIndicator(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        blockCount = 4,
                    )
                } else {
                    DsButton(
                        text = stringResource(R.string.video_storyboard_compile),
                        onClick = onCompileSheet,
                        kind = DsButtonKind.PRIMARY,
                        size = DsButtonSize.COMPACT,
                        enabled = activeCount > 0,
                    )
                }
            }

            val cardMap = remember(shotCards) { shotCards.associateBy { it.shotId } }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                items(shotSheet.entries, key = { it.entryId }) { entry ->
                    ShotSheetEntryCard(
                        entry = entry,
                        matchedCard = entry.shotId?.let { cardMap[it] },
                        canPickShot = shotCards.isNotEmpty(),
                        onSeek = { onSeekOutputMs(entry.outStartMs) },
                        onApprove = { onApproveEntry(entry.entryId) },
                        onReplace = { onReplaceEntry(entry.entryId) },
                        onSkip = { onSkipEntry(entry.entryId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ShotSheetEntryCard(
    entry: ShotSheetEntry,
    matchedCard: ShotCard?,
    canPickShot: Boolean,
    onSeek: () -> Unit,
    onApprove: () -> Unit,
    onReplace: () -> Unit,
    onSkip: () -> Unit,
) {
    val cardShape = DsSquircleShape(AgclioDesign.radii.md)
    val isSkipped = entry.status == ShotEntryStatus.SKIPPED
    val statusLabel = when (entry.status) {
        ShotEntryStatus.PROPOSED -> stringResource(R.string.video_storyboard_status_proposed)
        ShotEntryStatus.APPROVED -> stringResource(R.string.video_storyboard_status_approved)
        ShotEntryStatus.REPLACED -> stringResource(R.string.video_storyboard_status_replaced)
        ShotEntryStatus.SKIPPED -> stringResource(R.string.video_storyboard_status_skipped)
    }
    val statusBg = when (entry.status) {
        ShotEntryStatus.APPROVED, ShotEntryStatus.REPLACED -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
        ShotEntryStatus.SKIPPED -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
        ShotEntryStatus.PROPOSED -> dsSoftSelectedFill()
    }
    val statusFg = when (entry.status) {
        ShotEntryStatus.APPROVED, ShotEntryStatus.REPLACED -> MaterialTheme.colorScheme.onPrimaryContainer
        ShotEntryStatus.SKIPPED -> MaterialTheme.colorScheme.onSurfaceVariant
        ShotEntryStatus.PROPOSED -> MaterialTheme.colorScheme.onSurface
    }

    val rangeText = "${VideoStudioUiLogic.formatTimecode(entry.outStartMs)}–${VideoStudioUiLogic.formatTimecode(entry.outEndMs)}"
    val primaryTrackLabel = stringResource(R.string.video_storyboard_primary_track)
    val shotLabel = buildString {
        append(if (entry.assetId == PRIMARY_ASSET_ID) primaryTrackLabel else entry.assetId)
        val summary = matchedCard?.summary?.takeIf { it.isNotBlank() }
        if (summary != null) {
            append(" · ")
            append(summary)
        } else if (!entry.shotId.isNullOrBlank()) {
            append(" · ")
            append(entry.shotId)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(
                if (isSkipped) MaterialTheme.colorScheme.surfaceContainerLow
                else MaterialTheme.colorScheme.surfaceContainer
            )
            .dsRowPressHighlight()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onSeek,
            )
            .padding(AgclioDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = rangeText,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (entry.wordAnchor != null) {
                    Box(
                        modifier = Modifier
                            .clip(DsSquircleShape(AgclioDesign.radii.sm))
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.video_storyboard_word_anchor),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(DsSquircleShape(AgclioDesign.radii.sm))
                        .background(statusBg)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = statusFg,
                    )
                }
            }
        }

        if (entry.narrationText.isNotBlank()) {
            Text(
                text = entry.narrationText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isSkipped) 0.55f else 0.96f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Text(
            text = shotLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        // Uniform-height sibling action row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            UniformShotActionPill(
                label = stringResource(R.string.video_storyboard_action_approve),
                selected = entry.status == ShotEntryStatus.APPROVED,
                enabled = true,
                onClick = onApprove,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
            UniformShotActionPill(
                label = stringResource(R.string.video_storyboard_action_replace),
                selected = entry.status == ShotEntryStatus.REPLACED,
                enabled = canPickShot,
                onClick = onReplace,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
            UniformShotActionPill(
                label = stringResource(R.string.video_storyboard_action_skip),
                selected = entry.status == ShotEntryStatus.SKIPPED,
                enabled = true,
                onClick = onSkip,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun UniformShotActionPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = DsSquircleShape(AgclioDesign.radii.sm)
    val bg = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
        selected -> dsSoftSelectedFill()
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
    }
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
        selected -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = modifier
            .heightIn(min = 34.dp)
            .clip(shape)
            .background(bg)
            .dsRowPressHighlight()
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
        )
    }
}

/**
 * Bottom sheet for swapping a [ShotSheetEntry] to any indexed [ShotCard] in the footage pool,
 * with tag filtering and uniform card heights.
 */
@Composable
internal fun VideoShotPickerSheet(
    shotCards: List<ShotCard>,
    currentShotId: String?,
    onSelectCard: (ShotCard) -> Unit,
    onDismiss: () -> Unit,
) {
    val allTags = remember(shotCards) {
        shotCards.flatMap { it.tags }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
    }
    var selectedTag by remember { mutableStateOf<String?>(null) }
    val filtered = remember(shotCards, selectedTag) {
        val tag = selectedTag
        if (tag == null) shotCards else shotCards.filter { tag in it.tags }
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
    ) { dismiss ->
        DsSheetHeader(
            title = stringResource(R.string.video_storyboard_replace_title),
            showDefaultClose = true,
            modifier = Modifier.padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.sm,
            ),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (allTags.isNotEmpty()) {
                val allLabel = stringResource(R.string.video_sticker_cat_all)
                val tagOptions = remember(allTags, allLabel) {
                    listOf(DsSegmentOption<String?>(null, allLabel)) +
                        allTags.map { DsSegmentOption<String?>(it, it) }
                }
                DsCategoryStrip(
                    items = tagOptions,
                    selected = selectedTag,
                    onSelect = { tag ->
                        selectedTag = if (tag != null && selectedTag == tag) null else tag
                    },
                    overflowContentDescription = stringResource(R.string.video_storyboard_all_tags),
                )
            }

            if (filtered.isEmpty()) {
                Text(
                    text = stringResource(R.string.video_storyboard_no_matching_shots),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AgclioDesign.spacing.lg),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    items(filtered, key = { it.shotId }) { card ->
                        val isCurrent = card.shotId == currentShotId
                        val shape = DsSquircleShape(AgclioDesign.radii.md)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(if (isCurrent) dsSoftSelectedFill() else dsGroupedCardColor())
                                .dsRowPressHighlight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {
                                        onSelectCard(card)
                                        dismiss()
                                    },
                                )
                                .padding(AgclioDesign.spacing.md),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = card.clipName?.takeIf { it.isNotBlank() } ?: card.summary?.takeIf { it.isNotBlank() } ?: card.shotId,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${VideoStudioUiLogic.formatTimecode(card.startMs)}–${VideoStudioUiLogic.formatTimecode(card.endMs)}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            val primaryTrackLabel = stringResource(R.string.video_storyboard_primary_track)
                            val actionSuffix = stringResource(R.string.video_storyboard_kind_action)
                            val staticFmt = stringResource(R.string.video_storyboard_kind_static_fmt)
                            val discardSuffix = stringResource(R.string.video_storyboard_kind_discard)
                            val scaleLabel = when (card.shotScale) {
                                ShotScale.CLOSE_UP -> stringResource(R.string.video_storyboard_scale_closeup)
                                ShotScale.MEDIUM -> stringResource(R.string.video_storyboard_scale_medium)
                                ShotScale.WIDE -> stringResource(R.string.video_storyboard_scale_wide)
                                ShotScale.DETAIL -> stringResource(R.string.video_storyboard_scale_detail)
                                ShotScale.UNKNOWN, null -> ""
                            }
                            val textSuffix = stringResource(R.string.video_storyboard_tag_text)
                            val blurrySuffix = stringResource(R.string.video_storyboard_tag_blurry)
                            val meta = buildString {
                                card.contactSheetLabel?.takeIf { it.isNotBlank() }?.let {
                                    append(it)
                                    append(" · ")
                                }
                                append(if (card.assetId == PRIMARY_ASSET_ID) primaryTrackLabel else card.assetId)
                                when (card.shotKind) {
                                    ShotKind.ACTION -> append(actionSuffix)
                                    ShotKind.STATIC_HOLD -> {
                                        val sec = (card.staticSpanMs ?: (card.endMs - card.startMs)) / 1000.0
                                        append(String.format(java.util.Locale.US, staticFmt, sec))
                                    }
                                    ShotKind.DISCARD -> append(discardSuffix)
                                    null -> {}
                                }
                                if (scaleLabel.isNotEmpty()) {
                                    append(" · ")
                                    append(scaleLabel)
                                }
                                if (card.hasEmbeddedText == true) {
                                    append(textSuffix)
                                }
                                if (card.sharpnessScore?.let { it < 0.25f } == true) {
                                    append(blurrySuffix)
                                }
                                if (card.tags.isNotEmpty()) {
                                    append(" · ")
                                    append(card.tags.take(4).joinToString(" / "))
                                }
                            }
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
