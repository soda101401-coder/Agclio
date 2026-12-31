package com.agclio.core.video

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Zero-copy SAF (`content://`) media prober.
 *
 * Handles mobile-specific pitfalls:
 * - Reads Display Matrix rotation (`METADATA_KEY_VIDEO_ROTATION`) and swaps display
 *   dimensions for 90°/270° portrait phone footage.
 * - Detects 10-bit HLG / PQ HDR transfer functions (`isHdr`) so export can tone-map cleanly.
 * - Verifies true audio track presence (`hasAudio`) so silent screen recordings never crash.
 */
object SafMediaProber {

    suspend fun probe(context: Context, uri: Uri): MediaProbe = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val retriever = MediaMetadataRetriever()
        var codedWidth = 0
        var codedHeight = 0
        var rotation = 0
        var durationMs = 0L
        var fps = 30f
        var hasAudio = false
        var isHdr = false

        try {
            retriever.setDataSource(appContext, uri)
            codedWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            codedHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            rotation = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0).mod(360)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                .equals("yes", ignoreCase = true)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toFloatOrNull()
                ?.takeIf { it in 10f..240f }
                ?.let { fps = it }
            val transfer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)
                ?.toIntOrNull()
            if (transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                isHdr = true
            }
        } finally {
            runCatching { retriever.release() }
        }

        // Cross-check track formats via MediaExtractor for frame rate, HDR transfer, and audio track.
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(appContext, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        val trackFps = runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }
                            .getOrElse {
                                runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                                    .getOrDefault(fps)
                            }
                        if (trackFps in 10f..240f) fps = trackFps
                    }
                    if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        val tr = runCatching { format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
                        if (tr == MediaFormat.COLOR_TRANSFER_HLG || tr == MediaFormat.COLOR_TRANSFER_ST2084) {
                            isHdr = true
                        }
                    }
                    if (codedWidth == 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        codedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (codedHeight == 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        val swapped = rotation == 90 || rotation == 270
        val displayWidth = if (swapped) codedHeight else codedWidth
        val displayHeight = if (swapped) codedWidth else codedHeight

        val (fileSizeBytes, contentHash) = computeByteFingerprint(appContext, uri)

        MediaProbe(
            durationMs = durationMs,
            width = displayWidth,
            height = displayHeight,
            fps = fps,
            hasAudio = hasAudio,
            isHdr = isHdr,
            rotationDegrees = rotation,
            fileName = queryDisplayName(appContext, uri),
            contentUri = uri.toString(),
            fileSizeBytes = fileSizeBytes,
            contentHash = contentHash,
        )
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "video.mp4"
    }

    /**
     * Computes a fast rename-proof content fingerprint from file size plus head+tail 64 KiB
     * slices (128-bit SHA-256 hex prefix). Takes ~1-3 ms with zero full-file scan.
     */
    private fun computeByteFingerprint(context: Context, uri: Uri): Pair<Long?, String?> {
        val sampleBytes = 65_536
        return runCatching {
            val pfd = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                android.os.ParcelFileDescriptor.open(File(uri.path!!), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                context.contentResolver.openFileDescriptor(uri, "r")
            } ?: return null to null

            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { fis ->
                    val channel = fis.channel
                    val size = channel.size().takeIf { it > 0L } ?: descriptor.statSize.takeIf { it > 0L } ?: return null to null
                    val digest = MessageDigest.getInstance("SHA-256")
                    val sizeBuf = ByteBuffer.allocate(8).putLong(size).array()
                    digest.update(sizeBuf)

                    val headLen = minOf(sampleBytes.toLong(), size).toInt()
                    val buf = ByteBuffer.allocate(headLen)
                    channel.position(0L)
                    while (buf.hasRemaining()) {
                        if (channel.read(buf) <= 0) break
                    }
                    digest.update(buf.array(), 0, buf.position())

                    if (size > sampleBytes) {
                        val tailLen = minOf(sampleBytes.toLong(), size - sampleBytes).toInt()
                        val tailBuf = ByteBuffer.allocate(tailLen)
                        channel.position(size - tailLen)
                        while (tailBuf.hasRemaining()) {
                            if (channel.read(tailBuf) <= 0) break
                        }
                        digest.update(tailBuf.array(), 0, tailBuf.position())
                    }

                    val hashHex = digest.digest().take(16).joinToString("") { "%02x".format(it) }
                    size to hashHex
                }
            }
        }.getOrDefault(null to null)
    }
}
