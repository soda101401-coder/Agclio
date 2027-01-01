package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agclio.core.video.Media3VideoEngine
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsGroupedCardColor
import java.io.File

@Composable
internal fun VideoExportSheet(
    resolution: Media3VideoEngine.ExportResolution,
    includeSrt: Boolean,
    exportState: Media3VideoEngine.ExportState?,
    savedMessage: String?,
    hasIntroCover: Boolean = false,
    onOpenCoverSheet: () -> Unit = {},
    onResolutionChange: (Media3VideoEngine.ExportResolution) -> Unit,
    onIncludeSrtChange: (Boolean) -> Unit,
    onStartExport: (Boolean) -> Unit,
    onSaveToGallery: (File) -> Unit,
    onShareFile: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    var interpolate by remember { mutableStateOf(false) }
    val isExporting = exportState is Media3VideoEngine.ExportState.Preparing ||
        exportState is Media3VideoEngine.ExportState.Progress

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        dismissible = !isExporting,
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_studio_export), onDone = if (isExporting) null else dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(Media3VideoEngine.ExportResolution.SOURCE, stringResource(R.string.video_export_res_source)),
                    DsSegmentOption(Media3VideoEngine.ExportResolution.P1080, stringResource(R.string.video_export_res_1080p)),
                    DsSegmentOption(Media3VideoEngine.ExportResolution.P720, stringResource(R.string.video_export_res_720p)),
                ),
                selected = resolution,
                onSelect = onResolutionChange,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
            )

            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                UniformToggleRow(
                    title = stringResource(R.string.video_export_include_srt),
                    checked = includeSrt,
                    onCheckedChange = onIncludeSrtChange,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = stringResource(R.string.video_export_ai_interpolate),
                    checked = interpolate,
                    onCheckedChange = { if (!isExporting) interpolate = it },
                )
                if (interpolate) {
                    Text(
                        text = stringResource(R.string.video_export_ai_interpolate_hint),
                        modifier = Modifier.padding(AgclioDesign.spacing.md),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DsButton(
                text = if (hasIntroCover) {
                    stringResource(R.string.video_export_cover_edit)
                } else {
                    stringResource(R.string.video_export_cover_create)
                },
                onClick = onOpenCoverSheet,
                enabled = !isExporting,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth(),
            )

            when (exportState) {
                is Media3VideoEngine.ExportState.Preparing -> {
                    DsProgress(
                        progress = 0f,
                        label = if (interpolate) stringResource(R.string.video_export_preparing_with_interp) else stringResource(R.string.video_export_preparing),
                        showPercent = false,
                    )
                }
                is Media3VideoEngine.ExportState.Progress -> {
                    DsProgress(
                        progress = exportState.fraction,
                        label = stringResource(R.string.video_export_encoding),
                        showPercent = true,
                    )
                }
                is Media3VideoEngine.ExportState.Completed -> {
                    DsProgress(
                        progress = 1f,
                        label = stringResource(R.string.video_export_completed),
                        tone = DsStatusTone.SUCCESS,
                        showPercent = true,
                    )
                    val qaSummary = buildString {
                        exportState.interpolatedFrames?.let { frames ->
                            append(if (frames == 0) stringResource(R.string.video_export_no_interpolated_frames) else stringResource(R.string.video_export_interpolated_frames, frames))
                        }
                        val q = exportState.quality
                        if (q?.width != null && q.height != null) {
                            if (isNotEmpty()) append(" · ")
                            append("${q.width}×${q.height}")
                        }
                        val frameCount = q?.videoFrameCount
                        if (frameCount != null) {
                            if (isNotEmpty()) append(" · ")
                            append(stringResource(R.string.video_export_frame_count, frameCount))
                        }
                        if (exportState.durationMs > 0L) {
                            if (isNotEmpty()) append(" · ")
                            append(VideoStudioUiLogic.formatShortDuration(exportState.durationMs))
                        }
                        if (exportState.srtFile != null) {
                            if (isNotEmpty()) append(" · ")
                            append(stringResource(R.string.video_export_with_srt))
                        }
                        exportState.qa?.warnings.orEmpty().forEach { append("\n").append(it) }
                    }
                    if (qaSummary.isNotBlank()) {
                        Text(
                            text = qaSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!savedMessage.isNullOrBlank()) {
                        Text(
                            text = savedMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsButton(
                            text = stringResource(R.string.video_export_save_to_gallery),
                            onClick = { onSaveToGallery(exportState.outputFile) },
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                        )
                        DsButton(
                            text = stringResource(R.string.video_studio_share_video),
                            onClick = { onShareFile(exportState.outputFile) },
                            kind = DsButtonKind.PRIMARY,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is Media3VideoEngine.ExportState.Failed -> {
                    Text(
                        text = exportState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    DsButton(
                        text = stringResource(R.string.video_export_retry),
                        onClick = { onStartExport(interpolate) },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                null -> {
                    DsButton(
                        text = stringResource(R.string.video_export_start),
                        onClick = { onStartExport(interpolate) },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
