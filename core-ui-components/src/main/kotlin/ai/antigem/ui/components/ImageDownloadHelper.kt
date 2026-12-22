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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    suspend fun saveImageToDownloads(
        context: Context,
        imageSource: String,
        title: String = "",
        diskKey: String = HubMediaResolver.stableDiskCacheKey(imageSource),
    ): SavedArtifactDownload? {
        if (imageSource.isBlank()) return null
        return saveImageWithKey(context, imageSource, title, diskKey)
    }

    suspend fun saveVideoToDownloads(
        context: Context,
        videoSource: String,
        title: String,
        ownerKey: String = AgclioMedia3.cacheKeyFor(videoSource),
    ): SavedArtifactDownload? = withContext(Dispatchers.IO) {
        if (videoSource.isBlank()) return@withContext null
        val tempFile = try {
            File.createTempFile("agclio-vid-dl-", ".tmp", context.cacheDir)
        } catch (_: Exception) {
            return@withContext null
        }
        try {
            if (!stageMedia(context, videoSource, tempFile, ownerKey)) return@withContext null
            val (extension, mimeType) = downloadMediaFormat(
                tempFile, HubMediaResolver.displayNameOf(videoSource), declaredMediaMime(context, videoSource), audio = false
            ) ?: return@withContext null

            val fileName = buildMediaDownloadFileName("VID", title, extension)
            val download = writePublicDownload(context, fileName, mimeType, beforePublish = {
                check(ownerKey == AgclioMedia3.cacheKeyFor(videoSource)) { "Download source changed" }
            }) { out ->
                streamFileTo(tempFile, out)
            } ?: return@withContext null
            SavedArtifactDownload(download.uri, mimeType, download.displayName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            tempFile.delete()
        }
    }

    suspend fun saveAudioToDownloads(
        context: Context,
        audioSource: String,
        title: String = "",
        ownerKey: String = AgclioMedia3.cacheKeyFor(audioSource),
    ): SavedArtifactDownload? {
        if (audioSource.isBlank()) return null
        return saveAudioWithKey(context, audioSource, title, ownerKey)
    }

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

        val transfer = ArtifactDownloadHelper.submit(context, "image", imageSource, title) { app, sourceKey ->
            saveImageWithKey(app, imageSource, title, sourceKey)
        } ?: return
        coroutineScope.launch {
            val saved = transfer.await()

            if (saved != null) {
                if (snackbarHostState != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = context.getString(ai.antigem.core.resources.R.string.image_download_saved),
                        actionLabel = context.getString(ai.antigem.core.resources.R.string.artifact_download_open),
                        duration = SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        openImage(context, saved.uri, saved.mimeType)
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
        val transfer = ArtifactDownloadHelper.submit(context, "video", videoSource, title) { app, sourceKey ->
            if (sourceKey == ownerKey) saveVideoToDownloads(app, videoSource, title, ownerKey) else null
        } ?: return
        coroutineScope.launch {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_saving_video))
            val saved = transfer.await()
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

        val transfer = ArtifactDownloadHelper.submit(context, "audio", audioSource, title) { app, sourceKey ->
            saveAudioWithKey(app, audioSource, title, sourceKey)
        } ?: return
        coroutineScope.launch {
            val saved = transfer.await()

            if (saved != null) {
                val savedMessage = context.getString(
                    ai.antigem.core.resources.R.string.artifact_download_saved,
                    saved.displayName
                )
                if (snackbarHostState != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = savedMessage,
                        actionLabel = context.getString(ai.antigem.core.resources.R.string.artifact_download_open),
                        duration = SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        openAudio(context, saved.uri, saved.mimeType)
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

    private suspend fun saveAudioWithKey(
        context: Context,
        source: String,
        title: String,
        ownerKey: String,
    ): SavedArtifactDownload? = withContext(Dispatchers.IO) {
        val tempFile = try {
            File.createTempFile("agclio-aud-dl-", ".tmp", context.cacheDir)
        } catch (_: Exception) {
            return@withContext null
        }
        try {
            if (!stageMedia(context, source, tempFile, ownerKey)) return@withContext null
            val (extension, mimeType) = downloadMediaFormat(
                tempFile, HubMediaResolver.displayNameOf(source), declaredMediaMime(context, source), audio = true
            ) ?: return@withContext null

            val fileName = buildMediaDownloadFileName("AUD", title, extension)
            val download = writePublicDownload(context, fileName, mimeType, beforePublish = {
                check(ownerKey == AgclioMedia3.cacheKeyFor(source)) { "Download source changed" }
            }) { out ->
                streamFileTo(tempFile, out)
            } ?: return@withContext null
            SavedArtifactDownload(download.uri, mimeType, download.displayName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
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
    private suspend fun saveImageWithKey(
        context: Context,
        imageSource: String,
        title: String,
        diskKey: String,
    ): SavedArtifactDownload? = withContext(Dispatchers.IO) {
        try {
            if (diskKey != HubMediaResolver.stableDiskCacheKey(imageSource)) return@withContext null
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
                    return@withContext null
                }
                publishImageFile(context, tempFile, imageSource, title, diskKey)
            } finally {
                tempFile.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun publishImageFile(
        context: Context,
        file: File,
        imageSource: String,
        title: String,
        diskKey: String
    ): SavedArtifactDownload? {
        val mimeType = detectImageMimeType(file, imageSource)
        val extension = extensionForImageMimeType(mimeType)
        val fileName = buildMediaDownloadFileName("IMG", title, extension)
        val download = writePublicDownload(context, fileName, mimeType, beforePublish = {
            check(diskKey == HubMediaResolver.stableDiskCacheKey(imageSource)) { "Download source changed" }
        }) { out ->
            streamFileTo(file, out)
        } ?: return null
        return SavedArtifactDownload(download.uri, mimeType, download.displayName)
    }

    private fun buildMediaDownloadFileName(prefix: String, title: String, extension: String): String {
        val cleanExt = extension.trim().removePrefix(".")
        val suffix = if (cleanExt.isNotBlank()) ".$cleanExt" else ""
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val trimmedTitle = title.trim()
        val baseTitle = if (trimmedTitle.isBlank()) {
            ""
        } else {
            val sanitized = safePublicDownloadName(trimmedTitle)
            val withoutExt = if (suffix.isNotEmpty() && sanitized.endsWith(suffix, ignoreCase = true)) {
                sanitized.dropLast(suffix.length).trimEnd(' ', '.', '_')
            } else {
                sanitized.trimEnd(' ', '.', '_')
            }
            if (withoutExt.equals("download", ignoreCase = true) && !trimmedTitle.equals("download", ignoreCase = true)) {
                ""
            } else {
                val capped = if (withoutExt.length > 40) {
                    val end = if (Character.isHighSurrogate(withoutExt[39])) 39 else 40
                    withoutExt.substring(0, end)
                } else {
                    withoutExt
                }
                capped.trimEnd(' ', '.', '_')
            }
        }
        val rawName = if (baseTitle.isNotBlank()) {
            "${prefix}_${baseTitle}_$timestamp$suffix"
        } else {
            "${prefix}_$timestamp$suffix"
        }
        return safePublicDownloadName(rawName)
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
