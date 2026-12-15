package ai.antigem.ui.components

import ai.antigem.data.files.FileExplorerApi
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.remote.HubMediaResolver
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import java.io.IOException
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.File
import java.util.Base64

data class ParsedAudioDataUri(
    val mimeType: String,
    val base64Payload: String
)

/**
 * Parses a `data:audio/<subtype>[;params];base64,<payload>` URI into its normalized MIME type
 * and raw Base64 payload, or returns null if [source] is not a valid Base64 audio data URI.
 */
fun parseAudioDataUri(source: String): ParsedAudioDataUri? {
    val trimmed = source.trim()
    if (!trimmed.startsWith("data:", ignoreCase = true)) return null
    val commaIdx = trimmed.indexOf(',')
    if (commaIdx <= 5) return null
    val header = trimmed.substring(5, commaIdx)
    val payload = trimmed.substring(commaIdx + 1).trim()
    if (payload.isEmpty()) return null

    val segments = header.split(';').map { it.trim() }.filter { it.isNotEmpty() }
    if (segments.size < 2) return null
    val mimeType = segments.first().lowercase()
    if (!mimeType.startsWith("audio/") || mimeType.length <= "audio/".length) return null
    val hasBase64 = segments.drop(1).any { it.equals("base64", ignoreCase = true) }
    if (!hasBase64) return null

    return ParsedAudioDataUri(mimeType = mimeType, base64Payload = payload)
}

/**
 * Decodes a standard or line-wrapped MIME Base64 audio payload into raw bytes.
 */
fun decodeBase64AudioPayload(base64Payload: String): ByteArray =
    Base64.getMimeDecoder().decode(base64Payload)

/**
 * Sniffs common audio container/codec MIME types from leading magic bytes.
 */
fun detectAudioMimeTypeFromHeader(bytes: ByteArray): String? {
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
        bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()
    ) {
        return "audio/wav"
    }
    if (bytes.size >= 4 &&
        bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() &&
        bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()
    ) {
        return "audio/ogg"
    }
    if (bytes.size >= 4 &&
        bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
        bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()
    ) {
        return "audio/flac"
    }
    if (bytes.size >= 5 &&
        bytes[0] == '#'.code.toByte() && bytes[1] == '!'.code.toByte() &&
        bytes[2] == 'A'.code.toByte() && bytes[3] == 'M'.code.toByte() &&
        bytes[4] == 'R'.code.toByte()
    ) {
        return "audio/amr"
    }
    if (bytes.size >= 3 &&
        bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
        bytes[2] == '3'.code.toByte()
    ) {
        return "audio/mpeg"
    }
    if (bytes.size >= 12 &&
        bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
    ) {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII)
        if (brand == "M4A " || brand == "M4B " || brand == "M4P ") {
            return "audio/mp4"
        }
    }
    if (bytes.size >= 2) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 == 0xFF && (b1 and 0xF6) == 0xF0) {
            return "audio/aac"
        }
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0 && (b1 and 0x06) != 0) {
            return "audio/mpeg"
        }
    }
    return null
}

/**
 * Sniffs common video container MIME types from leading magic bytes.
 */
fun detectVideoMimeTypeFromHeader(bytes: ByteArray): String? {
    if (bytes.size >= 12 &&
        bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
    ) {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII)
        return when {
            brand == "M4A " || brand == "M4B " || brand == "M4P " -> null
            brand == "qt  " -> "video/quicktime"
            brand.startsWith("3gp", ignoreCase = true) || brand.startsWith("3g2", ignoreCase = true) -> "video/3gpp"
            else -> "video/mp4"
        }
    }
    if (bytes.size >= 4 &&
        (bytes[0].toInt() and 0xFF) == 0x1A &&
        (bytes[1].toInt() and 0xFF) == 0x45 &&
        (bytes[2].toInt() and 0xFF) == 0xDF &&
        (bytes[3].toInt() and 0xFF) == 0xA3
    ) {
        val probeLen = minOf(bytes.size, 64)
        val ascii = String(bytes, 0, probeLen, Charsets.ISO_8859_1)
        return if (ascii.contains("webm", ignoreCase = true)) "video/webm" else "video/x-matroska"
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'A'.code.toByte() && bytes[9] == 'V'.code.toByte() &&
        bytes[10] == 'I'.code.toByte() && bytes[11] == ' '.code.toByte()
    ) {
        return "video/x-msvideo"
    }
    if (bytes.size >= 3 &&
        bytes[0] == 'F'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
        bytes[2] == 'V'.code.toByte()
    ) {
        return "video/x-flv"
    }
    if (bytes.size >= 189 && bytes[0] == 0x47.toByte() && bytes[188] == 0x47.toByte()) {
        return "video/mp2t"
    }
    return null
}

