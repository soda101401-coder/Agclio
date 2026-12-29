package com.agclio.data.backup.remote

import java.io.File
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

    override fun testConnection(): Result<Unit> = backupResult {
        ensureFolderId(createIfMissing = true)
        Unit
    }

    override fun list(): Result<List<RemoteBackupItem>> = backupResult {
        val folderId = ensureFolderId(createIfMissing = false) ?: return@backupResult emptyList()
        val token = accessToken()
        val items = mutableListOf<RemoteBackupItem>()
        var pageToken: String? = null
        val seenPages = mutableSetOf<String>()
        do {
            val q = "'${escapedQuery(folderId)}' in parents and trashed = false and mimeType != '$FOLDER_MIME'"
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
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: throw IOException("Google Drive 文件缺少 ID")
                    val size = obj.optString("size").toLongOrNull() ?: obj.optLong("size", 0L)
                    val modStr = obj.optString("modifiedTime").trim()
                    val modMs = runCatching { Instant.parse(modStr).toEpochMilli() }.getOrDefault(0L)
                    items += RemoteBackupItem(
                        name = name,
                        sizeBytes = size,
                        lastModifiedMs = modMs,
                        remoteId = id,
                    )
                }
                pageToken = root.optString("nextPageToken").takeIf { it.isNotBlank() }
                if (pageToken != null && !seenPages.add(pageToken!!)) throw IOException("Google Drive 返回重复分页令牌")
            }
        } while (!pageToken.isNullOrBlank())
        items.distinctBy { it.remoteId }
    }

    override fun upload(name: String, source: File): Result<Unit> = backupResult {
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

        DriveResumableUpload(client).upload(sessionUri, source, totalBytes)
    }

    override fun download(name: String, target: File): Result<Unit> = backupResult {
        downloadById(uniqueFileId(name), target)
    }

    override fun download(item: RemoteBackupItem, target: File): Result<Unit> = backupResult {
        RemoteBackupFiles.requireBasename(item.name)
        val id = item.remoteId.takeIf { it.isNotBlank() } ?: throw IOException("Google Drive 文件缺少 ID")
        downloadById(id, target)
    }

    private fun downloadById(fileId: String, target: File) {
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

    override fun delete(name: String): Result<Unit> = backupResult {
        deleteById(uniqueFileId(name))
    }

    override fun delete(item: RemoteBackupItem): Result<Unit> = backupResult {
        deleteById(confirmedItemId(item))
    }

    private fun deleteById(fileId: String) {
        val token = accessToken()
        val req = Request.Builder()
            .url("$DRIVE_API/files/${enc(fileId)}")
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty().take(200)
                throw IOException("删除 Google Drive 文件失败 (HTTP ${resp.code}): $err")
            }
        }
    }

    private fun uniqueFileId(name: String): String {
        val cleanName = RemoteBackupFiles.requireBasename(name)
        val folderId = ensureFolderId(createIfMissing = false) ?: throw IOException("Google Drive 目录不存在")
        return findFileIdByName(folderId, cleanName) ?: throw IOException("Google Drive 中找不到文件：$name")
    }

    private fun confirmedItemId(item: RemoteBackupItem): String {
        val name = RemoteBackupFiles.requireBasename(item.name)
        val id = item.remoteId.takeIf { it.isNotBlank() } ?: throw IOException("Google Drive 文件缺少 ID")
        val folderId = ensureFolderId(createIfMissing = false) ?: throw IOException("Google Drive 目录不存在")
        val req = Request.Builder()
            .url("$DRIVE_API/files/${enc(id)}?fields=${enc("id,name,parents,trashed,mimeType")}")
            .header("Authorization", "Bearer ${accessToken()}")
            .get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Google Drive 所选文件不可用 (HTTP ${resp.code})")
            val row = JSONObject(resp.body?.string().orEmpty())
            val parents = row.optJSONArray("parents") ?: throw IOException("Google Drive 文件目录未知")
            if (row.optString("id") != id || row.optString("name") != name ||
                row.optBoolean("trashed", true) || row.optString("mimeType").isBlank() ||
                row.optString("mimeType") == FOLDER_MIME ||
                (0 until parents.length()).none { parents.optString(it) == folderId }) {
                throw IOException("Google Drive 所选文件已变更，请刷新")
            }
        }
        return id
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

    private fun ensureFolderId(createIfMissing: Boolean): String? {
        cachedFolderId?.let { return it }
        val folderName = config.folderName.trim().trim('/').ifEmpty { "Agclio" }
        val token = accessToken()
        val q = "name = '${escapedQuery(folderName)}' and mimeType = '$FOLDER_MIME' and 'root' in parents and trashed = false"
        findUniqueId(q)?.let { found ->
            cachedFolderId = found
            return found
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
        val q = "'${escapedQuery(folderId)}' in parents and name = '${escapedQuery(fileName)}' and trashed = false and mimeType != '$FOLDER_MIME'"
        return findUniqueId(q)
    }

    private fun findUniqueId(q: String): String? {
        val token = accessToken()
        var pageToken: String? = null
        val seen = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        do {
            val url = buildString {
                append("$DRIVE_API/files?q=").append(enc(q))
                append("&fields=").append(enc("nextPageToken,files(id)"))
                append("&pageSize=200")
                pageToken?.let { append("&pageToken=").append(enc(it)) }
            }
            val req = Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("查询 Google Drive 文件失败 (HTTP ${resp.code})")
                val root = JSONObject(resp.body?.string().orEmpty())
                val files = root.optJSONArray("files") ?: throw IOException("Google Drive 未返回文件列表")
                for (i in 0 until files.length()) {
                    val id = files.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
                        ?: throw IOException("Google Drive 文件缺少 ID")
                    ids += id
                    if (ids.size > 1) throw IOException("Google Drive 存在多个同名文件，请先在列表中选择准确文件")
                }
                pageToken = root.optString("nextPageToken").takeIf { it.isNotEmpty() }
                if (pageToken != null && !seen.add(pageToken!!)) throw IOException("Google Drive 返回重复分页令牌")
            }
        } while (pageToken != null)
        return ids.singleOrNull()
    }

    private fun escapedQuery(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")

    companion object {
        private const val DRIVE_API = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD_API = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun enc(v: String): String = URLEncoder.encode(v, Charsets.UTF_8.name())
    }
}
