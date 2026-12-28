package com.agclio.core.video

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportResult
import org.json.JSONObject

/** Real output media facts from Transformer, not the requested settings or the planned duration. */
data class VideoExportQuality(
    val videoMimeType: String?,
    val audioMimeType: String?,
    val width: Int?,
    val height: Int?,
    val averageVideoBitrate: Int?,
    val averageAudioBitrate: Int?,
    val videoFrameCount: Int?,
    val videoEncoderName: String?,
    val audioEncoderName: String?,
    val videoConversionProcess: Int,
    val audioConversionProcess: Int,
    val optimizationResult: Int,
    val colorTransfer: Int?,
    val colorSpace: Int?,
    val colorRange: Int?,
) {
    internal fun receipt(): JSONObject = JSONObject()
        .put("videoMimeType", videoMimeType).put("audioMimeType", audioMimeType)
        .put("width", width).put("height", height)
        .put("averageVideoBitrate", averageVideoBitrate).put("averageAudioBitrate", averageAudioBitrate)
        .put("videoFrameCount", videoFrameCount).put("videoEncoderName", videoEncoderName)
        .put("audioEncoderName", audioEncoderName).put("videoConversionProcess", videoConversionProcess)
        .put("audioConversionProcess", audioConversionProcess).put("optimizationResult", optimizationResult)
        .put("colorTransfer", colorTransfer).put("colorSpace", colorSpace).put("colorRange", colorRange)

    companion object {
        @OptIn(UnstableApi::class)
        internal fun from(result: ExportResult): VideoExportQuality = VideoExportQuality(
            result.videoMimeType, result.audioMimeType, result.width.takeIf { it > 0 },
            result.height.takeIf { it > 0 }, result.averageVideoBitrate.takeIf { it > 0 },
            result.averageAudioBitrate.takeIf { it > 0 }, result.videoFrameCount.takeIf { it > 0 },
            result.videoEncoderName, result.audioEncoderName, result.videoConversionProcess,
            result.audioConversionProcess, result.optimizationResult,
            result.colorInfo?.colorTransfer?.takeIf { it >= 0 },
            result.colorInfo?.colorSpace?.takeIf { it >= 0 },
            result.colorInfo?.colorRange?.takeIf { it >= 0 },
        )
    }
}
