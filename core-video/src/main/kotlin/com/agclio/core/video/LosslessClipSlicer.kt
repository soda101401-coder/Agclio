package com.agclio.core.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Zero-transcode lossless batch video slicer powered by Android's native [MediaExtractor]
 * and [MediaMuxer].
 *
 * Copies original H.264/H.265/AAC bitstream packets directly from SAF `content://` URIs into
 * standalone `.mp4` sub-clips in milliseconds with zero quality loss, preserving source
 * orientation metadata.
 */
object LosslessClipSlicer {
    private const val DEFAULT_BUFFER_BYTES = 1024 * 1024
    private const val MIN_SLICE_DURATION_MS = 300L

    data class BatchSliceResult(
        val exportedCount: Int,
        val failedCount: Int,
        val outputNames: List<String>,
        val savedToGallery: Boolean,
    )

    /**
     * Pure-Kotlin filter selecting exportable [ShotCard]s (excluding discarded waste and
     * explicitly unchecked duplicates).
     */
    fun selectExportableSlices(cards: List<ShotCard>): List<ShotCard> =
        cards.filter { card ->
            card.shotKind != ShotKind.DISCARD &&
                card.keepForExport != false &&
                (card.endMs - card.startMs) >= MIN_SLICE_DURATION_MS
        }.sortedWith(compareBy<ShotCard> { it.assetId }.thenBy { it.startMs })

    /**
     * Pure-Kotlin clean filename builder: e.g. `01_咖啡倒液特写_2.4s.mp4`.
     */
    fun buildSliceFileName(index: Int, card: ShotCard): String {
        val rawTitle = card.clipName?.takeIf { it.isNotBlank() }
            ?: card.summary?.takeIf { it.isNotBlank() }
            ?: card.contactSheetLabel?.takeIf { it.isNotBlank() }
            ?: card.shotId
        val sanitized = rawTitle
            .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
            .trim('_')
            .take(28)
            .ifBlank { "clip" }
        val durSec = ((card.endMs - card.startMs).coerceAtLeast(0L)) / 1000.0
        return String.format(Locale.US, "%02d_%s_%.1fs.mp4", index, sanitized, durSec)
    }

    /**
     * Exports all kept slices from [plan] losslessly to `Movies/AgclioSlices/` (API 29+)
     * or app-private cache on older devices.
     */
    suspend fun exportSlicesToGallery(
        context: Context,
        plan: EditPlan,
        shotCards: List<ShotCard>,
    ): BatchSliceResult = withContext(Dispatchers.IO) {
        val exportable = selectExportableSlices(shotCards)
        if (exportable.isEmpty()) {
            return@withContext BatchSliceResult(0, 0, emptyList(), savedToGallery = false)
        }

        val uriByAsset = buildMap<String, Uri> {
            plan.probe.contentUri?.takeIf { it.isNotBlank() }?.let {
                put(PRIMARY_ASSET_ID, Uri.parse(it))
            }
            for (asset in plan.assets) {
                val u = asset.probe.contentUri?.takeIf { it.isNotBlank() } ?: continue
                put(asset.assetId, Uri.parse(u))
            }
        }

        val stagingDir = File(context.cacheDir, "agclio_slices/${plan.planId}").apply { mkdirs() }
        val exportedNames = mutableListOf<String>()
        var failed = 0
        var savedGallery = false

        exportable.forEachIndexed { idx, card ->
            val sourceUri = uriByAsset[card.assetId]
            if (sourceUri == null) {
                failed += 1
                return@forEachIndexed
            }
            val fileName = buildSliceFileName(idx + 1, card)
            val tempFile = File(stagingDir, fileName)
            val ok = runCatching {
                sliceSingleLossless(
                    context = context,
                    sourceUri = sourceUri,
                    outputFile = tempFile,
                    startMs = card.startMs,
                    endMs = card.endMs,
                )
            }.isSuccess

            if (!ok || !tempFile.exists() || tempFile.length() <= 0L) {
                runCatching { tempFile.delete() }
                failed += 1
                return@forEachIndexed
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val inserted = runCatching {
                    copyFileToMediaStoreMovies(context, tempFile, fileName)
                }.getOrDefault(false)
                if (inserted) {
                    savedGallery = true
                    runCatching { tempFile.delete() }
                }
            }
            exportedNames.add(fileName)
        }

        BatchSliceResult(
            exportedCount = exportedNames.size,
            failedCount = failed,
            outputNames = exportedNames,
            savedToGallery = savedGallery,
        )
    }

