package com.agclio.data.files

import com.agclio.core.resources.R
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hands files to other apps (video players, galleries, PDF readers, installers, share targets).
 * A file the app can read directly goes through FileProvider as is; anything else (a remote server, a Linux distro's
 * private folder) is first downloaded from the bridge into the app's cache.
 */
object FileOpener {

    private fun authority(context: Context) = "${context.packageName}.fileprovider"

    private fun cacheDir(context: Context) = File(context.cacheDir, "explorer_open").apply { mkdirs() }

    /** Old downloads are cleared so the cache does not grow forever. */
    fun trimCache(context: Context) = CacheJanitor.trim(cacheDir(context))

    /** A content:// URI for [path], downloading it first if needed. */
    /** [onPhone]: a file of this phone's own storage (the Files screen's phone tab), never fetched from the bridge. */
    suspend fun uriFor(context: Context, path: String, size: Long = -1, local: Boolean = false, onProgress: (Float) -> Unit = {}): Result<Uri> {
        return materialize(context, path, size, local, onProgress).mapCatching {
            FileProvider.getUriForFile(context, authority(context), it)
        }
    }

    /** Prepare a real readable file for native viewers. A fresh bridge copy avoids stale same-size builds. */
    suspend fun materialize(context: Context, path: String, size: Long = -1, local: Boolean = false, onProgress: (Float) -> Unit = {}): Result<File> =
        materializeScoped(context, path, if (local) null else com.agclio.data.local.RustPublicServices.homeMutationMarker(listOf(path)), size, local, onProgress)

    suspend fun materializeScoped(context: Context, path: String, homeMarker: String?, size: Long = -1, local: Boolean = false, onProgress: (Float) -> Unit = {}, editorScope: String? = null, shareBatch: File? = null): Result<File> {
        if (editorScope != null && editorScope != com.agclio.data.local.RustPublicServices.editorConnectionScope())
            return Result.failure(java.io.IOException("编辑器所属连接已切换，请重新打开文件。"))
        val source = File(path)
        val shared = if (local || homeMarker != null || editorScope != null) null else com.agclio.data.local.RustPublicServices.sharedReadableFile(path)
        val file = if (local) {
            source
        } else if (shared != null) {
            shared
        } else {
            if (shareBatch == null) trimCache(context)
            val dir = File(shareBatch ?: cacheDir(context), java.util.UUID.randomUUID().toString()).apply { mkdirs() }
            val dest = File(dir, source.name.ifBlank { "file" })
            try {
                val res = FileExplorerApi.downloadScoped(path, dest, homeMarker, editorScope) { done, total ->
                    val t = if (total > 0) total else size
                    if (t > 0) onProgress((done.toFloat() / t).coerceIn(0f, 1f))
                }
                if (!res.ok) {
                    dir.deleteRecursively()
                    return Result.failure(Exception(res.error ?: context.getString(R.string.native_file_download_failed)))
                }
            } catch (e: Exception) {
                dir.deleteRecursively()
                if (e is kotlinx.coroutines.CancellationException) throw e
                return Result.failure(e)
            }
            dest
        }
        return if (file.isFile && file.canRead()) Result.success(file)
            else Result.failure(java.io.IOException(context.getString(R.string.native_file_download_failed)))
    }

    /**
     * Opens in another app chosen by the system. Returns an error message, or null when an app was started.
     * [contentMime] (read from the file's bytes) is used when the name alone does not tell the type.
     */
    fun view(context: Context, uri: Uri, name: String, forceChooser: Boolean = false, contentMime: String? = null): String? {
        val mime = FileKinds.mimeOf(name).let { if (it == "*/*" && !contentMime.isNullOrBlank()) contentMime else it }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            clipData = ClipData.newRawUri(name, uri)
        }
        return try {
            val start = if (forceChooser) Intent.createChooser(intent, context.getString(R.string.native_open_file_with, name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else intent
            context.startActivity(start)
            null
        } catch (_: ActivityNotFoundException) {
            // nothing handles the exact type: let the user pick from anything that opens files
            try {
                val generic = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "*/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(Intent.createChooser(generic, context.getString(R.string.native_open_file_with, name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                null
            } catch (_: Exception) {
                context.getString(R.string.native_file_no_matching_app, name)
            }
        } catch (e: Exception) {
            e.message ?: context.getString(R.string.native_could_not_open, name)
        }
    }

    /** Prepare an entire share under one cache hold, then hand off all URIs together. */
    suspend fun shareFiles(context: Context, files: List<ExplorerEntry>, local: Boolean, onProgress: (Float) -> Unit = {}): String? {
        var batch: File? = null
        var handedOff = false
        try {
            trimCache(context)
            val staging = CacheJanitor.beginShareBatch(cacheDir(context))
            batch = staging
            val uris = files.mapIndexed { index, entry ->
                val marker = if (local) null else com.agclio.data.local.RustPublicServices.homeMutationMarker(listOf(entry.path))
                val file = materializeScoped(context, entry.path, marker, entry.size, local,
                    onProgress = { onProgress((index + it) / files.size) }, shareBatch = staging)
                    .getOrElse { return context.getString(R.string.workspace_file_could_not_share, entry.name) }
                FileProvider.getUriForFile(context, authority(context), file) to entry.name
            }
            return share(context, uris).also { handedOff = it == null }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return e.message ?: context.getString(R.string.native_file_could_not_share)
        } finally {
            batch?.let { CacheJanitor.finishShareBatch(it, handedOff) }
        }
    }

    fun share(context: Context, uris: List<Pair<Uri, String>>): String? {
        if (uris.isEmpty()) return context.getString(R.string.native_file_nothing_to_share)
        val mimes = uris.map { FileKinds.mimeOf(it.second) }.distinct()
        val mime = when {
            mimes.size == 1 -> mimes.first()
            mimes.all { it.startsWith("image/") } -> "image/*"
            mimes.all { it.startsWith("video/") } -> "video/*"
            else -> "*/*"
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris.first().first) }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply { putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.map { it.first })) }
        }.apply {
            type = mime
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(uris.first().second, uris.first().first).also { c -> uris.drop(1).forEach { c.addItem(ClipData.Item(it.first)) } }
        }
        return try {
            context.startActivity(Intent.createChooser(intent, if (uris.size == 1) context.getString(R.string.native_share_file, uris.first().second) else context.getString(R.string.native_share_files, uris.size)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            null
        } catch (e: Exception) {
            e.message ?: context.getString(R.string.native_file_could_not_share)
        }
    }
}
