package com.agclio.data.files

import java.io.InputStream
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure container inspection, byte-budget scaling, and vertical tiling rules for image attachments.
 * Kept free of Android framework dependencies so every guard is directly unit-testable on the JVM.
 */
internal object ImageContainerGuard {
    const val HEADER_SNIFF_BYTES = 4096
    const val TILE_ASPECT_THRESHOLD = 3.0f
    const val TILE_MIN_SCALED_WIDTH = 700
    const val TILE_OVERLAP_PX = 100
    const val TILE_MAX_COUNT = 6
    const val ADAPTIVE_MIN_EDGE = 512
    const val ADAPTIVE_MAX_SCALE_ROUNDS = 4
    const val MAX_SOURCE_PIXELS = 100_000_000L
    const val MAX_TILED_TOTAL_BYTES = 7_500_000
    const val MIN_TILE_BUDGET_BYTES = 900_000

    private const val MAX_TIFF_OFFSET = 512L * 1024L * 1024L
    private const val MAX_TIFF_ENTRIES = 65535L

    val SAFE_PASSTHROUGH_MIMES = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
    val ADAPTIVE_JPEG_QUALITIES = intArrayOf(85, 78, 68)

    private val HEIC_BRANDS = setOf("heic", "heix", "hevc", "hevx")
    private val HEIF_BRANDS = setOf("mif1", "msf1", "heif")
    private val AVIF_BRANDS = setOf("avif", "avis")

    data class TileSlice(val top: Int, val bottom: Int)

    /** Sniffs the actual image container from magic bytes; never trusts file extensions or declared MIME. */
    fun sniffMimeType(header: ByteArray, length: Int = header.size): String? {
        val n = min(length, header.size)
        if (n < 2) return null

        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (n >= 8 &&
            header[0] == 0x89.toByte() && header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() && header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() && header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() && header[7] == 0x0A.toByte()
        ) return "image/png"

        // JPEG: FF D8 FF
        if (n >= 3 &&
            header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()
        ) return "image/jpeg"

        // GIF: GIF87a / GIF89a
        if (n >= 6 &&
            header[0] == 'G'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte() &&
            (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
        ) return "image/gif"

        // WebP: RIFF....WEBP
        if (n >= 12 &&
            matchesAscii(header, 0, "RIFF") && matchesAscii(header, 8, "WEBP")
        ) return "image/webp"

        // TIFF (classic 42 & BigTIFF 43, little-endian II & big-endian MM)
        if (n >= 4 && isTiffHeader(header)) return "image/tiff"

        // ISO-BMFF ftyp box (HEIC / HEIF / AVIF), strictly bounded to HEADER_SNIFF_BYTES
        if (n >= 12 && matchesAscii(header, 4, "ftyp")) {
            return sniffIsoBmffBrand(header, n)
        }

        // BMP: BM
        if (header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) return "image/bmp"

        return null
    }

    /**
     * Returns true when a TIFF stream has a non-zero next-IFD pointer after IFD0, indicating multiple pages.
     * Uses strictly forward bounded skips so large TIFF files never need to be buffered in memory.
     */
    fun isMultiPageTiff(stream: InputStream): Boolean {
        val header = ByteArray(8)
        if (!readExact(stream, header, 8)) return false
        val littleEndian = when {
            header[0] == 0x49.toByte() && header[1] == 0x49.toByte() -> true
            header[0] == 0x4D.toByte() && header[1] == 0x4D.toByte() -> false
            else -> return false
        }
        return when (readU16(header, 2, littleEndian)) {
            42 -> isMultiPageClassicTiff(stream, header, littleEndian)
            43 -> isMultiPageBigTiff(stream, header, littleEndian)
            else -> false
        }
    }

    /**
     * Splits tall scrolling screenshots (height/width > 3, height > maxSide, scaled width >= 700 px)
     * into ordered overlapping vertical slices in source pixel coordinates.
     */
    fun computeTileSlices(
        width: Int,
        height: Int,
        maxSide: Int = ImageShrinker.MAX_SIDE,
        aspectThreshold: Float = TILE_ASPECT_THRESHOLD,
        minScaledWidth: Int = TILE_MIN_SCALED_WIDTH,
        overlapPx: Int = TILE_OVERLAP_PX,
        maxTiles: Int = TILE_MAX_COUNT,
    ): List<TileSlice> {
        if (width <= 0 || height <= 0 || maxSide <= 0 || maxTiles <= 1) return emptyList()
        if (height <= maxSide) return emptyList()
        if (height.toFloat() / width.toFloat() <= aspectThreshold) return emptyList()

        val targetWidth = min(width, maxSide)
        if (targetWidth < minScaledWidth) return emptyList()

        val scale = targetWidth.toFloat() / width.toFloat()
        val scaledHeight = (height * scale).roundToInt().coerceAtLeast(1)
        if (scaledHeight <= maxSide) return emptyList()

        val safeOverlap = overlapPx.coerceIn(0, maxSide / 4)
        val stepScaled = (maxSide - safeOverlap).coerceAtLeast(1)
        val rawCount = 1 + (scaledHeight - maxSide + stepScaled - 1) / stepScaled
        if (rawCount <= 1) return emptyList()

        val slices = ArrayList<TileSlice>(min(rawCount, maxTiles))
        if (rawCount <= maxTiles) {
            val sliceSrc = (maxSide / scale).roundToInt().coerceAtLeast(1)
            val stepSrc = (stepScaled / scale).roundToInt().coerceAtLeast(1)
            for (i in 0 until rawCount) {
                val top = (i * stepSrc).coerceAtMost(height - 1)
                val bottom = if (i == rawCount - 1) height else (top + sliceSrc).coerceAtMost(height)
                if (bottom > top) slices.add(TileSlice(top, bottom))
            }
        } else {
            val baseSpan = height / maxTiles
            val halfOverlapSrc = (safeOverlap / scale / 2f).roundToInt()
            for (i in 0 until maxTiles) {
                val top = if (i == 0) 0 else (i * baseSpan - halfOverlapSrc).coerceAtLeast(0)
                val bottom = if (i == maxTiles - 1) height else ((i + 1) * baseSpan + halfOverlapSrc).coerceAtMost(height)
                if (bottom > top) slices.add(TileSlice(top, bottom))
            }
        }
        return if (slices.size > 1) slices else emptyList()
    }

    /** Rejects pathological/decompression-bomb headers before allocating native decode buffers. */
    fun exceedsPixelBudget(width: Int, height: Int, maxPixels: Long = MAX_SOURCE_PIXELS): Boolean {
        if (width <= 0 || height <= 0 || maxPixels <= 0L) return false
        return width.toLong() * height.toLong() > maxPixels
    }

    /** Tightens per-tile raw byte budget when a tall screenshot splits into multiple tiles so total turn payload stays bounded. */
    fun tileByteBudget(tileCount: Int, singleImageMaxBytes: Int = ImageShrinker.MAX_ENCODED_BYTES): Int {
        if (tileCount <= 1) return singleImageMaxBytes
        return (MAX_TILED_TOTAL_BYTES / tileCount).coerceIn(MIN_TILE_BUDGET_BYTES, singleImageMaxBytes)
    }

    /** Computes the next linear downscale factor when an encoded JPEG still exceeds the raw byte budget. */
    fun computeAdaptiveScaleFactor(currentBytes: Int, maxBytes: Int): Float {
        if (currentBytes <= maxBytes || currentBytes <= 0 || maxBytes <= 0) return 1f
        val areaScale = sqrt(maxBytes.toDouble() / currentBytes.toDouble()).toFloat() * 0.9f
        return areaScale.coerceIn(0.45f, 0.92f)
    }

    /** Ensures the filename extension always matches the actual encoded image MIME type. */
    fun nameForMime(original: String, mimeType: String): String {
        val targetExt = when (mimeType.lowercase()) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            else -> return original
        }
        val currentExt = original.substringAfterLast('.', "").lowercase()
        val matches = when (targetExt) {
            "jpg" -> currentExt == "jpg" || currentExt == "jpeg"
            else -> currentExt == targetExt
        }
        if (matches) return original
        val stem = if (original.contains('.')) original.substringBeforeLast('.') else original
        return "$stem.$targetExt"
    }

