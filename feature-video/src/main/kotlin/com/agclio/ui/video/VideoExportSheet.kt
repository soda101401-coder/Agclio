package com.agclio.ui.video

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
import com.agclio.ui.designsystem.DsSheetHeightPolicy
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
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "导出", onDone = if (isExporting) null else dismiss)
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
                    DsSegmentOption(Media3VideoEngine.ExportResolution.SOURCE, "原画质"),
                    DsSegmentOption(Media3VideoEngine.ExportResolution.P1080, "1080p 高清"),
                    DsSegmentOption(Media3VideoEngine.ExportResolution.P720, "720p 轻量"),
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
                    title = "同步导出 SRT 字幕",
                    checked = includeSrt,
                    onCheckedChange = onIncludeSrtChange,
                )
                SheetRowDivider()
                UniformToggleRow(
                    title = "AI 慢动作补帧",
                    checked = interpolate,
                    onCheckedChange = { if (!isExporting) interpolate = it },
                )
                if (interpolate) {
                    Text(
                        text = "仅处理帧率不足的 SDR 慢动作。首次需要时下载约 10.6 MB 模型，视频留在本机，导出耗时会增加。",
                        modifier = Modifier.padding(AgclioDesign.spacing.md),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DsButton(
                text = if (hasIntroCover) {
                    "编辑视频封面（已设首帧）"
                } else {
                    "制作视频封面（存相册 / 写入首帧）"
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
                        label = if (interpolate) "正在准备补帧模型与硬件管线…" else "正在准备硬件管线…",
                        showPercent = false,
                    )
                }
                is Media3VideoEngine.ExportState.Progress -> {
                    DsProgress(
                        progress = exportState.fraction,
                        label = "正在硬件编码导出…",
                        showPercent = true,
                    )
                }
                is Media3VideoEngine.ExportState.Completed -> {
                    DsProgress(
                        progress = 1f,
                        label = "导出完成 · 已核验时长和音视频轨道",
                        tone = DsStatusTone.SUCCESS,
                        showPercent = true,
                    )
                    val qaSummary = buildString {
                        exportState.interpolatedFrames?.let { frames ->
                            append(if (frames == 0) "未生成补帧" else "AI 补帧 $frames 帧")
                        }
                        val q = exportState.quality
                        if (q?.width != null && q.height != null) {
                            if (isNotEmpty()) append(" · ")
                            append("${q.width}×${q.height}")
                        }
                        if (q?.videoFrameCount != null) {
                            if (isNotEmpty()) append(" · ")
                            append("${q.videoFrameCount} 帧")
                        }
                        if (exportState.durationMs > 0L) {
                            if (isNotEmpty()) append(" · ")
                            append(VideoStudioUiLogic.formatShortDuration(exportState.durationMs))
                        }
                        if (exportState.srtFile != null) {
                            if (isNotEmpty()) append(" · ")
                            append("含 SRT")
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
                            text = "保存到相册",
                            onClick = { onSaveToGallery(exportState.outputFile) },
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                        )
                        DsButton(
                            text = "分享视频",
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
                        text = "重试导出",
                        onClick = { onStartExport(interpolate) },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                null -> {
                    DsButton(
                        text = "开始导出",
                        onClick = { onStartExport(interpolate) },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
