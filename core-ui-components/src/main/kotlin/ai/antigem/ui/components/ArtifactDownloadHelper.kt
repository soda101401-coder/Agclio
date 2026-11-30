package ai.antigem.ui.components

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.core.content.FileProvider
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.domain.model.ArtifactSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import java.io.IOException
import java.io.File

object ArtifactDownloadHelper {

    fun downloadArtifact(
        context: Context,
        artifact: ArtifactSnapshot,
        coroutineScope: CoroutineScope,
        snackbarHostState: SnackbarHostState? = null
    ) {
        val targetUri = artifact.absoluteUri.ifBlank { artifact.name }
        if (targetUri.isBlank()) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.artifact_download_no_file), ChatToastType.ERROR)
            return
        }

        coroutineScope.launch {
            val (savedUri, mimeType, fileName) = withContext(Dispatchers.IO) {
                saveArtifactToDownloads(context, artifact)
            }

            if (savedUri != null) {
                if (snackbarHostState != null) {
                    val result = snackbarHostState.showSnackbar(
                        message = context.getString(ai.antigem.core.resources.R.string.artifact_download_saved, fileName),
                        actionLabel = context.getString(ai.antigem.core.resources.R.string.artifact_download_open),
                        duration = SnackbarDuration.Short
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        openFile(context, savedUri, mimeType)
                    }
                } else {
                    AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.artifact_download_saved, fileName), ChatToastType.SUCCESS)
                }
            } else {
                AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.artifact_download_failed, fileName), ChatToastType.ERROR)
            }
        }
    }

    private fun openFile(context: Context, uri: Uri, mimeType: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, context.getString(ai.antigem.core.resources.R.string.artifact_download_open_file)))
        } catch (e: Exception) {
            AppToastHelper.showToast(context.getString(ai.antigem.core.resources.R.string.artifact_download_no_app), ChatToastType.ERROR)
        }
    }

    private suspend fun saveArtifactToDownloads(
        context: Context,
        artifact: ArtifactSnapshot
    ): Triple<Uri?, String, String> = withContext(Dispatchers.IO) {
        var staged: File? = null
        var pending: Uri? = null
        var fileName = artifact.name
        try {
            val rawSource = artifact.absoluteUri.ifBlank { artifact.name }
            val temp = File.createTempFile("artifact-", ".part", context.cacheDir)
            staged = temp
            if (!HubMediaResolver.copySourceTo(context, rawSource, temp)) return@withContext Triple(null, "*/*", fileName)

            val sourceName = HubMediaResolver.displayNameOf(rawSource)
            fileName = artifact.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { sourceName }
            if (!fileName.contains('.') && sourceName.contains('.')) fileName += "." + sourceName.substringAfterLast('.')
            fileName = fileName.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("")
                .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "artifact"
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

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AntiGem")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val item = resolver.insert(collection, values) ?: return@withContext Triple(null, mimeType, fileName)
                pending = item
                val out = resolver.openOutputStream(item) ?: throw IOException("Cannot open download")
                out.use { copyFile(temp, it) }
                coroutineContext.ensureActive()
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (resolver.update(item, values, null, null) != 1) throw IOException("Cannot publish download")
                pending = null
                Triple(item, mimeType, fileName)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AntiGem")
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create download directory")
                // Reserve an unused file rather than overwrite an earlier download.
                var target: File? = null
                for (index in 1..10000) {
                    val candidate = if (index == 1) fileName else fileName.substringBeforeLast('.', fileName) + " ($index)." + extension
                    val file = File(dir, candidate)
                    if (file.createNewFile()) { target = file; break }
                }
                val file = target ?: throw IOException("Cannot reserve download name")
                try {
                    file.outputStream().use { out -> copyFile(temp, out); out.fd.sync() }
                    coroutineContext.ensureActive()
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                    Triple(uri, mimeType, file.name)
                } catch (failure: Exception) {
                    file.delete()
                    throw failure
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Triple(null, "*/*", fileName)
        } finally {
            pending?.let { runCatching { context.contentResolver.delete(it, null, null) } }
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
