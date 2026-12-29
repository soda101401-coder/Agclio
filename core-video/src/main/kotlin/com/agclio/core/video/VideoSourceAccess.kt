package com.agclio.core.video

import androidx.core.content.FileProvider
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Generated assets used to live directly below filesDir. Keep those draft URIs readable in place. */
enum class VideoMediaFolder(private val nameOnDisk: String) {
    COVER("video-covers"),
    RECORDING("video-voiceovers"),
    VOICEOVER("video_voiceovers"),
    STEMS("video-stems");

    fun directory(context: Context) = File(context.filesDir, "video_imports/$nameOnDisk")
    internal fun originalDirectory(context: Context) = File(context.filesDir, nameOnDisk)
}

/** One source authority for export and frame extraction. */
internal object VideoSourceAccess {
    private const val MAX_DURABLE_COPY_BYTES = 512L * 1024L * 1024L

    data class DurableSourceResult(
        val uri: Uri,
        val warning: String? = null,
    )

    /** The caller has resolved this asset in the claimed immutable plan. */
    fun authorizedRegisteredAsset(context: Context, raw: String?): Uri {
        val candidate = raw?.let(Uri::parse)?.takeIf { it.scheme == "file" && it.authority.isNullOrEmpty() }
            ?.path?.let(::File)
        val broll = candidate?.let { registeredBrollFile(context.applicationContext.filesDir, it) }
        return broll?.let(Uri::fromFile) ?: authorized(context, raw)
    }

    fun ownExport(context: Context, rawPath: String): Uri? {
        val uri = Uri.parse(rawPath)
        val name = uri.lastPathSegment
        if (!name.isNullOrBlank() && name == File(name).name) {
            val dir = VideoExportHost.exportDirectory(context).canonicalFile
            val output = File(dir, name).canonicalFile
            if (output.parentFile == dir && output.isFile &&
                FileProvider.getUriForFile(context, context.packageName + ".fileprovider", output) == uri
            ) return Uri.fromFile(output)
        }
        return null
    }

    fun authorized(context: Context, raw: String?): Uri {
        val uri = Uri.parse(requireNotNull(raw) { "视频工程没有源文件 URI" })
        when (uri.scheme) {
            "content" -> {
                val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission } ||
                    context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
                check(granted) { "源视频访问授权已失效，请重新选择源文件" }
            }
            "file" -> {
                val file = File(requireNotNull(uri.path)).canonicalFile
                val imports = listOf(File(context.filesDir, "video_imports"), File(context.cacheDir, "video_imports"))
                val imported = imports.any { file.toPath().startsWith(it.canonicalFile.toPath()) }
                val legacy = VideoMediaFolder.entries.any { file.parentFile == it.originalDirectory(context) }
                check((imported || legacy) && file.isFile) {
                    "源视频不是已导入的本地文件或已不存在"
                }
                return Uri.fromFile(file)
            }
            else -> error("视频工程必须引用已授权的本地源文件")
        }
        return uri
    }

    /**
     * Ensures [uri] remains readable across app restarts.
     * - If the provider grants a persistable SAF read permission, keeps zero-copy `content://`.
     * - If the picker only grants a transient URI (e.g. Android Photo Picker or chat shares),
     *   copies bounded files into `filesDir/video_imports` so reopening the project never breaks.
     */
    suspend fun ensureDurableSourceUri(
        context: Context,
        uri: Uri,
        maxCopyBytes: Long = MAX_DURABLE_COPY_BYTES,
    ): DurableSourceResult = withContext(Dispatchers.IO) {
        if (uri.scheme != "content") {
            return@withContext DurableSourceResult(uri)
        }
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val hasPersisted = runCatching {
            resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        }.getOrDefault(false)
        if (hasPersisted) {
            return@withContext DurableSourceResult(uri)
        }

        val (displayName, reportedSize) = queryNameAndSize(appContext, uri)
        if (reportedSize != null && reportedSize > maxCopyBytes) {
            return@withContext DurableSourceResult(
                uri = uri,
                warning = "相册仅授予临时权限且文件较大，重启应用后可能需要重新选择此源文件。",
            )
        }

        val ext = inferExtension(displayName, resolver.getType(uri))
        val fingerprint = sha256Prefix("${uri}|${displayName.orEmpty()}|${reportedSize ?: -1L}")
        val importDir = File(appContext.filesDir, "video_imports").apply { mkdirs() }
        val target = File(importDir, "saf_${fingerprint}${ext}")
        if (target.isFile && target.length() > 0L && (reportedSize == null || target.length() == reportedSize)) {
            return@withContext DurableSourceResult(Uri.fromFile(target))
        }

        val partial = File(importDir, "saf_${fingerprint}_${System.nanoTime()}.part")
        var copied = false
        try {
            val input = resolver.openInputStream(uri)
                ?: return@withContext DurableSourceResult(
                    uri = uri,
                    warning = "相册仅授予临时访问权限，重启应用后可能需要重新选择源文件。",
                )
            var total = 0L
            input.use { stream ->
                FileOutputStream(partial).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > maxCopyBytes) {
                            return@withContext DurableSourceResult(
                                uri = uri,
                                warning = "相册仅授予临时权限且文件较大，重启应用后可能需要重新选择此源文件。",
                            )
                        }
                        out.write(buf, 0, read)
                    }
                }
            }
            if (total <= 0L) {
                return@withContext DurableSourceResult(uri)
            }
            if (target.exists()) target.delete()
            if (partial.renameTo(target)) {
                copied = true
                DurableSourceResult(Uri.fromFile(target))
            } else {
                DurableSourceResult(uri)
            }
        } catch (err: Exception) {
            if (err is kotlinx.coroutines.CancellationException) throw err
            DurableSourceResult(
                uri = uri,
                warning = "相册仅授予临时访问权限，重启应用后可能需要重新选择源文件。",
            )
        } finally {
            if (!copied) {
                runCatching { partial.delete() }
            }
        }
    }

    private fun queryNameAndSize(context: Context, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).takeIf { it > 0L }
                    }
                }
            }
        }
        return name to size
    }

    private fun inferExtension(displayName: String?, mimeType: String?): String {
        val cleanName = displayName?.trim().orEmpty()
        val dotIdx = cleanName.lastIndexOf('.')
        if (dotIdx > 0 && dotIdx < cleanName.lastIndex) {
            val ext = cleanName.substring(dotIdx).lowercase()
            if (ext.length in 2..6 && ext.drop(1).all { it.isLetterOrDigit() }) {
                return ext
            }
        }
        val mime = mimeType?.lowercase().orEmpty()
        return when {
            mime.contains("quicktime") -> ".mov"
            mime.contains("webm") -> ".webm"
            mime.contains("matroska") -> ".mkv"
            mime.contains("wav") -> ".wav"
            mime.contains("mpeg") || mime.contains("mp3") -> ".mp3"
            mime.contains("mp4a") || mime.contains("aac") || mime.contains("m4a") -> ".m4a"
            mime.contains("png") -> ".png"
            mime.contains("jpeg") || mime.contains("jpg") -> ".jpg"
            mime.contains("webp") -> ".webp"
            else -> ".mp4"
        }
    }

    private fun sha256Prefix(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                append("0123456789abcdef"[b ushr 4])
                append("0123456789abcdef"[b and 0x0F])
            }
        }
    }
}
