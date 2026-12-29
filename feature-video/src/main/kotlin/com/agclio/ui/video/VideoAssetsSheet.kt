package com.agclio.ui.video

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AssetKind
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.EditPlan
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.PRIMARY_ASSET_ID
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.ShotCard
import com.agclio.core.video.ShotKind
import com.agclio.core.video.ShotSamplingMode
import com.agclio.core.video.Token
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight

@Composable
internal fun VideoAssetsSheet(
    plan: EditPlan,
    isAddingAsset: Boolean,
    shotSamplingMode: ShotSamplingMode,
    isIndexingShots: Boolean,
    indexProgressLabel: String? = null,
    isSlicingExport: Boolean,
    shotCards: List<ShotCard>,
    contactSheetCount: Int,
    onSelectSamplingMode: (ShotSamplingMode) -> Unit,
    onIndexAssetPool: () -> Unit,
    onCancelIndexAssetPool: () -> Unit = {},
    onOpenOnlineVoiceover: () -> Unit = {},
    onOpenBuiltinSfx: () -> Unit = {},
    onOpenStickerSheet: () -> Unit = {},
    onOpenBrollSheet: () -> Unit = {},
    onOpenBgmLibrary: () -> Unit = {},
    onImportVoiceover: () -> Unit = {},
    onExportLosslessSlices: () -> Unit,
    onAddVideoAsset: () -> Unit,
    onAddAudioAsset: () -> Unit,
    onAddImageAsset: () -> Unit,
    onReplacePrimaryVideo: () -> Unit,
    onUpdateAudioTrack: (AudioTrackClip) -> Unit = {},
    onRemoveAudioTrack: (String) -> Unit = {},
    onUpdateOverlay: (OverlayItem) -> Unit = {},
    onRemoveOverlay: (String) -> Unit = {},
    onUpdatePipTrack: (PipTrackItem) -> Unit = {},
    onRemovePipTrack: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val secondaryAssets = remember(plan.assets) {
        plan.assets.filter { it.assetId != PRIMARY_ASSET_ID }
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "素材池", onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsButton(
                text = "配音与直接录音（AI 配音 / 麦克风口播）",
                onClick = onOpenOnlineVoiceover,
                kind = DsButtonKind.PRIMARY,
                enabled = !isAddingAsset,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsButton(
                    text = "导入本地配音",
                    onClick = onImportVoiceover,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = "内置音效（18）",
                    onClick = onOpenBuiltinSfx,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsButton(
                    text = "我的 BGM 曲库",
                    onClick = onOpenBgmLibrary,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = "在线贴纸库（26）",
                    onClick = onOpenStickerSheet,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
            }
            DsButton(
                text = "空镜库（B-roll / Pexels / Pixabay）",
                onClick = onOpenBrollSheet,
                kind = DsButtonKind.SECONDARY,
                size = DsButtonSize.COMPACT,
                enabled = !isAddingAsset,
                modifier = Modifier.fillMaxWidth(),
            )
            DsSectionHeader("导入辅助素材")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = "B-roll 视频",
                    onClick = onAddVideoAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = "BGM / 音效",
                    onClick = onAddAudioAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = "贴图 / 图片",
                    onClick = onAddImageAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }

            if (isAddingAsset) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                    Text(
                        text = "正在解析并加入素材池…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            MountedTracksInspectorSection(
                plan = plan,
                onUpdateAudioTrack = onUpdateAudioTrack,
                onRemoveAudioTrack = onRemoveAudioTrack,
                onUpdateOverlay = onUpdateOverlay,
                onRemoveOverlay = onRemoveOverlay,
                onUpdatePipTrack = onUpdatePipTrack,
                onRemovePipTrack = onRemovePipTrack,
            )

            if (secondaryAssets.isNotEmpty()) {
                DsSectionHeader("已挂载素材（${secondaryAssets.size}）")
                DsSettingsGroup(count = secondaryAssets.size) { index ->
                    val asset = secondaryAssets[index]
                    val kindLabel = when (asset.kind) {
                        AssetKind.VIDEO -> "视频"
                        AssetKind.AUDIO -> "音频"
                        AssetKind.IMAGE -> "图片"
                    }
                    val dur = if (asset.probe.durationMs > 0L) {
                        " · ${VideoStudioUiLogic.formatShortDuration(asset.probe.durationMs)}"
                    } else {
                        ""
                    }
                    DsSettingsRow(
                        title = asset.label?.takeIf { it.isNotBlank() } ?: asset.probe.fileName.ifBlank { asset.assetId },
                        subtitle = "${asset.assetId} · $kindLabel$dur",
                        onClick = {},
                        showChevron = false,
                    )
                }
            }

            DsSectionHeader("镜头识别与 3×3 拼图索引")
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(ShotSamplingMode.ECO, "省流"),
                    DsSegmentOption(ShotSamplingMode.AUTO, "自动"),
                    DsSegmentOption(ShotSamplingMode.FINE, "精细"),
                ),
                selected = shotSamplingMode,
                onSelect = onSelectSamplingMode,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )
            val modeDesc = when (shotSamplingMode) {
                ShotSamplingMode.ECO -> "长素材优先，降低抽帧密度，节省视觉 Token"
                ShotSamplingMode.AUTO -> "按时长动态抽帧，自动切分长镜头并剔除模糊帧"
                ShotSamplingMode.FINE -> "0.5 秒高密扫描，适合快切广告与动作卡点"
            }
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsRowPressHighlight()
                        .clickable(
                            enabled = !isIndexingShots,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onIndexAssetPool,
                        )
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = if (isIndexingShots) {
                                indexProgressLabel ?: "正在扫描镜头并合成拼图…"
                            } else {
                                "扫描并生成 3×3 镜头拼图"
                            },
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        val keepCount = remember(shotCards) {
                            shotCards.count { it.shotKind != ShotKind.DISCARD && it.keepForExport != false }
                        }
                        val filteredCount = (shotCards.size - keepCount).coerceAtLeast(0)
                        Text(
                            text = if (shotCards.isNotEmpty() || contactSheetCount > 0) {
                                val filterNote = if (filteredCount > 0) "（过滤 $filteredCount 段废片/重复）" else ""
                                "有效切片 $keepCount 个$filterNote · $contactSheetCount 张 3×3 拼图"
                            } else {
                                modeDesc
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isIndexingShots) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.primary,
                                blockCount = 4,
                            )
                            DsButton(
                                text = "取消",
                                onClick = onCancelIndexAssetPool,
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    } else {
                        Text(
                            text = "扫描",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                val exportableCount = remember(shotCards) {
                    shotCards.count { it.shotKind != ShotKind.DISCARD && it.keepForExport != false }
                }
                if (exportableCount > 0) {
                    SheetRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .dsRowPressHighlight()
                            .clickable(
                                enabled = !isSlicingExport && !isIndexingShots,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onExportLosslessSlices,
                            )
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = if (isSlicingExport) "正在零重编码切出素材…" else "无损批量切出独立素材",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "零画质损失导出 $exportableCount 个有效切片至相册 Movies/AgclioSlices",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isSlicingExport) {
                            DsBlockScanIndicator(
                                color = MaterialTheme.colorScheme.primary,
                                blockCount = 4,
                            )
                        } else {
                            Text(
                                text = "切出",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            DsButton(
                text = "更换主视频",
                onClick = {
                    dismiss()
                    onReplacePrimaryVideo()
                },
                kind = DsButtonKind.TEXT,
                size = DsButtonSize.COMPACT,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
