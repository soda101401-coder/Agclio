package com.agclio.ui.components

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import com.agclio.core.resources.R
import com.agclio.data.local.ComponentTasks
import com.agclio.data.remote.HubMediaResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.agclio.domain.model.ArtifactSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import java.io.IOException
import java.io.File

data class SavedArtifactDownload(
    val uri: Uri,
    val mimeType: String,
    val displayName: String,
)

data class DownloadReceipt(
    val state: MediaDownloadState,
    val saved: SavedArtifactDownload? = null,
)

object ArtifactDownloadHelper {
    private val _receipts = MutableStateFlow<Map<String, DownloadReceipt>>(emptyMap())
    val receipts = _receipts.asStateFlow()

    fun downloadKey(kind: String, source: String, title: String): String =
        "$kind:${HubMediaResolver.stableDiskCacheKey(source)}:$title"

    private fun publishReceipt(key: String, receipt: DownloadReceipt?) {
        val previous = _receipts.value - key
        if (receipt == null) {
            _receipts.value = previous
            return
        }
        val oldest = previous.entries.firstOrNull { it.value.state == MediaDownloadState.DONE }?.key
        val retained = if (receipt.state == MediaDownloadState.DONE && oldest != null &&
            previous.count { it.value.state == MediaDownloadState.DONE } >= 64) previous - oldest else previous
        _receipts.value = retained + (key to receipt)
    }

    /** The owner never receives a rendered row, Activity or snackbar callback. */
    internal fun submit(
        context: Context, kind: String, source: String, title: String,
        key: String = downloadKey(kind, source, title),
        showResult: Boolean = false,
        save: suspend (Context, String) -> SavedArtifactDownload?,
    ): CompletableDeferred<SavedArtifactDownload?>? {
        val sourceKey = HubMediaResolver.stableDiskCacheKey(source)
        if (sourceKey.isBlank() || key != "$kind:$sourceKey:$title") return null
        val app = context.applicationContext
        val result = CompletableDeferred<SavedArtifactDownload?>()
        var saved: SavedArtifactDownload? = null
        val started = ComponentTasks.start(
            id = "public-download:$key",
            onStart = { publishReceipt(key, DownloadReceipt(MediaDownloadState.DOWNLOADING)) },
            onComplete = { failure ->
                val completed = saved?.takeIf { failure == null }
                publishReceipt(key, completed?.let { DownloadReceipt(MediaDownloadState.DONE, it) })
                result.complete(completed)
                if (showResult) {
                    if (completed == null) {
                        AppToastHelper.showToast(app.getString(R.string.artifact_download_failed, title), ChatToastType.ERROR)
                    } else {
                        AppToastHelper.showToast(app.getString(R.string.artifact_download_saved, completed.displayName), ChatToastType.SUCCESS)
                    }
                }
            },
        ) {
            if (sourceKey == HubMediaResolver.stableDiskCacheKey(source)) saved = save(app, sourceKey)
        }
        return result.takeIf { started }
    }

    internal fun request(
        context: Context, kind: String, source: String, title: String, key: String,
        save: suspend (Context, String) -> SavedArtifactDownload?,
    ) {
        submit(context, kind, source, title, key, showResult = true, save = save)
    }

    suspend fun downloadToPublicDownloads(
        context: Context,
        rawSource: String,
        artifactName: String,
        sourceKey: String = HubMediaResolver.stableDiskCacheKey(rawSource),
    ): SavedArtifactDownload? {
        val (savedUri, mimeType, fileName) = withContext(Dispatchers.IO) {
            saveArtifactToDownloads(context, rawSource, artifactName, sourceKey)
        }
        return if (savedUri != null) {
            SavedArtifactDownload(savedUri, mimeType, fileName.ifBlank { artifactName })
        } else {
            null
        }
    }

    fun openSavedArtifact(context: Context, saved: SavedArtifactDownload) {
        openFile(context, saved.uri, saved.mimeType)
    }

    /** A saved URI is checked only on an explicit open tap. A lost viewer or
     * permission is not evidence of deletion and must keep the existing receipt. */
    internal suspend fun openSavedImageOrRedownload(
        context: Context, source: String, title: String, key: String, saved: SavedArtifactDownload,
    ) {
        val app = context.applicationContext
        val access = withContext(Dispatchers.IO) {
            classifySavedDownload(
                openReadable = {
                    app.contentResolver.openFileDescriptor(saved.uri, "r")?.use { true } ?: false
                },
                absent = {
                    app.contentResolver.query(saved.uri, arrayOf(android.provider.BaseColumns._ID),
                        null, null, null)?.use { !it.moveToFirst() } == true
                },
            )
        }
        coroutineContext.ensureActive()
        when (access) {
            SavedDownloadAccess.READABLE -> openSavedArtifact(context, saved)
            SavedDownloadAccess.UNAVAILABLE -> AppToastHelper.showToast(
                context.getString(R.string.artifact_download_unavailable), ChatToastType.ERROR)
            SavedDownloadAccess.MISSING -> {
                // Another tap or a newer transfer may already own this key.
                while (true) {
                    val before = _receipts.value
                    if (before[key] != DownloadReceipt(MediaDownloadState.DONE, saved)) return
                    if (_receipts.compareAndSet(before, before - key)) break
                }
                request(context, "image", source, title, key) { owner, sourceKey ->
                    ImageDownloadHelper.saveImageToDownloads(owner, source, title, sourceKey)
                }
            }
        }
    }

