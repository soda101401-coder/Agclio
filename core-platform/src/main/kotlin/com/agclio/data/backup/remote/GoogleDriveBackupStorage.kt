package com.agclio.data.backup.remote

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class GoogleDriveBackupConfig(
    val clientId: String,
    val clientSecret: String = "",
    val refreshToken: String,
    val folderName: String = "Agclio",
)

/**
 * Zero-GMS Google Drive REST API v3 implementation of [BackupRemoteStorage].
 *
 * - Operates strictly inside an app-created folder (`drive.file` non-sensitive scope).
 * - Automatically refreshes short-lived access tokens from the encrypted `refreshToken`.
 * - Uses Google Drive Resumable Upload in 8 MB chunks so large video draft bundles survive
 *   transient network hiccups without exhausting mobile RAM.
 */
class GoogleDriveBackupStorage(
    private val config: GoogleDriveBackupConfig,
    private val client: OkHttpClient = defaultBackupHttpClient(),
) : BackupRemoteStorage {

    @Volatile private var cachedAccessToken: String = ""
    @Volatile private var tokenExpiresAtMs: Long = 0L
    @Volatile private var cachedFolderId: String? = null

    private fun accessToken(): String {
        val now = System.currentTimeMillis()
        if (cachedAccessToken.isNotBlank() && now < tokenExpiresAtMs - 60_000L) {
            return cachedAccessToken
        }
        synchronized(this) {
            val recheckNow = System.currentTimeMillis()
            if (cachedAccessToken.isNotBlank() && recheckNow < tokenExpiresAtMs - 60_000L) {
                return cachedAccessToken
            }
            val (token, expiresAt) = GoogleDriveOAuth.refreshAccessToken(
                client = client,
                clientId = config.clientId,
                clientSecret = config.clientSecret,
                refreshToken = config.refreshToken,
            )
            cachedAccessToken = token
            tokenExpiresAtMs = expiresAt
            return token
        }
    }

    override fun testConnection(): Result<Unit> = runCatching {
        ensureFolderId(createIfMissing = true)
        Unit
    }

    override fun list(): Result<List<RemoteBackupItem>> = runCatching {
        val folderId = ensureFolderId(createIfMissing = false) ?: return@runCatching emptyList()
        val token = accessToken()
        val items = mutableListOf<RemoteBackupItem>()
        var pageToken: String? = null
        do {
            val q = "'$folderId' in parents and trashed = false and mimeType != '$FOLDER_MIME'"
            val url = buildString {
                append("$DRIVE_API/files?q=").append(enc(q))
                append("&fields=").append(enc("nextPageToken,files(id,name,size,modifiedTime)"))
                append("&pageSize=200")
                if (!pageToken.isNullOrBlank()) {
                    append("&pageToken=").append(enc(pageToken!!))
                }
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("读取 Google Drive 列表失败 (HTTP ${resp.code}): ${raw.take(200)}")
                }
                val root = JSONObject(raw)
                val files = root.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val obj = files.optJSONObject(i) ?: continue
                    val name = obj.optString("name")
                    if (!RemoteBackupFiles.isBasename(name)) continue
                    val size = obj.optString("size").toLongOrNull() ?: obj.optLong("size", 0L)
                    val modStr = obj.optString("modifiedTime").trim()
                    val modMs = runCatching { Instant.parse(modStr).toEpochMilli() }.getOrDefault(0L)
                    items += RemoteBackupItem(
                        name = name,
                        sizeBytes = size,
                        lastModifiedMs = modMs,
                    )
                }
                pageToken = root.optString("nextPageToken").takeIf { it.isNotBlank() }
            }
        } while (!pageToken.isNullOrBlank())
        items
    }

    override fun upload(name: String, source: File): Result<Unit> = runCatching {
        require(source.isFile) { "待上传文件不存在：${source.absolutePath}" }
        val cleanName = RemoteBackupFiles.requireBasename(name)
        val folderId = ensureFolderId(createIfMissing = true)
            ?: throw IOException("无法定位 Google Drive 目录")
        val existingId = findFileIdByName(folderId, cleanName)
        val totalBytes = source.length()
        val sessionUri = startResumableSession(
            folderId = folderId,
            fileName = cleanName,
            existingFileId = existingId,
            totalBytes = totalBytes,
        )

        if (totalBytes == 0L) {
            uploadChunkWithRetry(sessionUri, ByteArray(0), 0, 0L, 0L)
            return@runCatching
        }

        val chunkBuf = ByteArray(CHUNK_SIZE_BYTES)
        FileInputStream(source).use { input ->
            var offset = 0L
            while (offset < totalBytes) {
                var filled = 0
                while (filled < chunkBuf.size && offset + filled < totalBytes) {
                    val n = input.read(chunkBuf, filled, chunkBuf.size - filled)
                    if (n < 0) break
                    filled += n
                }
                if (filled <= 0) break
                uploadChunkWithRetry(sessionUri, chunkBuf, filled, offset, totalBytes)
                offset += filled.toLong()
            }
        }
    }

    override fun download(name: String, target: File): Result<Unit> = runCatching {
        val cleanName = RemoteBackupFiles.requireBasename(name)
        val folderId = ensureFolderId(createIfMissing = false)
            ?: throw IOException("Google Drive 目录不存在")
        val fileId = findFileIdByName(folderId, cleanName)
            ?: throw IOException("Google Drive 中找不到文件：$name")
        val token = accessToken()
        val url = "$DRIVE_API/files/${enc(fileId)}?alt=media"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()

        target.parentFile?.mkdirs()
        val partial = File(target.parentFile, "${target.name}.${System.nanoTime()}.part")
        var ok = false
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty().take(200)
                    throw IOException("下载 Google Drive 文件失败 (HTTP ${resp.code}): $err")
                }
                val body = resp.body ?: throw IOException("Google Drive 返回空响应体")
                FileOutputStream(partial).use { out ->
                    body.byteStream().use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                }
            }
            java.nio.file.Files.move(partial.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            ok = true
        } finally {
            if (!ok) runCatching { partial.delete() }
        }
    }

    override fun delete(name: String): Result<Unit> = runCatching {
        val cleanName = RemoteBackupFiles.requireBasename(name)
        val folderId = ensureFolderId(createIfMissing = false) ?: return@runCatching
        val fileId = findFileIdByName(folderId, cleanName) ?: return@runCatching
        val token = accessToken()
        val req = Request.Builder()
            .url("$DRIVE_API/files/${enc(fileId)}")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                val err = resp.body?.string().orEmpty().take(200)
                throw IOException("删除 Google Drive 文件失败 (HTTP ${resp.code}): $err")
            }
        }
    }

    private fun startResumableSession(
        folderId: String,
        fileName: String,
        existingFileId: String?,
        totalBytes: Long,
    ): String {
        val token = accessToken()
        val meta = JSONObject().apply {
            put("name", fileName)
            if (existingFileId == null) {
                put("parents", JSONArray().put(folderId))
            }
        }
        val url = if (existingFileId == null) {
            "$UPLOAD_API/files?uploadType=resumable"
        } else {
            "$UPLOAD_API/files/${enc(existingFileId)}?uploadType=resumable"
        }
        val body = meta.toString().toRequestBody(JSON_MEDIA_TYPE)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("X-Upload-Content-Type", "application/octet-stream")
            .header("X-Upload-Content-Length", totalBytes.toString())
        val req = if (existingFileId == null) reqBuilder.post(body).build() else reqBuilder.patch(body).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty().take(200)
                throw IOException("初始化 Google Drive 断点续传会话失败 (HTTP ${resp.code}): $err")
            }
            return resp.header("Location")?.takeIf { it.isNotBlank() }
                ?: throw IOException("Google Drive 未返回上传会话 Location")
        }
    }

    private fun uploadChunkWithRetry(
        sessionUri: String,
        buffer: ByteArray,
        length: Int,
        offset: Long,
        totalBytes: Long,
    ) {
        val isFinal = offset + length >= totalBytes
        val rangeHeader = if (totalBytes == 0L) {
            "bytes */0"
        } else {
            "bytes $offset-${offset + length - 1}/$totalBytes"
        }
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                val req = Request.Builder()
                    .url(sessionUri)
                    .header("Content-Range", rangeHeader)
                    .put(buffer.toRequestBody(OCTET_MEDIA_TYPE, 0, length))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code == 200 || code == 201 || (!isFinal && code == 308)) {
                        return
                    }
                    val err = resp.body?.string().orEmpty().take(200)
                    throw IOException("Google Drive 分片上传失败 (HTTP $code): $err")
                }
            } catch (e: IOException) {
                lastError = e
                if (attempt == 0) Thread.sleep(400L)
            }
        }
        throw lastError ?: IOException("Google Drive 上传失败")
    }

    private fun ensureFolderId(createIfMissing: Boolean): String? {
        cachedFolderId?.let { return it }
        val folderName = config.folderName.trim().trim('/').ifEmpty { "Agclio" }
        val escaped = folderName.replace("'", "\\'")
        val token = accessToken()
        val q = "name = '$escaped' and mimeType = '$FOLDER_MIME' and 'root' in parents and trashed = false"
        val searchUrl = "$DRIVE_API/files?q=${enc(q)}&fields=${enc("files(id,name)")}&pageSize=5"
        val searchReq = Request.Builder()
            .url(searchUrl)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        client.newCall(searchReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("连接 Google Drive 失败 (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val files = JSONObject(raw).optJSONArray("files")
            if (files != null && files.length() > 0) {
                val found = files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() }
                if (found != null) {
                    cachedFolderId = found
                    return found
                }
            }
        }
        if (!createIfMissing) return null

        val meta = JSONObject().apply {
            put("name", folderName)
            put("mimeType", FOLDER_MIME)
        }
        val createReq = Request.Builder()
            .url("$DRIVE_API/files?fields=id")
            .header("Authorization", "Bearer $token")
            .post(meta.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(createReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("创建 Google Drive 目录失败 (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val id = JSONObject(raw).optString("id").takeIf { it.isNotBlank() }
                ?: throw IOException("创建目录未返回 ID")
            cachedFolderId = id
            return id
        }
    }

    private fun findFileIdByName(folderId: String, fileName: String): String? {
        val escaped = fileName.replace("'", "\\'")
        val token = accessToken()
        val q = "'$folderId' in parents and name = '$escaped' and trashed = false"
        val url = "$DRIVE_API/files?q=${enc(q)}&fields=${enc("files(id)")}&pageSize=5"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("查询 Google Drive 文件失败 (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val files = JSONObject(raw).optJSONArray("files")
            if (files != null && files.length() > 0) {
                return files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() }
            }
            return null
        }
    }

    companion object {
        private const val DRIVE_API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val CHUNK_SIZE_BYTES = 8 * 1024 * 1024 // 8 MB (multiple of 256 KB required by Google Drive)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()

        private fun enc(v: String): String = URLEncoder.encode(v, Charsets.UTF_8.name())
    }
}