    /** Formats a deterministic ordered filename for a tiled slice (e.g. "screen_part1.jpg"). */
    fun nameForTile(original: String, mimeType: String, index: Int, total: Int): String {
        val normalized = nameForMime(original, mimeType)
        if (total <= 1) return normalized
        val dot = normalized.lastIndexOf('.')
        return if (dot > 0) {
            "${normalized.substring(0, dot)}_part${index + 1}${normalized.substring(dot)}"
        } else {
            "${normalized}_part${index + 1}"
        }
    }

    private fun isTiffHeader(header: ByteArray): Boolean {
        val le = header[0] == 0x49.toByte() && header[1] == 0x49.toByte() &&
            (header[2] == 0x2A.toByte() || header[2] == 0x2B.toByte()) && header[3] == 0x00.toByte()
        val be = header[0] == 0x4D.toByte() && header[1] == 0x4D.toByte() &&
            header[2] == 0x00.toByte() && (header[3] == 0x2A.toByte() || header[3] == 0x2B.toByte())
        return le || be
    }

    private fun sniffIsoBmffBrand(header: ByteArray, length: Int): String? {
        val rawSize = readU32(header, 0, littleEndian = false)
        val majorOffset: Int
        val compatStart: Int
        val boxEnd: Int
        if (rawSize == 1L) {
            if (length < 20) return null
            majorOffset = 16
            compatStart = 24
            boxEnd = min(length, HEADER_SNIFF_BYTES)
        } else {
            majorOffset = 8
            compatStart = 16
            boxEnd = if (rawSize == 0L) {
                min(length, HEADER_SNIFF_BYTES)
            } else {
                min(length, rawSize.coerceAtMost(HEADER_SNIFF_BYTES.toLong()).toInt())
            }
        }
        if (boxEnd < majorOffset + 4) return null

        var fallbackMime: String? = null
        fun classify(offset: Int): String? {
            if (offset + 4 > boxEnd) return null
            val brand = ascii4(header, offset)
            return when {
                brand in HEIC_BRANDS -> "image/heic"
                brand in AVIF_BRANDS -> "image/avif"
                brand in HEIF_BRANDS -> "image/heif"
                else -> null
            }
        }

        classify(majorOffset)?.let { mime ->
            if (mime != "image/heif") return mime
            fallbackMime = mime
        }
        var pos = compatStart
        while (pos + 4 <= boxEnd) {
            classify(pos)?.let { mime ->
                if (mime != "image/heif") return mime
                if (fallbackMime == null) fallbackMime = mime
            }
            pos += 4
        }
        return fallbackMime
    }

