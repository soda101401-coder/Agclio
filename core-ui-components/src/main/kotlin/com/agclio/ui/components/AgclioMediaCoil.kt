package com.agclio.ui.components

import com.agclio.data.remote.HubMediaResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.decode.DataSource
import coil.decode.DecodeResult
import coil.decode.DecodeUtils
import coil.decode.Decoder
import coil.decode.ImageSource
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.Options
import coil.size.Dimension
import kotlinx.coroutines.runInterruptible
import okio.Buffer
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

private const val AGCLIO_IMAGE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36 Agclio/1.0"

const val AGCLIO_ANIMATED_REPEAT_COUNT_PARAM = "agclio#animated_repeat_count"
private const val HEADER_PEEK_BYTES = 64
private data class ScopedMedia(val source: String)

private fun asSourceString(data: Any): String? = when (data) {
    is String -> data
    is Uri -> data.toString()
    else -> null
}

internal data class ParsedImageDataUri(
    val mimeType: String,
    val base64Payload: String,
)

internal fun parseImageDataUri(raw: String): ParsedImageDataUri? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("data:image/", ignoreCase = true)) return null
    val markerIndex = trimmed.indexOf(";base64,", ignoreCase = true)
    if (markerIndex <= "data:".length) return null
    val mimeType = trimmed
        .substring("data:".length, markerIndex)
        .substringBefore(';')
        .trim()
        .lowercase(Locale.US)
    if (!mimeType.startsWith("image/") || mimeType.length <= "image/".length) return null
    val payload = trimmed.substring(markerIndex + ";base64,".length).trim()
    if (payload.isEmpty()) return null
    return ParsedImageDataUri(mimeType = mimeType, base64Payload = payload)
}

internal fun decodeBase64ImagePayload(payload: String): ByteArray {
    return try {
        Base64.getDecoder().decode(payload.filterNot { it.isWhitespace() })
    } catch (_: IllegalArgumentException) {
        val compact = payload.filterNot { it.isWhitespace() }
        Base64.getUrlDecoder().decode(compact)
    }
}

internal fun isGifHeader(bytes: ByteArray, length: Int = bytes.size): Boolean {
    if (length < 6 || bytes.size < 6) return false
    return bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte()
}

internal fun isAnimatedWebpHeader(bytes: ByteArray, length: Int = bytes.size): Boolean {
    val effectiveLen = minOf(length, bytes.size)
    if (effectiveLen < 16) return false
    val isRiffWebp = bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    if (!isRiffWebp) return false

    // Extended WebP (VP8X): byte 20 bit 1 (0x02) indicates animation.
    val isVp8x = bytes[12] == 'V'.code.toByte() &&
        bytes[13] == 'P'.code.toByte() &&
        bytes[14] == '8'.code.toByte() &&
        bytes[15] == 'X'.code.toByte()
    if (isVp8x && effectiveLen >= 21 && (bytes[20].toInt() and 0x02) != 0) {
        return true
    }

    // Also detect an ANIM chunk FourCC anywhere within the peeked header window.
    var i = 12
    while (i + 3 < effectiveLen) {
        if (bytes[i] == 'A'.code.toByte() &&
            bytes[i + 1] == 'N'.code.toByte() &&
            bytes[i + 2] == 'I'.code.toByte() &&
            bytes[i + 3] == 'M'.code.toByte()
        ) {
            return true
        }
        i++
    }
    return false
}

internal fun isAnimatedImageHeader(bytes: ByteArray, length: Int = bytes.size): Boolean =
    isGifHeader(bytes, length) || isAnimatedWebpHeader(bytes, length)

internal fun detectImageMimeTypeFromHeader(
    header: ByteArray,
    length: Int = header.size,
    source: String = "",
): String {
    val effectiveLen = minOf(length, header.size)
    if (effectiveLen >= 4 &&
        header[0] == 0x89.toByte() &&
        header[1] == 0x50.toByte() &&
        header[2] == 0x4E.toByte() &&
        header[3] == 0x47.toByte()
    ) {
        return "image/png"
    }
    if (effectiveLen >= 3 &&
        header[0] == 0xFF.toByte() &&
        header[1] == 0xD8.toByte() &&
        header[2] == 0xFF.toByte()
    ) {
        return "image/jpeg"
    }
    if (isGifHeader(header, effectiveLen)) {
        return "image/gif"
    }
    if (effectiveLen >= 12 &&
        header[0] == 'R'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() &&
        header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() &&
        header[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    if (effectiveLen >= 4) {
        val start = if (effectiveLen >= 3 &&
            header[0] == 0xEF.toByte() &&
            header[1] == 0xBB.toByte() &&
            header[2] == 0xBF.toByte()
        ) 3 else 0
        val textPrefix = String(header, start, effectiveLen - start, Charsets.UTF_8)
            .trimStart()
            .lowercase(Locale.US)
        if (textPrefix.startsWith("<svg") || (textPrefix.startsWith("<?xml") && textPrefix.contains("<svg"))) {
            return "image/svg+xml"
        }
    }

    parseImageDataUri(source)?.let { return it.mimeType }
    val cleanPath = source.substringBefore('?').substringBefore('#').lowercase(Locale.US)
    return when {
        cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") -> "image/jpeg"
        cleanPath.endsWith(".webp") -> "image/webp"
        cleanPath.endsWith(".gif") -> "image/gif"
        cleanPath.endsWith(".svg") -> "image/svg+xml"
        else -> "image/png"
    }
}

internal fun detectImageMimeType(file: File, source: String = ""): String {
    val header = ByteArray(256)
    val read = runCatching {
        file.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val n = input.read(header, offset, header.size - offset)
                if (n < 0) break
                offset += n
            }
            offset
        }
    }.getOrDefault(0)
    return detectImageMimeTypeFromHeader(header, read, source)
}