    fun downloadArtifact(
        context: Context,
        artifact: ArtifactSnapshot,
        coroutineScope: CoroutineScope,
        snackbarHostState: SnackbarHostState? = null
    ) {
        val targetUri = artifact.absoluteUri.ifBlank { artifact.name }
        if (targetUri.isBlank()) {
            AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.artifact_download_no_file), ChatToastType.ERROR)
            return
        }

        val name = artifact.name
        val transfer = submit(context, "artifact", targetUri, name) { app, sourceKey ->
            downloadToPublicDownloads(app, targetUri, name, sourceKey)
        } ?: return
        coroutineScope.launch {
            val saved = transfer.await()
            val savedUri = saved?.uri
            val mimeType = saved?.mimeType.orEmpty()
            val fileName = saved?.displayName ?: name

            if (savedUri != null) {
                if (snackbarHostState != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = context.getString(com.agclio.core.resources.R.string.artifact_download_saved, fileName),
                        actionLabel = context.getString(com.agclio.core.resources.R.string.artifact_download_open),
                        duration = SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        openFile(context, savedUri, mimeType)
                    }
                } else {
                    AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.artifact_download_saved, fileName), ChatToastType.SUCCESS)
                }
            } else {
                AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.artifact_download_failed, fileName), ChatToastType.ERROR)
            }
        }
    }

    private fun openFile(context: Context, uri: Uri, mimeType: String) {
        try {
            openPublicDownload(context, uri, mimeType.ifBlank { "*/*" },
                context.getString(com.agclio.core.resources.R.string.artifact_download_open_file))
        } catch (e: Exception) {
            AppToastHelper.showToast(context.getString(com.agclio.core.resources.R.string.artifact_download_no_app), ChatToastType.ERROR)
        }
    }

    private suspend fun saveArtifactToDownloads(
        context: Context,
        rawSource: String,
        artifactName: String,
        sourceKey: String
    ): Triple<Uri?, String, String> = withContext(Dispatchers.IO) {
        var staged: File? = null
        var fileName = artifactName
        try {
            fun current() = sourceKey == HubMediaResolver.stableDiskCacheKey(rawSource)
            if (!current()) return@withContext Triple(null, "*/*", fileName)
            val temp = File.createTempFile("artifact-", ".part", context.cacheDir)
            staged = temp
            if (!HubMediaResolver.copySourceTo(context, rawSource, temp) || !current()) return@withContext Triple(null, "*/*", fileName)

            val sourceName = HubMediaResolver.displayNameOf(rawSource)
            fileName = artifactName.substringAfterLast('/').substringAfterLast('\\').ifBlank { sourceName }
            if (!fileName.contains('.') && sourceName.contains('.')) fileName += "." + sourceName.substringAfterLast('.')
            fileName = safePublicDownloadName(fileName)
            var extension = fileName.substringAfterLast('.', "").lowercase()
            if (extension.isBlank()) {
                val prefix = ByteArray(12)
                val n = temp.inputStream().use { it.read(prefix) }.coerceAtLeast(0)
                extension = if (isImageBytes(prefix.copyOf(n))) {
                    when {
                        n >= 3 && prefix[0] == 0xff.toByte() -> "jpg"
                        n >= 4 && prefix[0] == 'G'.code.toByte() -> "gif"
                        n >= 12 && prefix[0] == 'R'.code.toByte() -> "webp"
                        else -> "png"
                    }
                } else "bin"
                fileName += ".$extension"
            }
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: when (extension) {
                    "md", "markdown" -> "text/markdown"
                    "py" -> "text/x-python"
                    "kt" -> "text/x-kotlin"
                    else -> "application/octet-stream"
                }

            val item = writePublicDownload(context, fileName, mimeType,
                beforePublish = { check(current()) { "Download source changed" } }) { out ->
                copyFile(temp, out)
            } ?: return@withContext Triple(null, mimeType, fileName)
            Triple(item.uri, mimeType, item.displayName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Triple(null, "*/*", fileName)
        } finally {
            staged?.delete()
        }
    }

    private suspend fun copyFile(file: File, out: java.io.OutputStream) {
        val ctx = coroutineContext
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            val expected = file.length()
            while (true) {
                ctx.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                total += n
            }
            if (total != expected) throw IOException("Incomplete artifact")
            out.flush()
        }
    }

    private fun isImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        // PNG magic: 89 50 4E 47
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) return true
        // JPEG magic: FF D8 FF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return true
        // GIF magic: 47 49 46 38
        if (bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()) return true
        // WEBP: RIFF....WEBP
        if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()) return true
        return false
    }
}
