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
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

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
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_assets_title), onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsButton(
                text = stringResource(R.string.video_assets_voiceover_entry),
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
                    text = stringResource(R.string.video_assets_import_local_vo),
                    onClick = onImportVoiceover,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = stringResource(R.string.video_assets_builtin_sfx),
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
                    text = stringResource(R.string.video_assets_my_bgm),
                    onClick = onOpenBgmLibrary,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = stringResource(R.string.video_assets_online_stickers),
                    onClick = onOpenStickerSheet,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f),
                )
            }
            DsButton(
                text = stringResource(R.string.video_assets_broll_library),
                onClick = onOpenBrollSheet,
                kind = DsButtonKind.SECONDARY,
                size = DsButtonSize.COMPACT,
                enabled = !isAddingAsset,
                modifier = Modifier.fillMaxWidth(),
            )
            DsSectionHeader(stringResource(R.string.video_assets_import_section))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = stringResource(R.string.video_assets_broll_video),
                    onClick = onAddVideoAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = stringResource(R.string.video_assets_bgm_sfx),
                    onClick = onAddAudioAsset,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isAddingAsset,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = stringResource(R.string.video_assets_overlay_image),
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
                        text = stringResource(R.string.video_assets_importing),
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
                DsSectionHeader(stringResource(R.string.video_assets_mounted_section, secondaryAssets.size))
                DsSettingsGroup(count = secondaryAssets.size) { index ->
                    val asset = secondaryAssets[index]
                    val kindLabel = when (asset.kind) {
                        AssetKind.VIDEO -> stringResource(R.string.video_assets_kind_video)
                        AssetKind.AUDIO -> stringResource(R.string.video_assets_kind_audio)
                        AssetKind.IMAGE -> stringResource(R.string.video_assets_kind_image)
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

            DsSectionHeader(stringResource(R.string.video_assets_shot_index_section))
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(ShotSamplingMode.ECO, stringResource(R.string.video_assets_mode_eco)),
                    DsSegmentOption(ShotSamplingMode.AUTO, stringResource(R.string.video_assets_mode_auto)),
                    DsSegmentOption(ShotSamplingMode.FINE, stringResource(R.string.video_assets_mode_fine)),
                ),
                selected = shotSamplingMode,
                onSelect = onSelectSamplingMode,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )
            val modeDesc = when (shotSamplingMode) {
                ShotSamplingMode.ECO -> stringResource(R.string.video_assets_mode_eco_desc)
                ShotSamplingMode.AUTO -> stringResource(R.string.video_assets_mode_auto_desc)
                ShotSamplingMode.FINE -> stringResource(R.string.video_assets_mode_fine_desc)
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
                                indexProgressLabel ?: stringResource(R.string.video_assets_scanning_sheets)
                            } else {
                                stringResource(R.string.video_assets_scan_build_sheets)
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
                                val filterNote = if (filteredCount > 0) stringResource(R.string.video_assets_filter_note_fmt, filteredCount) else ""
                                stringResource(R.string.video_assets_slices_summary_fmt, keepCount, filterNote, contactSheetCount)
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
                                text = stringResource(R.string.video_drafts_cancel),
                                onClick = onCancelIndexAssetPool,
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.video_assets_scan_btn),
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
                                text = if (isSlicingExport) stringResource(R.string.video_assets_slicing_export) else stringResource(R.string.video_assets_lossless_slice_title),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.video_assets_lossless_slice_desc, exportableCount),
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
                                text = stringResource(R.string.video_assets_slice_btn),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            DsButton(
                text = stringResource(R.string.video_assets_replace_primary),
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
