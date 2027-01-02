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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.agclio.core.video.MediaAsset
import com.agclio.core.video.VideoBridgeClient
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetScrollColumn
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
    onRenameAsset: (String, String?) -> Unit = { _, _ -> },
    onRemoveAsset: (String, Boolean) -> Unit = { _, _ -> },
    assetMemoryEntries: List<VideoBridgeClient.AssetMemoryEntry> = emptyList(),
    isLoadingAssetMemory: Boolean = false,
    onRefreshAssetMemory: () -> Unit = {},
    onDeleteAssetMemoryEntry: (String) -> Unit = {},
    onClearAssetMemory: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val secondaryAssets = remember(plan.assets) {
        plan.assets.filter { it.assetId != PRIMARY_ASSET_ID }
    }
    val assetRefCounts = remember(plan) {
        val counts = mutableMapOf<String, Int>()
        plan.segments.forEach { seg ->
            if (!seg.isPrimaryAsset) counts[seg.assetId] = (counts[seg.assetId] ?: 0) + 1
        }
        plan.audioTracks.forEach { t ->
            counts[t.assetId] = (counts[t.assetId] ?: 0) + 1
        }
        plan.overlays.forEach { o ->
            o.assetId?.takeIf { it.isNotBlank() }?.let { id -> counts[id] = (counts[id] ?: 0) + 1 }
        }
        plan.pipTracks.forEach { p ->
            counts[p.assetId] = (counts[p.assetId] ?: 0) + 1
        }
        counts
    }
    var renamingAsset by remember { mutableStateOf<MediaAsset?>(null) }
    var removingAsset by remember { mutableStateOf<Pair<MediaAsset, Int>?>(null) }
    var showAssetMemorySheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onRefreshAssetMemory()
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
                    val refs = assetRefCounts[asset.assetId] ?: 0
                    val refLabel = if (refs > 0) {
                        stringResource(R.string.video_assets_ref_used_fmt, refs)
                    } else {
                        stringResource(R.string.video_assets_ref_unused)
                    }
                    DsSettingsRow(
                        title = asset.label?.takeIf { it.isNotBlank() } ?: asset.probe.fileName.ifBlank { asset.assetId },
                        subtitle = "$kindLabel$dur · $refLabel",
                        onClick = { renamingAsset = asset },
                        showChevron = false,
                        trailing = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                DsIconButton(
                                    icon = DsRoundedIcons.Edit,
                                    label = stringResource(R.string.video_assets_rename_cd),
                                    enabled = !isAddingAsset,
                                    onClick = { renamingAsset = asset },
                                )
                                DsIconButton(
                                    icon = DsRoundedIcons.Delete,
                                    label = stringResource(R.string.video_assets_remove_cd),
                                    enabled = !isAddingAsset,
                                    onClick = { removingAsset = asset to refs },
                                )
                            }
                        },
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

            DsSectionHeader(stringResource(R.string.video_asset_memory_section))
            DsSettingsGroup(count = 1) {
                DsSettingsRow(
                    title = stringResource(R.string.video_asset_memory_row_title),
                    subtitle = if (assetMemoryEntries.isNotEmpty()) {
                        stringResource(R.string.video_asset_memory_count_fmt, assetMemoryEntries.size)
                    } else {
                        stringResource(R.string.video_asset_memory_empty_short)
                    },
                    icon = DsRoundedIcons.Memory,
                    showChevron = true,
                    onClick = {
                        onRefreshAssetMemory()
                        showAssetMemorySheet = true
                    },
                )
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

    renamingAsset?.let { asset ->
        val currentTitle = asset.label?.takeIf { it.isNotBlank() } ?: asset.probe.fileName.ifBlank { asset.assetId }
        DsInputDialog(
            title = stringResource(R.string.video_assets_rename_title),
            initialValue = currentTitle,
            confirmLabel = stringResource(R.string.video_drafts_save),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            placeholder = stringResource(R.string.video_assets_rename_placeholder),
            maxLength = 80,
            onConfirm = { nextLabel ->
                onRenameAsset(asset.assetId, nextLabel)
                renamingAsset = null
            },
            onDismiss = { renamingAsset = null },
        )
    }

    removingAsset?.let { (asset, refs) ->
        val displayTitle = asset.label?.takeIf { it.isNotBlank() } ?: asset.probe.fileName.ifBlank { asset.assetId }
        DsConfirmDialog(
            title = stringResource(R.string.video_assets_remove_title),
            message = if (refs > 0) {
                stringResource(R.string.video_assets_remove_used_body, displayTitle, refs)
            } else {
                stringResource(R.string.video_assets_remove_unused_body, displayTitle)
            },
            confirmLabel = stringResource(R.string.video_assets_remove_action),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            destructive = true,
            onConfirm = {
                onRemoveAsset(asset.assetId, refs > 0)
                removingAsset = null
            },
            onDismiss = { removingAsset = null },
        )
    }

    if (showAssetMemorySheet) {
        VideoAssetMemorySheet(
            entries = assetMemoryEntries,
            isLoading = isLoadingAssetMemory,
            onDeleteEntry = onDeleteAssetMemoryEntry,
            onClearAll = onClearAssetMemory,
            onDismiss = { showAssetMemorySheet = false },
        )
    }
}

@Composable
private fun VideoAssetMemorySheet(
    entries: List<VideoBridgeClient.AssetMemoryEntry>,
    isLoading: Boolean,
    onDeleteEntry: (String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showClearConfirm by remember { mutableStateOf(false) }

    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.video_asset_memory_row_title),
        subtitle = if (entries.isNotEmpty()) {
            stringResource(R.string.video_asset_memory_count_fmt, entries.size)
        } else {
            stringResource(R.string.video_asset_memory_empty_short)
        },
    ) {
        DsSheetScrollColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            if (isLoading && entries.isEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.lg),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                }
            } else if (entries.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Memory,
                    title = stringResource(R.string.video_asset_memory_empty_title),
                    subtitle = stringResource(R.string.video_asset_memory_empty_subtitle),
                )
            } else {
                DsSettingsGroup(count = entries.size) { index ->
                    val entry = entries[index]
                    val title = entry.fileName.ifBlank { entry.fingerprint.take(16) }
                    val dur = if (entry.durationMs > 0L) {
                        "${VideoStudioUiLogic.formatShortDuration(entry.durationMs)} · "
                    } else {
                        ""
                    }
                    val meta = stringResource(
                        R.string.video_asset_memory_entry_meta_fmt,
                        entry.shots.size,
                        entry.hitCount,
                    )
                    DsSettingsRow(
                        title = title,
                        subtitle = "$dur$meta",
                        onClick = {},
                        showChevron = false,
                        trailing = {
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.video_asset_memory_delete_cd),
                                onClick = { onDeleteEntry(entry.fingerprint) },
                            )
                        },
                    )
                }
                DsDangerRow(
                    label = stringResource(R.string.video_asset_memory_clear_all),
                    icon = DsRoundedIcons.Delete,
                    onClick = { showClearConfirm = true },
                )
            }
        }
    }

    if (showClearConfirm) {
        DsConfirmDialog(
            title = stringResource(R.string.video_asset_memory_clear_title),
            message = stringResource(R.string.video_asset_memory_clear_body, entries.size),
            confirmLabel = stringResource(R.string.video_bgm_delete),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            destructive = true,
            onConfirm = {
                onClearAll()
                showClearConfirm = false
            },
            onDismiss = { showClearConfirm = false },
        )
    }
}