    private fun isMultiPageClassicTiff(stream: InputStream, header: ByteArray, littleEndian: Boolean): Boolean {
        val ifd0Offset = readU32(header, 4, littleEndian)
        if (ifd0Offset < 8L || ifd0Offset > MAX_TIFF_OFFSET) return false
        if (!skipExact(stream, ifd0Offset - 8L)) return false
        val countBuf = ByteArray(2)
        if (!readExact(stream, countBuf, 2)) return false
        val entryCount = readU16(countBuf, 0, littleEndian).toLong()
        if (entryCount > MAX_TIFF_ENTRIES) return false
        if (!skipExact(stream, entryCount * 12L)) return false
        val nextBuf = ByteArray(4)
        if (!readExact(stream, nextBuf, 4)) return false
        return readU32(nextBuf, 0, littleEndian) != 0L
    }

    private fun isMultiPageBigTiff(stream: InputStream, header: ByteArray, littleEndian: Boolean): Boolean {
        val offsetSize = readU16(header, 4, littleEndian)
        val reserved = readU16(header, 6, littleEndian)
        if (offsetSize != 8 || reserved != 0) return false
        val offsetBuf = ByteArray(8)
        if (!readExact(stream, offsetBuf, 8)) return false
        val ifd0Offset = readU64(offsetBuf, 0, littleEndian)
        if (ifd0Offset < 16L || ifd0Offset > MAX_TIFF_OFFSET) return false
        if (!skipExact(stream, ifd0Offset - 16L)) return false
        val countBuf = ByteArray(8)
        if (!readExact(stream, countBuf, 8)) return false
        val entryCount = readU64(countBuf, 0, littleEndian)
        if (entryCount < 0L || entryCount > MAX_TIFF_ENTRIES) return false
        if (!skipExact(stream, entryCount * 20L)) return false
        val nextBuf = ByteArray(8)
        if (!readExact(stream, nextBuf, 8)) return false
        return readU64(nextBuf, 0, littleEndian) != 0L
    }

    private fun matchesAscii(buf: ByteArray, offset: Int, text: String): Boolean {
        for (i in text.indices) {
            if (buf[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun ascii4(buf: ByteArray, offset: Int): String = buildString(4) {
        for (i in 0 until 4) append((buf[offset + i].toInt() and 0xFF).toChar())
    }

    private fun readU16(buf: ByteArray, offset: Int, littleEndian: Boolean): Int {
        val b0 = buf[offset].toInt() and 0xFF
        val b1 = buf[offset + 1].toInt() and 0xFF
        return if (littleEndian) b0 or (b1 shl 8) else (b0 shl 8) or b1
    }

    private fun readU32(buf: ByteArray, offset: Int, littleEndian: Boolean): Long {
        val b0 = (buf[offset].toLong() and 0xFF)
        val b1 = (buf[offset + 1].toLong() and 0xFF)
        val b2 = (buf[offset + 2].toLong() and 0xFF)
        val b3 = (buf[offset + 3].toLong() and 0xFF)
        return if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
    }

    private fun readU64(buf: ByteArray, offset: Int, littleEndian: Boolean): Long {
        var value = 0L
        if (littleEndian) {
            for (i in 0 until 8) value = value or ((buf[offset + i].toLong() and 0xFF) shl (i * 8))
        } else {
            for (i in 0 until 8) value = (value shl 8) or (buf[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun readExact(stream: InputStream, buf: ByteArray, count: Int): Boolean {
        var read = 0
        while (read < count) {
            val n = stream.read(buf, read, count - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun skipExact(stream: InputStream, count: Long): Boolean {
        var remaining = count
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val toRead = min(remaining, scratch.size.toLong()).toInt()
                val n = stream.read(scratch, 0, toRead)
                if (n < 0) return false
                remaining -= n
            }
        }
        return true
    }
}
