package com.agclio.data.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Prepares attached images for model input within strict dimension and byte budgets.
 * - Sniffs magic bytes before keeping originals (never trusts spoofed extensions or MIME headers).
 * - Refuses multi-page TIFFs so callers forward them as file references instead of silently dropping pages.
 * - Caps output edges at [MAX_SIDE] (2000 px) and raw encoded payload at [MAX_ENCODED_BYTES] (3.4 MB)
 *   using adaptive JPEG quality steps followed by area-ratio downscaling when needed.
 * - In batch mode ([fromUriBatch] / [fromFileBatch]), splits tall scrolling screenshots into ordered
 *   overlapping vertical tiles so text stays legible instead of being crushed to a tiny width.
 */
object ImageShrinker {
    const val MAX_SIDE = 2000
    const val MAX_ENCODED_BYTES = 3_400_000
    private const val KEEP_BYTES = 3_000_000L

    class Shrunk(val bytes: ByteArray, val mimeType: String)

    private class Input(
        val open: () -> InputStream?,
        val context: Context? = null,
        val uri: Uri? = null,
        val file: File? = null,
    )

    fun fromUri(context: Context, uri: Uri, mimeType: String, size: Long): Shrunk? =
        shrinkBatch(
            Input({ context.contentResolver.openInputStream(uri) }, context = context, uri = uri),
            mimeType,
            size,
            allowTiling = false,
        ).firstOrNull()

    fun fromFile(file: File, mimeType: String): Shrunk? =
        shrinkBatch(Input({ file.inputStream() }, file = file), mimeType, file.length(), allowTiling = false).firstOrNull()

    fun fromUriBatch(context: Context, uri: Uri, mimeType: String, size: Long): List<Shrunk> =
        shrinkBatch(
            Input({ context.contentResolver.openInputStream(uri) }, context = context, uri = uri),
            mimeType,
            size,
            allowTiling = true,
        )

    fun fromFileBatch(file: File, mimeType: String): List<Shrunk> =
        shrinkBatch(Input({ file.inputStream() }, file = file), mimeType, file.length(), allowTiling = true)

    /** Encodes an already-decoded bitmap (e.g. annotated screenshot) under the same byte-budget loop; caller retains ownership. */
    fun fromBitmap(bitmap: Bitmap, maxBytes: Int = MAX_ENCODED_BYTES): Shrunk =
        Shrunk(encodeWithinBudget(bitmap, maxBytes), "image/jpeg")

    private fun shrinkBatch(input: Input, mimeType: String, size: Long, allowTiling: Boolean): List<Shrunk> {
        val header = sniffHeader(input)
        val sniffedMime = header?.let { ImageContainerGuard.sniffMimeType(it) }

        if (sniffedMime == "image/tiff" || mimeType.equals("image/tiff", ignoreCase = true)) {
            val multiPage = runCatching {
                input.open()?.use { ImageContainerGuard.isMultiPageTiff(it) } == true
            }.getOrDefault(false)
            if (multiPage) return emptyList()
        }

        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            runCatching { input.open()?.use { BitmapFactory.decodeStream(it, null, this) } }
        }
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (ImageContainerGuard.exceedsPixelBudget(w, h)) return emptyList()

        val nonNormalOrientation = hasNonNormalExifOrientation(input, sniffedMime)

        // Only pass through original bytes when magic-byte-verified, upright, within 2000 px, and within KEEP_BYTES.
        val passthroughMime = sniffedMime?.takeIf {
            !nonNormalOrientation &&
                it in ImageContainerGuard.SAFE_PASSTHROUGH_MIMES &&
                w in 1..MAX_SIDE && h in 1..MAX_SIDE &&
                (size in 1..KEEP_BYTES || size <= 0L)
        }
        if (passthroughMime != null) {
            val bytes = readBoundedBytes(input, KEEP_BYTES.toInt())
            if (bytes != null && bytes.isNotEmpty() && bytes.size <= MAX_ENCODED_BYTES) {
                return listOf(Shrunk(bytes, passthroughMime))
            }
        }

