package ai.antigem.ui.components

import android.content.Context
import android.net.Uri
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.staticCompositionLocalOf
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.remote.HubMediaResolver
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val LocalSnackbarHostState = staticCompositionLocalOf<SnackbarHostState?> { null }

object ImageDownloadHelper {
    private const val STREAM_BUFFER_SIZE = 64 * 1024
    private val externalClient by lazy { SharedHttpClient.root.newBuilder().build() }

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
     * Saves a video (local path, file://, content:// or http(s) URL) to Downloads/AntiGem, streaming it to disk.
     */
    fun downloadVideo(context: Context, videoSource: String, title: String, coroutineScope: CoroutineScope) {
        if (videoSource.isBlank()) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_no_video), ChatToastType.ERROR)
            return
        }
        coroutineScope.launch {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_saving_video))
            val saved = withContext(Dispatchers.IO) { saveVideoToDownloads(context, videoSource, title) }
            if (saved != null) {
                AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_video_saved), ChatToastType.SUCCESS)
            } else {
                AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_video_failed), ChatToastType.ERROR)
            }
        }
    }

    private fun saveVideoToDownloads(context: Context, source: String, title: String): Uri? = try {
        val clean = ai.antigem.data.remote.HubMediaResolver.displayNameOf(source)
        val extension = clean.substringBefore('?').substringAfterLast('.', "mp4").lowercase().takeIf { it.length in 2..4 } ?: "mp4"
        val mimeType = when (extension) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            else -> "video/mp4"
        }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeTitle = title.replace(Regex("[^A-Za-z0-9_-]"), "_").take(30).trimEnd('_')
        val fileName = if (safeTitle.isNotBlank()) "VID_${safeTitle}_$timestamp.$extension" else "VID_$timestamp.$extension"

        // a file only the bridge sees (Server mode, a Linux distro) is streamed from it, never loaded whole into memory
        val media = ai.antigem.data.remote.HubMediaResolver.mediaStreamFor(source)
        val input: java.io.InputStream? = when {
            media.viaBridge -> {
                val resp = ai.antigem.data.files.FileExplorerApi.transferClient.newCall(Request.Builder().url(media.uri.toString()).get().build()).execute()
                if (resp.isSuccessful) resp.body?.byteStream() else { resp.close(); null }
            }
            media.uri.scheme == "http" || media.uri.scheme == "https" -> {
                val resp = externalClient.newCall(Request.Builder().url(media.uri.toString()).get().build()).execute()
                if (resp.isSuccessful) resp.body?.byteStream() else { resp.close(); null }
            }
            else -> context.contentResolver.openInputStream(media.uri)
        }
        input?.use { stream ->
            writePublicDownload(context, fileName, mimeType) { out -> stream.copyTo(out) }
        }
    } catch (_: Exception) {
        null
    }

    private fun openImage(context: Context, uri: Uri, mimeType: String) {
        try {
            openPublicDownload(context, uri, mimeType.ifBlank { "image/*" },
                context.getString(ai.antigem.core.resources.R.string.image_download_open_image))
        } catch (e: Exception) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.image_download_no_app), ChatToastType.ERROR)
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
                            return@withContext publishImageFile(context, cachedFile, imageSource, title)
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
                publishImageFile(context, tempFile, imageSource, title)
            } finally {
                tempFile.delete()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            Pair(null, "image/png")
        }
    }

    private fun publishImageFile(
        context: Context,
        file: File,
        imageSource: String,
        title: String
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
        val itemUri = writePublicDownload(context, fileName, mimeType) { out ->
            streamFileTo(file, out)
        } ?: return Pair(null, mimeType)
        return Pair(itemUri, mimeType)
    }

    private fun streamFileTo(source: File, output: OutputStream) {
        source.inputStream().use { input ->
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
        }
    }
}
