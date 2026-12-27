package ai.antigem.core.video

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Local streaming downloader for video URLs imported directly or resolved from a share link.
 */
object LinkMediaImporter {
    private val urlRegex = Regex("""https?://[^\s\u3000"'<>（）【】「」]+""")
    private val trailingPunctuation = charArrayOf('.', ',', ';', '!', '?', ')', ']', '}', '。', '，', '；', '！', '？')
    private val directVideoExtensions = listOf(".mp4", ".mov", ".m4v", ".webm", ".mkv")

    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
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
     * Heuristic check for direct media stream URLs that can skip WebView resolution.
     */
    fun looksLikeDirectVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        val pathOnly = lower.substringBefore('?').substringBefore('#')
        if (directVideoExtensions.any { pathOnly.endsWith(it) }) return true
        return lower.contains("mime_type=video") ||
            lower.contains("content-type=video") ||
            lower.contains("/video/tos/") ||
            lower.contains("sns-video-")
    }

    /**
     * Streams [mediaUrl] to a local cache `.mp4` file, reporting determinate progress when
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
        val appContext = context.applicationContext
        val importDir = File(appContext.cacheDir, "video_imports").apply { mkdirs() }
        val outputFile = File(importDir, "agclio_import_${System.currentTimeMillis()}.mp4")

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
        }
        if (!cookieHeader.isNullOrBlank()) {
            requestBuilder.header("Cookie", cookieHeader)
        }

        var succeeded = false
        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("视频下载失败（HTTP ${response.code}）")
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
                    throw IOException("链接返回的是网页而非视频流，请尝试通过页面解析")
                }
                val body = response.body ?: throw IOException("响应内容为空")
                val totalBytes = body.contentLength()
                var downloaded = 0L
                val buffer = ByteArray(32 * 1024)

                FileOutputStream(outputFile).use { out ->
                    body.byteStream().use { input ->
                        while (true) {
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
                succeeded = true
                outputFile
            }
        } finally {
            if (!succeeded) {
                runCatching { outputFile.delete() }
            }
        }
    }
}