/**
 * Returns a canonical file extension (including leading dot) for a media MIME type.
 */
fun extensionForMediaMimeType(mimeType: String?): String = when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
    "audio/mpeg", "audio/mp3" -> ".mp3"
    "audio/mp4", "audio/x-m4a", "audio/m4a" -> ".m4a"
    "audio/ogg", "audio/opus" -> ".ogg"
    "audio/wav", "audio/x-wav", "audio/wave" -> ".wav"
    "audio/flac", "audio/x-flac" -> ".flac"
    "audio/aac" -> ".aac"
    "audio/amr" -> ".amr"
    "audio/webm" -> ".webm"
    "video/mp4" -> ".mp4"
    "video/webm" -> ".webm"
    "video/quicktime" -> ".mov"
    "video/x-matroska" -> ".mkv"
    "video/x-msvideo" -> ".avi"
    "video/3gpp" -> ".3gp"
    "video/x-flv" -> ".flv"
    "video/mp2t" -> ".ts"
    "application/vnd.apple.mpegurl", "application/x-mpegurl" -> ".m3u8"
    else -> ".bin"
}

/**
 * Unified Jetpack Media3 playback engine for Agclio audio and video playback.
 *
 * Routes bridge URLs through [FileExplorerApi.transferClient] (so local Rust routing and bridge auth
 * headers apply automatically) and public HTTP/HTTPS URLs through a shared external OkHttp client,
 * backed by a process-wide 256 MB LRU [SimpleCache].
 */
@OptIn(UnstableApi::class)
object AgclioMedia3 {
    private const val CACHE_DIR_NAME = "media3_cache"
    private const val MAX_CACHE_BYTES = 256L * 1024L * 1024L
    private const val COPY_BUFFER_BYTES = 64 * 1024

    private val cacheLock = Any()

    @Volatile
    private var cacheInstance: SimpleCache? = null

    private val externalClient by lazy {
        SharedHttpClient.root.newBuilder().build()
    }

    @OptIn(UnstableApi::class)
    fun simpleCache(context: Context): SimpleCache {
        cacheInstance?.let { return it }
        return synchronized(cacheLock) {
            cacheInstance?.let { return it }
            val appContext = context.applicationContext
            val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
            SimpleCache(
                cacheDir,
                LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
                StandaloneDatabaseProvider(appContext)
            ).also { cacheInstance = it }
        }
    }

    /** Returns true when [source] points to an HLS playlist (`.m3u8` before `?` or `#`). */
    fun isHlsSource(source: String): Boolean =
        source.trim().substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

    /** Returns the stable disk cache key for [source], delegating to [HubMediaResolver.stableDiskCacheKey]. */
    fun cacheKeyFor(source: String): String = HubMediaResolver.stableDiskCacheKey(source)

    /** Builds a configured [ExoPlayer] with proper audio focus and becoming-noisy handling. */
    fun buildExoPlayer(context: Context, isAudioOnly: Boolean = false): ExoPlayer {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(if (isAudioOnly) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(context.applicationContext)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    /** Builds a [MediaSource] directly from an in-memory [ByteArray] (e.g., Base64 audio attachments). */
    @OptIn(UnstableApi::class)
    fun buildByteArrayMediaSource(bytes: ByteArray): MediaSource {
        val factory = DataSource.Factory { ByteArrayDataSource(bytes) }
        return ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(Uri.EMPTY))
    }

    /** Builds a [MediaSource] directly from a local [File] without re-running bridge resolution. */
    @OptIn(UnstableApi::class)
    fun buildLocalFileMediaSource(context: Context, file: File): MediaSource {
        val dataSourceFactory = DefaultDataSource.Factory(context.applicationContext)
        return ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(Uri.fromFile(file)))
    }