internal fun extensionForImageMimeType(mimeType: String): String = when (mimeType.lowercase(Locale.US)) {
    "image/jpeg", "image/jpg" -> ".jpg"
    "image/webp" -> ".webp"
    "image/gif" -> ".gif"
    "image/svg+xml" -> ".svg"
    else -> ".png"
}

/**
 * Decodes `data:image/...;base64,...` URIs off the main thread directly into an Okio [Buffer].
 */
class DataUriFetcher private constructor(
    private val parsed: ParsedImageDataUri,
    private val options: Options,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val bytes = try {
            decodeBase64ImagePayload(parsed.base64Payload)
        } catch (e: IllegalArgumentException) {
            throw IOException("Invalid Base64 image data URI", e)
        }
        val buffer = Buffer().write(bytes)
        return SourceResult(
            source = ImageSource(source = buffer, context = options.context),
            mimeType = parsed.mimeType,
            dataSource = DataSource.MEMORY,
        )
    }

    class Factory : Fetcher.Factory<Any> {
        override fun create(data: Any, options: Options, imageLoader: ImageLoader): Fetcher? {
            val raw = asSourceString(data) ?: return null
            val parsed = parseImageDataUri(raw) ?: return null
            return DataUriFetcher(parsed, options)
        }
    }
}

/**
 * Fetches Agclio-managed, bridge, or custom media sources through [HubMediaResolver] with
 * Coil [coil.disk.DiskCache] backing so repeated loads avoid network and RAM spikes.
 */
class AgclioMediaFetcher private constructor(
    private val source: String,
    private val options: Options,
    private val imageLoader: ImageLoader,
) : Fetcher {

    private fun requireOwner(key: String) {
        if (key != HubMediaResolver.stableDiskCacheKey(source)) throw IOException("Media owner changed")
    }

    @OptIn(ExperimentalCoilApi::class)
    override suspend fun fetch(): FetchResult {
        val diskCache = imageLoader.diskCache
        val diskKey = options.diskCacheKey?.takeIf { it.isNotBlank() }
            ?: HubMediaResolver.stableDiskCacheKey(source)

        requireOwner(diskKey)
        if (options.diskCachePolicy.readEnabled && diskCache != null && diskKey.isNotBlank()) {
            val snapshot = diskCache.openSnapshot(diskKey)
            if (snapshot != null) {
                val mimeType = detectImageMimeType(snapshot.data.toFile(), source)
                return SourceResult(
                    source = ImageSource(
                        file = snapshot.data,
                        fileSystem = diskCache.fileSystem,
                        diskCacheKey = diskKey,
                        closeable = snapshot,
                    ),
                    mimeType = mimeType,
                    dataSource = DataSource.DISK,
                )
            }
        }

        val tempFile = File.createTempFile("agclio-coil-", ".tmp", options.context.cacheDir)
        var handedOffToSource = false
        try {
            val copied = HubMediaResolver.copySourceTo(options.context, source, tempFile)
            requireOwner(diskKey)
            if (!copied || !tempFile.isFile || tempFile.length() <= 0L) {
                throw IOException("Failed to fetch media: ${HubMediaResolver.displayNameOf(source)}")
            }
            val mimeType = detectImageMimeType(tempFile, source)

            if (options.diskCachePolicy.writeEnabled && diskCache != null && diskKey.isNotBlank()) {
                val editor = diskCache.openEditor(diskKey)
                if (editor != null) {
                    var committed = false
                    try {
                        diskCache.fileSystem.sink(editor.data).buffer().use { sink ->
                            tempFile.source().use { fileSource ->
                                sink.writeAll(fileSource)
                            }
                        }
                        requireOwner(diskKey)
                        val snapshot = editor.commitAndOpenSnapshot()
                        committed = true
                        if (snapshot != null) {
                            return SourceResult(
                                source = ImageSource(
                                    file = snapshot.data,
                                    fileSystem = diskCache.fileSystem,
                                    diskCacheKey = diskKey,
                                    closeable = snapshot,
                                ),
                                mimeType = mimeType,
                                dataSource = DataSource.NETWORK,
                            )
                        }
                    } finally {
                        if (!committed) {
                            runCatching { editor.abort() }
                        }
                    }
                }
            }

            handedOffToSource = true
            return SourceResult(
                source = ImageSource(
                    file = tempFile.toOkioPath(),
                    closeable = Closeable { tempFile.delete() },
                ),
                mimeType = mimeType,
                dataSource = DataSource.NETWORK,
            )
        } finally {
            if (!handedOffToSource) {
                tempFile.delete()
            }
        }
    }

    class Factory : Fetcher.Factory<Any> {
        override fun create(data: Any, options: Options, imageLoader: ImageLoader): Fetcher? {
            val raw = (data as? ScopedMedia)?.source ?: return null
            return AgclioMediaFetcher(raw, options, imageLoader)
        }
    }
}