    private fun sliceSingleLossless(
        context: Context,
        sourceUri: Uri,
        outputFile: File,
        startMs: Long,
        endMs: Long,
    ) {
        if (outputFile.exists()) outputFile.delete()
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(context, sourceUri, null)
            var videoTrack = -1
            var audioTrack = -1
            var rotation = 0
            var maxInputSize = DEFAULT_BUFFER_BYTES

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrack == -1) {
                    videoTrack = i
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = fmt.getInteger(MediaFormat.KEY_ROTATION)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = maxOf(maxInputSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                } else if (mime.startsWith("audio/") && audioTrack == -1) {
                    audioTrack = i
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = maxOf(maxInputSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }
            require(videoTrack >= 0) { "No video track found for lossless slicing" }

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) {
                muxer.setOrientationHint(rotation)
            }
            val muxVideoTrack = muxer.addTrack(extractor.getTrackFormat(videoTrack))
            val muxAudioTrack = if (audioTrack >= 0) {
                muxer.addTrack(extractor.getTrackFormat(audioTrack))
            } else {
                -1
            }

            extractor.selectTrack(videoTrack)
            if (audioTrack >= 0) extractor.selectTrack(audioTrack)

            val startUs = startMs.coerceAtLeast(0L) * 1_000L
            val endUs = endMs.coerceAtLeast(startMs + MIN_SLICE_DURATION_MS) * 1_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val buffer = ByteBuffer.allocate(maxInputSize)
            val info = MediaCodec.BufferInfo()
            var originPtsUs = -1L
            var writtenVideo = 0
            var lastAudioPtsUs = -1L

            muxer.start()
            muxerStarted = true

            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break

                val sampleTimeUs = extractor.sampleTime
                val trackIdx = extractor.sampleTrackIndex
                if (sampleTimeUs < 0L) break
                if (sampleTimeUs > endUs && trackIdx == videoTrack) break
                if (sampleTimeUs > endUs + 200_000L) {
                    extractor.advance()
                    continue
                }

                if (originPtsUs < 0L) {
                    if (trackIdx != videoTrack) {
                        extractor.advance()
                        continue
                    }
                    originPtsUs = sampleTimeUs
                }

                val targetTrack = when (trackIdx) {
                    videoTrack -> muxVideoTrack
                    audioTrack -> muxAudioTrack
                    else -> -1
                }
                if (targetTrack >= 0) {
                    val normPts = (sampleTimeUs - originPtsUs).coerceAtLeast(0L)
                    // Preserve original B-frame video presentation timestamps (never force monotonic PTS
                    // on reordered video frames, which breaks display order and causes jitter/artifacts).
                    val finalPts = if (trackIdx == videoTrack) {
                        normPts
                    } else {
                        if (normPts <= lastAudioPtsUs) lastAudioPtsUs + 1L else normPts
                    }
                    info.presentationTimeUs = finalPts
                    val extFlags = extractor.sampleFlags
                    var codecFlags = 0
                    if ((extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        (extFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                    ) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                    }
                    info.flags = codecFlags
                    muxer.writeSampleData(targetTrack, buffer, info)
                    if (trackIdx == videoTrack) {
                        writtenVideo += 1
                    } else {
                        lastAudioPtsUs = finalPts
                    }
                }
                extractor.advance()
            }
            require(writtenVideo > 0) { "No video samples written for slice [$startMs, $endMs]" }
        } finally {
            runCatching { extractor.release() }
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
        }
    }

    private fun copyFileToMediaStoreMovies(context: Context, file: File, displayName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/AgclioSlices")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val itemUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            val out = resolver.openOutputStream(itemUri)
            if (out == null) {
                runCatching { resolver.delete(itemUri, null, null) }
                return false
            }
            out.use { stream ->
                file.inputStream().use { input -> input.copyTo(stream) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(itemUri, done, null, null)
            }
            true
        } catch (_: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            false
        }
    }
}