    /**
     * Builds a [MediaSource] for any Agclio media [source]:
     * - `data:audio/...;base64,...` URIs decode into an in-memory [ByteArrayDataSource].
     * - Bridge and remote HTTP(S) progressive streams are served through [OkHttpDataSource] + [SimpleCache].
     * - HLS (`.m3u8`) streams use [HlsMediaSource] without progressive disk caching.
     * - `file://` and `content://` URIs are served via [DefaultDataSource].
     */
    @OptIn(UnstableApi::class)
    fun buildMediaSource(context: Context, source: String): MediaSource {
        parseAudioDataUri(source)?.let { parsed ->
            val bytes = decodeBase64AudioPayload(parsed.base64Payload)
            return buildByteArrayMediaSource(bytes)
        }

        val appContext = context.applicationContext
        val trimmed = source.trim()
        val key = cacheKeyFor(trimmed)
        val stream = HubMediaResolver.mediaStreamFor(trimmed)
        // The transfer client authenticates only the active bridge. Never copy bridge headers
        // into request defaults: HLS playlists can refer to an unrelated CDN or key server.
        val http = OkHttpDataSource.Factory(if (stream.viaBridge) FileExplorerApi.transferClient else externalClient)
        val hls = isHlsSource(source)
        val scheme = stream.uri.scheme
        val isNetworkStream = stream.viaBridge ||
            scheme.equals("http", ignoreCase = true) ||
            scheme.equals("https", ignoreCase = true)

        // A network playlist must not route file:// or content:// segments to Android.
        val upstream: DataSource.Factory = if (isNetworkStream) http else DefaultDataSource.Factory(appContext, http)
        val cached: DataSource.Factory = if (!hls && isNetworkStream) {
            CacheDataSource.Factory()
                .setCache(simpleCache(appContext))
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } else {
            upstream
        }
        val dataSourceFactory = ResolvingDataSource.Factory(cached, object : ResolvingDataSource.Resolver {
            override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                if (key != cacheKeyFor(trimmed)) throw IOException("Media owner changed")
                if (isNetworkStream) {
                    val scheme = dataSpec.uri.scheme
                    if (!scheme.equals("https", true) && !scheme.equals("http", true)) {
                        throw IOException("Unsupported network media URI")
                    }
                } else if (hls && dataSpec.uri != stream.uri) {
                    // Local playlists may refer to nearby files, not unrelated app data.
                    val uri = dataSpec.uri
                    val root = stream.uri.path?.let { File(it).canonicalFile.parentFile }
                    val part = uri.path?.let { File(it).canonicalFile }
                    val allowed = stream.uri.scheme == "file" && uri.scheme == "file" &&
                        root != null && root.parentFile != null && part != null && part.startsWith(root)
                    if (!allowed) throw IOException("Unrelated playlist resource")
                }
                return dataSpec
            }
        })

        val mediaItem = MediaItem.Builder()
            .setUri(stream.uri)
            .setCustomCacheKey(if (hls) null else key)
            .build()

        return if (hls) {
            HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        } else {
            ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        }
    }

    /**
     * If [source] is completely cached in [SimpleCache], streams all cached bytes into [target]
     * without hitting the network and returns `true`; otherwise returns `false`.
     */
    @OptIn(UnstableApi::class)
    fun openCachedFileCopy(context: Context, source: String, target: File): Boolean {
        val key = cacheKeyFor(source)
        if (key.isBlank() || isHlsSource(source)) return false
        return try {
            val cache = simpleCache(context)
            val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
            if (contentLength <= 0L) return false
            if (cache.getCachedLength(key, 0L, contentLength) != contentLength) return false

            val dataSource = CacheDataSource.Factory()
                .setCache(cache)
                .setCacheWriteDataSinkFactory(null)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val dataSpec = DataSpec.Builder()
                .setUri(Uri.EMPTY)
                .setKey(key)
                .setPosition(0L)
                .setLength(contentLength)
                .build()

            target.parentFile?.mkdirs()
            var totalRead = 0L
            try {
                dataSource.open(dataSpec)
                target.outputStream().use { out ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = dataSource.read(buffer, 0, buffer.size)
                        if (read == C.RESULT_END_OF_INPUT || read < 0) break
                        if (read > 0) {
                            out.write(buffer, 0, read)
                            totalRead += read
                        }
                    }
                    out.flush()
                }
            } finally {
                runCatching { dataSource.close() }
            }

            if (totalRead == contentLength) {
                true
            } else {
                target.delete()
                false
            }
        } catch (_: Exception) {
            runCatching { target.delete() }
            false
        }
    }
}