/**
 * Decodes animated GIF and animated WebP streams using Android's native [ImageDecoder]
 * (API 28+, zero extra Gradle dependencies), while leaving static PNG/JPEG/WebP to Coil's
 * default hardware-backed BitmapFactoryDecoder.
 */
class NativeAnimatedImageDecoder(
    private val source: ImageSource,
    private val options: Options,
) : Decoder {

    override suspend fun decode(): DecodeResult = runInterruptible {
        var isSampled = false
        val drawable = source.use { imageSource ->
            val file = imageSource.fileOrNull()?.toFile() ?: imageSource.file().toFile()
            val decoderSource = ImageDecoder.createSource(file)
            ImageDecoder.decodeDrawable(decoderSource) { decoder, info, _ ->
                val srcWidth = info.size.width
                val srcHeight = info.size.height
                val dstWidth = (options.size.width as? Dimension.Pixels)?.px ?: srcWidth
                val dstHeight = (options.size.height as? Dimension.Pixels)?.px ?: srcHeight
                if (srcWidth > 0 && srcHeight > 0 && (srcWidth != dstWidth || srcHeight != dstHeight)) {
                    val multiplier = DecodeUtils.computeSizeMultiplier(
                        srcWidth = srcWidth,
                        srcHeight = srcHeight,
                        dstWidth = dstWidth,
                        dstHeight = dstHeight,
                        scale = options.scale,
                    ).let { if (options.allowInexactSize) it.coerceAtMost(1.0) else it }
                    isSampled = multiplier < 1.0
                    if (isSampled || !options.allowInexactSize) {
                        val targetWidth = (multiplier * srcWidth).roundToInt().coerceAtLeast(1)
                        val targetHeight = (multiplier * srcHeight).roundToInt().coerceAtLeast(1)
                        decoder.setTargetSize(targetWidth, targetHeight)
                    }
                }
                decoder.allocator = if (options.config == Bitmap.Config.HARDWARE) {
                    ImageDecoder.ALLOCATOR_HARDWARE
                } else {
                    ImageDecoder.ALLOCATOR_SOFTWARE
                }
                decoder.memorySizePolicy = if (options.allowRgb565) {
                    ImageDecoder.MEMORY_POLICY_LOW_RAM
                } else {
                    ImageDecoder.MEMORY_POLICY_DEFAULT
                }
                options.colorSpace?.let { decoder.setTargetColorSpace(it) }
                decoder.isUnpremultipliedRequired = !options.premultipliedAlpha
            }
        }
        if (drawable is AnimatedImageDrawable) {
            val requestedRepeat = options.parameters.value<Int>(AGCLIO_ANIMATED_REPEAT_COUNT_PARAM)
            drawable.repeatCount = requestedRepeat ?: AnimatedImageDrawable.REPEAT_INFINITE
        }
        DecodeResult(drawable = drawable, isSampled = isSampled)
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceResult, options: Options, imageLoader: ImageLoader): Decoder? {
            val peek = result.source.source().peek()
            val header = ByteArray(HEADER_PEEK_BYTES)
            var read = 0
            while (read < header.size) {
                val n = peek.read(header, read, header.size - read)
                if (n < 0) break
                read += n
            }
            if (!isAnimatedImageHeader(header, read)) return null
            return NativeAnimatedImageDecoder(result.source, options)
        }
    }
}

/**
 * Builds a pure, stable [ImageRequest] for Agclio media sources without inline listeners
 * so callers can memoize it and observe state via Coil's Composable callbacks.
 */
fun buildAgclioImageRequest(
    context: Context,
    source: String,
    crossfade: Boolean = false,
    retryNonce: Int = 0,
): ImageRequest? {
    val trimmed = source.trim()
    if (trimmed.isBlank()) return null
    val cacheKey = HubMediaResolver.stableDiskCacheKey(trimmed)
    val memoryKey = when {
        cacheKey.isNotBlank() && retryNonce == 0 -> cacheKey
        cacheKey.isNotBlank() -> "$cacheKey#$retryNonce"
        retryNonce > 0 -> "$trimmed#$retryNonce"
        else -> null
    }
    return ImageRequest.Builder(context)
        .data(if (HubMediaResolver.needsCustomFetch(trimmed)) ScopedMedia(trimmed) else trimmed)
        .memoryCacheKey(memoryKey)
        .diskCacheKey(cacheKey.ifBlank { null })
        .crossfade(crossfade)
        .setHeader("User-Agent", AGCLIO_IMAGE_USER_AGENT)
        .diskCachePolicy(if (retryNonce > 0) CachePolicy.WRITE_ONLY else CachePolicy.ENABLED)
        .build()
}
