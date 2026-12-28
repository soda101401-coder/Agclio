package com.agclio.core.video

import com.agclio.data.local.SharedHttpClient
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Local streaming downloader for video URLs imported directly or resolved from a share link.
 */
object LinkMediaImporter {
    // Raw CJK prose delimiters terminate a pasted URL; percent-encoded punctuation remains intact.
    private val urlRegex = Regex("""https?://[^\s\u3000"'<>（）【】「」『』《》〈〉“”‘’，。；！？、：…]+""")
    private val trailingPunctuation = charArrayOf('.', ',', ';', '!', '?', ')', ']', '}', '。', '，', '；', '！', '？')
    private val directVideoExtensions = listOf(".mp4", ".mov", ".m4v", ".webm", ".mkv")
    private val unsupportedManifestExtensions = listOf(".m3u8", ".mpd")

    private val defaultClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Extracts the first HTTP(S) URL from raw clipboard or share-sheet text.
     */
    fun extractFirstUrl(rawText: String): String? {
        val match = urlRegex.find(rawText.trim())?.value ?: return null
        return match.trimEnd(*trailingPunctuation).takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    /**
     * Returns true when [url] points to an adaptive streaming manifest (HLS/DASH) that cannot
     * be downloaded verbatim as a single MP4 container.
     */
    fun isUnsupportedStreamingManifest(url: String): Boolean {
        val pathOnly = url.lowercase().substringBefore('?').substringBefore('#')
        return unsupportedManifestExtensions.any { pathOnly.endsWith(it) }
    }

    /**
     * Heuristic check for direct media stream URLs that can skip WebView resolution.
     */
    fun looksLikeDirectVideoUrl(url: String): Boolean {
        if (isUnsupportedStreamingManifest(url)) return false
        val lower = url.lowercase()
        val pathOnly = lower.substringBefore('?').substringBefore('#')
        if (directVideoExtensions.any { pathOnly.endsWith(it) }) return true
        return lower.contains("mime_type=video") ||
            lower.contains("content-type=video") ||
            lower.contains("/video/tos/") ||
            lower.contains("sns-video-")
    }

    internal fun resolveExtension(url: String, contentType: String): String {
        val pathOnly = url.lowercase().substringBefore('?').substringBefore('#')
        directVideoExtensions.firstOrNull { pathOnly.endsWith(it) }?.let { return it }
        val ct = contentType.lowercase()
        return when {
            ct.contains("video/webm") -> ".webm"
            ct.contains("video/quicktime") -> ".mov"
            ct.contains("video/x-matroska") -> ".mkv"
            else -> ".mp4"
        }
    }

    /**
     * Streams [mediaUrl] to a durable app-owned media file, reporting determinate progress when
     * `Content-Length` is known (or `null` when chunked).
     */
    suspend fun downloadVideo(
        context: Context,
        mediaUrl: String,
        referer: String? = null,
        userAgent: String? = null,
        cookieHeader: String? = null,
        onProgress: (Float?) -> Unit = {},
        client: OkHttpClient = defaultClient,
    ): File = withContext(Dispatchers.IO) {
        if (isUnsupportedStreamingManifest(mediaUrl)) {
            throw IOException("当前链接是分段流媒体（HLS/DASH），暂不支持直链保存，请先下载 MP4 或从相册导入")
        }

        val appContext = context.applicationContext
        val importDir = File(appContext.filesDir, "video_imports").apply { mkdirs() }
        val requestBuilder = Request.Builder()
            .url(mediaUrl)
            .get()
            .header(
                "User-Agent",
                userAgent?.takeIf { it.isNotBlank() }
                    ?: "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36",
            )
            .header("Accept", "*/*")
        if (!referer.isNullOrBlank()) {
            requestBuilder.header("Referer", referer)
            referer.toHttpUrlOrNull()?.let { parsed ->
                val defaultPort = (parsed.scheme == "https" && parsed.port == 443) ||
                    (parsed.scheme == "http" && parsed.port == 80)
                val origin = if (defaultPort) {
                    "${parsed.scheme}://${parsed.host}"
                } else {
                    "${parsed.scheme}://${parsed.host}:${parsed.port}"
                }
                requestBuilder.header("Origin", origin)
            }
        }
        if (!cookieHeader.isNullOrBlank()) {
            requestBuilder.header("Cookie", cookieHeader)
        }

        var outputFile: File? = null
        var succeeded = false
        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("视频下载失败（HTTP ${response.code}）")
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("mpegurl") || contentType.contains("dash+xml")) {
                    throw IOException("当前链接是分段流媒体（HLS/DASH），暂不支持直链保存，请先下载 MP4 或从相册导入")
                }
                if (contentType.startsWith("text/html") ||
                    contentType.startsWith("text/plain") ||
                    contentType.startsWith("application/json") ||
                    contentType.startsWith("image/")
                ) {
                    throw IOException("链接返回的是网页或非视频内容，请尝试通过页面解析")
                }
                val body = response.body ?: throw IOException("响应内容为空")
                val ext = resolveExtension(mediaUrl, contentType)
                val partial = File.createTempFile("agclio_import_", ".part", importDir)
                outputFile = partial
                val targetFile = File(importDir, partial.name.removeSuffix(".part") + ext)

                val totalBytes = body.contentLength()
                var downloaded = 0L
                val buffer = ByteArray(32 * 1024)

                FileOutputStream(partial).use { out ->
                    body.byteStream().use { input ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            } else {
                                onProgress(null)
                            }
                        }
                    }
                }
                if (downloaded < 4 * 1024L) {
                    throw IOException("下载的文件过小，可能不是有效视频流")
                }
                if (totalBytes > 0 && downloaded != totalBytes) throw IOException("Video download incomplete")
                if (!partial.renameTo(targetFile)) throw IOException("Unable to publish imported video")
                succeeded = true
                targetFile
            }
        } finally {
            if (!succeeded) {
                runCatching { outputFile?.delete() }
            }
        }
    }
}

