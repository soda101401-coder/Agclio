package ai.antigem.ui.components

import android.content.Context
import android.net.Uri
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.staticCompositionLocalOf
import ai.antigem.data.remote.HubMediaResolver
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val LocalSnackbarHostState = staticCompositionLocalOf<SnackbarHostState?> { null }

object ImageDownloadHelper {
    private const val STREAM_BUFFER_SIZE = 64 * 1024

    fun downloadImage(
        context: Context,
        imageSource: String,
        title: String = "",
        coroutineScope: CoroutineScope,
        snackbarHostState: SnackbarHostState? = null
    ) {
        if (imageSource.isBlank()) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_no_image), ChatToastType.ERROR)
            return
        }

        val sourceKey = HubMediaResolver.stableDiskCacheKey(imageSource)
        coroutineScope.launch {
            val (savedUri, mimeType) = withContext(Dispatchers.IO) {
                saveImageToDownloads(context, imageSource, title, sourceKey)
            }

            if (savedUri != null) {
                if (snackbarHostState != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = context.getString(ai.antigem.core.resources.R.string.image_download_saved),
                        actionLabel = context.getString(ai.antigem.core.resources.R.string.artifact_download_open),
                        duration = SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        openImage(context, savedUri, mimeType)
                    }
                } else {
                    AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_saved), ChatToastType.SUCCESS)
                }
            } else {
                AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_failed), ChatToastType.ERROR)
            }
        }
    }

    /**
     * Saves a video (local path, file://, content:// or http(s) URL) to the system Downloads folder,
     * hitting Media3 SimpleCache first and falling back to HubMediaResolver streaming.
     */
    fun downloadVideo(
        context: Context, videoSource: String, title: String, coroutineScope: CoroutineScope,
        ownerKey: String = AgclioMedia3.cacheKeyFor(videoSource),
    ) {
        if (videoSource.isBlank()) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_no_video), ChatToastType.ERROR)
            return
        }
        coroutineScope.launch {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_saving_video))
            val saved = withContext(Dispatchers.IO) { saveVideoToDownloads(context, videoSource, title, ownerKey) }
            if (saved != null) {
                AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_video_saved), ChatToastType.SUCCESS)
            } else {
                AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_video_failed), ChatToastType.ERROR)
            }
        }
    }

    /**
     * Saves an audio clip (local path, file://, content://, data:, or http(s) URL) to the system Downloads folder,
     * hitting Media3 SimpleCache first and falling back to HubMediaResolver streaming.
     */
    fun downloadAudio(
        context: Context,
        audioSource: String,
        title: String = "",
        coroutineScope: CoroutineScope,
        snackbarHostState: SnackbarHostState? = null
    ) {
        if (audioSource.isBlank()) {
            AppToastHelper.showToast(
                context.getString(ai.antigem.core.resources.R.string.artifact_download_no_file),
                ChatToastType.ERROR
            )
            return
        }

        val ownerKey = AgclioMedia3.cacheKeyFor(audioSource)
        coroutineScope.launch {
            val (savedUri, mimeType, savedName) = withContext(Dispatchers.IO) {
                saveAudioToDownloads(context, audioSource, title, ownerKey)
            }

            if (savedUri != null) {
                val savedMessage = context.getString(
                    ai.antigem.core.resources.R.string.artifact_download_saved,
                    savedName
                )
                if (snackbarHostState != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = savedMessage,
                        actionLabel = context.getString(ai.antigem.core.resources.R.string.artifact_download_open),
                        duration = SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        openAudio(context, savedUri, mimeType)
                    }
                } else {
                    AppToastHelper.showToast(savedMessage, ChatToastType.SUCCESS)
                }
            } else {
                val failLabel = title.ifBlank { context.getString(ai.antigem.core.resources.R.string.chat_audio_player_voice_note) }
                AppToastHelper.showToast(
                    context.getString(ai.antigem.core.resources.R.string.artifact_download_failed, failLabel),
                    ChatToastType.ERROR
                )
            }
        }
    }

    private suspend fun stageMedia(context: Context, source: String, file: File, ownerKey: String): Boolean {
        fun current() = ownerKey == AgclioMedia3.cacheKeyFor(source)
        if (!current() || AgclioMedia3.isHlsSource(source)) return false
        if (!AgclioMedia3.openCachedFileCopy(context, source, file)) {
            if (!current() || !HubMediaResolver.copySourceTo(context, source, file)) return false
        }
        return current() && file.isFile && file.length() > 0L
    }

    private suspend fun saveVideoToDownloads(context: Context, source: String, title: String, ownerKey: String): Uri? = withContext(Dispatchers.IO) {
        val tempFile = try {
            File.createTempFile("agclio-vid-dl-", ".tmp", context.cacheDir)
        } catch (_: Exception) {
            return@withContext null
        }
        try {
            if (!stageMedia(context, source, tempFile, ownerKey)) return@withContext null
            val (extension, mimeType) = downloadMediaFormat(
                tempFile, HubMediaResolver.displayNameOf(source), declaredMediaMime(context, source), audio = false
            ) ?: return@withContext null

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val safeTitle = title.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").take(30).trimEnd('_')
            val fileName = if (safeTitle.isNotBlank()) "VID_${safeTitle}_$timestamp.$extension" else "VID_$timestamp.$extension"

            writePublicDownload(context, fileName, mimeType, beforePublish = {
                check(ownerKey == AgclioMedia3.cacheKeyFor(source)) { "Download source changed" }
            }) { out ->
                streamFileTo(tempFile, out)
            }?.uri
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun saveAudioToDownloads(
        context: Context,
        source: String,
        title: String,
        ownerKey: String,
    ): Triple<Uri?, String, String> = withContext(Dispatchers.IO) {
        val tempFile = try {
            File.createTempFile("agclio-aud-dl-", ".tmp", context.cacheDir)
        } catch (_: Exception) {
            return@withContext Triple(null, "audio/mp4", "")
        }
        try {
            if (!stageMedia(context, source, tempFile, ownerKey)) return@withContext Triple(null, "audio/mp4", "")
            val (extension, mimeType) = downloadMediaFormat(
                tempFile, HubMediaResolver.displayNameOf(source), declaredMediaMime(context, source), audio = true
            ) ?: return@withContext Triple(null, "application/octet-stream", "")

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val safeTitle = title.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").take(30).trimEnd('_')
            val fileName = if (safeTitle.isNotBlank()) "AUD_${safeTitle}_$timestamp.$extension" else "AUD_$timestamp.$extension"

            val download = writePublicDownload(context, fileName, mimeType, beforePublish = {
                check(ownerKey == AgclioMedia3.cacheKeyFor(source)) { "Download source changed" }
            }) { out ->
                streamFileTo(tempFile, out)
            }
            Triple(download?.uri, mimeType, download?.displayName ?: fileName)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            Triple(null, "audio/mp4", "")
        } finally {
            tempFile.delete()
        }
    }

    private fun openImage(context: Context, uri: Uri, mimeType: String) {
        try {
            openPublicDownload(context, uri, mimeType.ifBlank { "image/*" },
                context.getString(ai.antigem.core.resources.R.string.image_download_open_image))
        } catch (e: Exception) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_no_app), ChatToastType.ERROR)
        }
    }

    private fun openAudio(context: Context, uri: Uri, mimeType: String) {
        try {
            openPublicDownload(
                context,
                uri,
                mimeType.ifBlank { "audio/*" },
                context.getString(ai.antigem.core.resources.R.string.artifact_download_open_file)
            )
        } catch (e: Exception) {
            AppToastHelper.showToast(
                context.getString(ai.antigem.core.resources.R.string.artifact_download_no_app),
                ChatToastType.ERROR
            )
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    private suspend fun saveImageToDownloads(
        context: Context,
        imageSource: String,
        title: String,
        diskKey: String,
    ): Pair<Uri?, String> = withContext(Dispatchers.IO) {
        try {
            if (diskKey != HubMediaResolver.stableDiskCacheKey(imageSource)) return@withContext Pair(null, "image/png")
            if (diskKey.isNotBlank()) {
                val snapshot = context.imageLoader.diskCache?.openSnapshot(diskKey)
                if (snapshot != null) {
                    snapshot.use { snap ->
                        val cachedFile = snap.data.toFile()
                        if (cachedFile.isFile && cachedFile.length() > 0L && diskKey == HubMediaResolver.stableDiskCacheKey(imageSource)) {
                            return@withContext publishImageFile(context, cachedFile, imageSource, title, diskKey)
                        }
                    }
                }
            }

            val tempFile = File.createTempFile("agclio-img-dl-", ".tmp", context.cacheDir)
            try {
                val copied = HubMediaResolver.copySourceTo(context, imageSource, tempFile)
                if (diskKey != HubMediaResolver.stableDiskCacheKey(imageSource) || !copied || !tempFile.isFile || tempFile.length() <= 0L) {
                    return@withContext Pair(null, "image/png")
                }
                publishImageFile(context, tempFile, imageSource, title, diskKey)
            } finally {
                tempFile.delete()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            Pair(null, "image/png")
        }
    }

    private suspend fun publishImageFile(
        context: Context,
        file: File,
        imageSource: String,
        title: String,
        diskKey: String
    ): Pair<Uri?, String> {
        val mimeType = detectImageMimeType(file, imageSource)
        val extension = extensionForImageMimeType(mimeType)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTitle = title.trim()
            .replace("[^a-zA-Z0-9_-]".toRegex(), "_")
            .take(30)
            .trimEnd('_')
        val fileName = if (safeTitle.isNotBlank()) {
            "IMG_${safeTitle}_$timestamp$extension"
        } else {
            "IMG_$timestamp$extension"
        }
        val download = writePublicDownload(context, fileName, mimeType, beforePublish = {
            check(diskKey == HubMediaResolver.stableDiskCacheKey(imageSource)) { "Download source changed" }
        }) { out ->
            streamFileTo(file, out)
        } ?: return Pair(null, mimeType)
        return Pair(download.uri, mimeType)
    }

    private suspend fun streamFileTo(source: File, output: OutputStream) {
        val ctx = coroutineContext
        val expected = source.length()
        source.inputStream().use { input ->
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var total = 0L
            while (true) {
                ctx.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                total += read
            }
            if (total != expected) throw IOException("Incomplete media download")
            output.flush()
        }
    }
}

private fun declaredMediaMime(context: Context, source: String): String? {
    val value = source.trim()
    return when {
        value.startsWith("content://", ignoreCase = true) ->
            runCatching { context.contentResolver.getType(Uri.parse(value)) }.getOrNull()
        value.startsWith("data:", ignoreCase = true) ->
            value.substringAfter(':').substringBefore(',').substringBefore(';')
        else -> null
    }
}

/** Select metadata for the copied bytes; never transcode or publish an HLS playlist. */
internal fun downloadMediaFormat(
    staged: File, name: String, declaredMime: String?, audio: Boolean,
): Pair<String, String>? {
    val declared = declaredMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    val extension = name.substringBefore('?').substringBefore('#')
        .substringAfterLast('.', "").lowercase(Locale.ROOT)
    val header = staged.inputStream().use { it.readNBytes(189) }
    if (extension == "m3u8" || extensionForMediaMimeType(declared) == ".m3u8" ||
        String(header, 0, minOf(header.size, 10), Charsets.UTF_8).removePrefix("\uFEFF").startsWith("#EXTM3U")
    ) return null

    val named = if (audio) when (extension) {
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "ogg", "oga" -> "audio/ogg"
        "opus" -> "audio/opus"
        "flac", "aac", "webm", "amr" -> "audio/$extension"
        else -> null
    } else when (extension) {
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "m4v" -> "video/x-m4v"
        "3gp" -> "video/3gpp"
        "mp4" -> "video/mp4"
        "ts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        "flv" -> "video/x-flv"
        else -> null
    }
    if (named != null) return extension to named

    val detected = if (audio) detectAudioMimeTypeFromHeader(header) else detectVideoMimeTypeFromHeader(header)
    val inferred = detected ?: declared?.takeIf { it.startsWith(if (audio) "audio/" else "video/") }
    val mime = when (inferred) {
        "audio/x-wav", "audio/wave" -> "audio/wav"
        "audio/x-m4a", "audio/m4a" -> "audio/mp4"
        "audio/x-flac" -> "audio/flac"
        "audio/mp3" -> "audio/mpeg"
        else -> inferred
    }
    val suffix = if (mime == "audio/opus") ".opus" else extensionForMediaMimeType(mime)
    return if (mime == null || suffix == ".bin") "bin" to "application/octet-stream"
        else suffix.removePrefix(".") to mime
}
