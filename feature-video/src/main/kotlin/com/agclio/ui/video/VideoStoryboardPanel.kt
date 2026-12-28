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
import androidx.compose.foundation.lazy.LazyRow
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
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import com.agclio.ui.designsystem.dsSoftSelectedFill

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
                    text = "当前工程尚未生成分镜表",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (shotCards.isNotEmpty()) {
                        "素材池已索引 ${shotCards.size} 个镜头，可由智能体按口播文稿自动排布分镜并逐条确认。"
                    } else {
                        "添加 B-roll 或由智能体扫描素材并按口播文稿排布分镜后，可在此逐条通过、换镜或跳过。"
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
                            text = "正在扫描素材镜头…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        DsButton(
                            text = if (shotCards.isEmpty()) "扫描素材建镜头卡" else "重新扫描镜头",
                            onClick = onIndexAssetPool,
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                        DsButton(
                            text = "让智能体生成分镜表",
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
                        text = shotSheet.title.ifBlank { "分镜确认表" },
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (contactSheetCount > 0) "生效 $activeCount / ${shotSheet.entries.size} 条 · 镜头 ${shotCards.size} · 拼图 ${contactSheetCount} 张" else "生效 $activeCount / ${shotSheet.entries.size} 条 · 素材镜头 ${shotCards.size} 个",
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
                        text = "编译新版本",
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
        ShotEntryStatus.PROPOSED -> "待确认"
        ShotEntryStatus.APPROVED -> "已通过"
        ShotEntryStatus.REPLACED -> "已换镜"
        ShotEntryStatus.SKIPPED -> "已跳过"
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
    val shotLabel = buildString {
        append(if (entry.assetId == PRIMARY_ASSET_ID) "主轨" else entry.assetId)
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
            .background(MaterialTheme.colorScheme.surface.copy(alpha = if (isSkipped) 0.45f else 0.78f))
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
                            text = "词锚定",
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
                label = "通过",
                selected = entry.status == ShotEntryStatus.APPROVED,
                enabled = true,
                onClick = onApprove,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
            UniformShotActionPill(
                label = "换镜头",
                selected = entry.status == ShotEntryStatus.REPLACED,
                enabled = canPickShot,
                onClick = onReplace,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            )
            UniformShotActionPill(
                label = "跳过",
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
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        DsSheetHeader(
            title = "替换镜头",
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
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    item {
                        TagFilterChip(
                            label = "全部",
                            selected = selectedTag == null,
                            onClick = { selectedTag = null },
                        )
                    }
                    items(allTags) { tag ->
                        TagFilterChip(
                            label = tag,
                            selected = selectedTag == tag,
                            onClick = { selectedTag = if (selectedTag == tag) null else tag },
                        )
                    }
                }
            }

            if (filtered.isEmpty()) {
                Text(
                    text = "当前筛选下暂无可选镜头",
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
                            val meta = buildString {
                                card.contactSheetLabel?.takeIf { it.isNotBlank() }?.let {
                                    append(it)
                                    append(" · ")
                                }
                                append(if (card.assetId == PRIMARY_ASSET_ID) "主轨" else card.assetId)
                                when (card.shotKind) {
                                    ShotKind.ACTION -> append(" · 动作")
                                    ShotKind.STATIC_HOLD -> {
                                        val sec = (card.staticSpanMs ?: (card.endMs - card.startMs)) / 1000.0
                                        append(String.format(java.util.Locale.US, " · 静景 %.1fs", sec))
                                    }
                                    ShotKind.DISCARD -> append(" · 废片")
                                    null -> {}
                                }
                                card.shotScale?.takeIf { it != ShotScale.UNKNOWN }?.let { scale ->
                                    append(" · ")
                                    append(
                                        when (scale) {
                                            ShotScale.CLOSE_UP -> "特写"
                                            ShotScale.MEDIUM -> "中景"
                                            ShotScale.WIDE -> "全景"
                                            ShotScale.DETAIL -> "细节"
                                            ShotScale.UNKNOWN -> ""
                                        },
                                    )
                                }
                                if (card.hasEmbeddedText == true) {
                                    append(" · 含字")
                                }
                                if (card.sharpnessScore != null && card.sharpnessScore < 0.25f) {
                                    append(" · 偏糊")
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

@Composable
private fun TagFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = DsSquircleShape(AgclioDesign.radii.sm)
    Box(
        modifier = Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(if (selected) dsSoftSelectedFill() else dsGroupedCardColor())
            .dsRowPressHighlight()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