        if (allowTiling && !nonNormalOrientation && w > 0 && h > 0) {
            val slices = ImageContainerGuard.computeTileSlices(w, h, MAX_SIDE)
            if (slices.size > 1) {
                val tiled = decodeTiled(input, w, slices)
                if (tiled.isNotEmpty()) return tiled
            }
        }

        val bitmap = (if (Build.VERSION.SDK_INT >= 28) decodeScaled(input) else decodeSampled(input, w, h))
            ?: return emptyList()
        return try {
            listOf(Shrunk(encodeWithinBudget(bitmap), "image/jpeg"))
        } finally {
            bitmap.recycle()
        }
    }

    private fun sniffHeader(input: Input): ByteArray? = runCatching {
        input.open()?.use { stream ->
            val buf = ByteArray(ImageContainerGuard.HEADER_SNIFF_BYTES)
            var total = 0
            while (total < buf.size) {
                val n = stream.read(buf, total, buf.size - total)
                if (n < 0) break
                total += n
            }
            if (total > 0) buf.copyOf(total) else null
        }
    }.getOrNull()

    private fun hasNonNormalExifOrientation(input: Input, sniffedMime: String?): Boolean {
        if (sniffedMime != "image/jpeg" && sniffedMime != "image/webp" &&
            sniffedMime != "image/heic" && sniffedMime != "image/heif"
        ) return false
        return runCatching {
            input.open()?.use { stream ->
                val orientation = ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
                orientation != ExifInterface.ORIENTATION_NORMAL && orientation != ExifInterface.ORIENTATION_UNDEFINED
            } ?: false
        }.getOrDefault(false)
    }

    private fun readBoundedBytes(input: Input, maxBytes: Int): ByteArray? = runCatching {
        input.open()?.use { stream ->
            val out = ByteArrayOutputStream(min(maxBytes, 64 * 1024))
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(chunk)
                if (n < 0) break
                total += n
                if (total > maxBytes) return@use null
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()

    /** Decodes tall screenshots one vertical slice at a time via BitmapRegionDecoder to keep peak RAM low. */
    private fun decodeTiled(
        input: Input,
        width: Int,
        slices: List<ImageContainerGuard.TileSlice>,
    ): List<Shrunk> {
        val decoder = runCatching {
            input.open()?.use { openRegionDecoder(it) }
        }.getOrNull() ?: return emptyList()

        val perTileBudget = ImageContainerGuard.tileByteBudget(slices.size, MAX_ENCODED_BYTES)
        return try {
            val results = ArrayList<Shrunk>(slices.size)
            for (slice in slices) {
                val sliceH = slice.bottom - slice.top
                if (sliceH <= 0) continue
                var sample = 1
                val sliceBig = max(width, sliceH)
                while (sliceBig / (sample * 2) >= MAX_SIDE) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val region = runCatching {
                    decoder.decodeRegion(Rect(0, slice.top, width, slice.bottom), opts)
                }.getOrNull() ?: return emptyList()
                val fitted = fitMaxSide(region)
                val bytes = try {
                    encodeWithinBudget(fitted, perTileBudget)
                } finally {
                    fitted.recycle()
                }
                results.add(Shrunk(bytes, "image/jpeg"))
            }
            results
        } finally {
            runCatching { decoder.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    private fun openRegionDecoder(stream: InputStream): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(stream)
        else BitmapRegionDecoder.newInstance(stream, false)

    /** Android 9+: decodes straight to the target size (also HEIC), turned the right way up. */
    @RequiresApi(28)
    private fun decodeScaled(input: Input): Bitmap? {
        val source = when {
            input.uri != null && input.context != null -> ImageDecoder.createSource(input.context.contentResolver, input.uri)
            input.file != null -> ImageDecoder.createSource(input.file)
            else -> return null
        }
        return runCatching {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val w = info.size.width
                val h = info.size.height
                check(!ImageContainerGuard.exceedsPixelBudget(w, h)) { "Image exceeds pixel budget" }
                val scale = minOf(1f, MAX_SIDE.toFloat() / max(w, h))
                if (scale < 1f) {
                    decoder.setTargetSize(max(1, (w * scale).roundToInt()), max(1, (h * scale).roundToInt()))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }.getOrNull()
    }

    /** Older Android: decodes every 2nd/4th/… pixel first, then scales the rest of the way. */
    private fun decodeSampled(input: Input, w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (max(w, h) / (sample * 2) >= MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = runCatching { input.open()?.use { BitmapFactory.decodeStream(it, null, opts) } }.getOrNull()
            ?: return null
        return fitMaxSide(decoded)
    }

    private fun fitMaxSide(bitmap: Bitmap): Bitmap {
        val big = max(bitmap.width, bitmap.height)
        if (big <= MAX_SIDE) return bitmap
        val scale = MAX_SIDE.toFloat() / big
        val scaled = try {
            Bitmap.createScaledBitmap(
                bitmap,
                max(1, (bitmap.width * scale).roundToInt()),
                max(1, (bitmap.height * scale).roundToInt()),
                true,
            )
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    /**
     * Encodes to JPEG within [MAX_ENCODED_BYTES]: tries quality steps first, then area-ratio downscales
     * until the encoded payload fits safely under downstream provider inline limits.
     */
    private fun encodeWithinBudget(source: Bitmap, maxBytes: Int = MAX_ENCODED_BYTES): ByteArray {
        val opaque = flattenAlpha(source)
        var working: Bitmap = opaque
        try {
            var bestBytes = compressJpeg(working, ImageContainerGuard.ADAPTIVE_JPEG_QUALITIES[0])
            if (bestBytes.size <= maxBytes) return bestBytes

            for (i in 1 until ImageContainerGuard.ADAPTIVE_JPEG_QUALITIES.size) {
                val candidate = compressJpeg(working, ImageContainerGuard.ADAPTIVE_JPEG_QUALITIES[i])
                if (candidate.size < bestBytes.size) bestBytes = candidate
                if (bestBytes.size <= maxBytes) return bestBytes
            }

            val lowestQuality = ImageContainerGuard.ADAPTIVE_JPEG_QUALITIES.last()
            repeat(ImageContainerGuard.ADAPTIVE_MAX_SCALE_ROUNDS) {
                val currentBig = max(working.width, working.height)
                if (currentBig <= ImageContainerGuard.ADAPTIVE_MIN_EDGE) return bestBytes
                val rawFactor = ImageContainerGuard.computeAdaptiveScaleFactor(bestBytes.size, maxBytes)
                val factor = max(rawFactor, ImageContainerGuard.ADAPTIVE_MIN_EDGE.toFloat() / currentBig.toFloat())
                val nextW = max(1, (working.width * factor).roundToInt())
                val nextH = max(1, (working.height * factor).roundToInt())
                if (nextW == working.width && nextH == working.height) return bestBytes

                val scaled = Bitmap.createScaledBitmap(working, nextW, nextH, true)
                if (working !== source && working !== scaled) working.recycle()
                working = scaled

                val candidate = compressJpeg(working, lowestQuality)
                if (candidate.size < bestBytes.size) bestBytes = candidate
                if (bestBytes.size <= maxBytes) return bestBytes
            }
            return bestBytes
        } finally {
            if (working !== source) working.recycle()
        }
    }

    /** JPEG has no transparency: transparent parts become white instead of black. */
    private fun flattenAlpha(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        return Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply {
                drawColor(Color.WHITE)
                drawBitmap(bitmap, 0f, 0f, null)
            }
        }
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }

    /** The name the model gets: extension always matches the actual encoded MIME type. */
    fun nameFor(original: String, shrunk: Shrunk): String =
        ImageContainerGuard.nameForMime(original, shrunk.mimeType)

    /** Ordered tile name when a tall screenshot is split into multiple vertical parts. */
    fun nameForTile(original: String, shrunk: Shrunk, index: Int, total: Int): String =
        ImageContainerGuard.nameForTile(original, shrunk.mimeType, index, total)
}
