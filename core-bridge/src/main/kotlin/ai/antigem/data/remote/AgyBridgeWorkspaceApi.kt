package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService.Companion.TAG
import ai.antigem.data.remote.AgyBridgeService.ExportedArchiveResult
import ai.antigem.data.remote.core.AgyCsrfManager
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ToolCall
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal suspend fun AgyBridgeService.downloadConversationArchiveImpl(
    conversationId: String,
    httpBaseUrl: String
): Result<ExportedArchiveResult> = withContext(Dispatchers.IO) {
    try {
        if (LocalServerManager.ownsAgyHub()) {
            check(httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
            val owner = LocalServerManager.agyHubRpcBindingForCascade(conversationId)
                ?: error("会话所属 AGY 环境未连接")
            val archive = LocalServerManager.withStoppedAgyHubStore(
                { AgyAccounts.replyRunningForRuntime(owner.runtimeId) || AgyAccounts.busyForRuntime(owner.runtimeId) },
                runtimeId = owner.runtimeId) { home ->
                ai.antigem.data.local.AgyNativeConversationArchive.export(home, conversationId)
            }
            val name = archive.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            return@withContext Result.success(ExportedArchiveResult(archive.bytes, "${name}_${stamp}.antigem", archive.title))
        }
        if (RemoteServerManager.usesManagedRustAgy()) {
            val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
            val framed = AuthPreferences.currentFramedHeader
            check(httpBaseUrl.trimEnd('/') == base)
            check(!AgyAccounts.replyRunning() && !AgyAccounts.busy.value) { "请先结束 AGY 运行任务及账户操作。" }
            val observed = checkNotNull(observeRemoteHub(remoteHubCall("status"))) { "Rust Hub is not ready" }
            fun verify() = check(RemoteServerManager.usesManagedRustAgy() &&
                base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                framed == AuthPreferences.currentFramedHeader) { "远程 Hub 连接已变化" }
            verify()
            check(!AgyAccounts.replyRunning() && !AgyAccounts.busy.value) { "请先结束 AGY 运行任务及账户操作。" }
            val payload = JSONObject().put("generation", observed.generation)
                .put("csrf", observed.csrf).put("id", conversationId)
            val request = Request.Builder().url("$base/api/agy/hub/archive/export")
                .post(payload.toString().toRequestBody(jsonMediaType)).build()
            val bytes = try {
                client.newBuilder().retryOnConnectionFailure(false).readTimeout(180, TimeUnit.SECONDS)
                    .build().newCall(request).execute().use { response ->
                        check(response.isSuccessful) { "HTTP ${response.code}: 远程会话导出未确认" }
                        val body = checkNotNull(response.body)
                        check(body.contentLength() in 1L..(128L * 1024 * 1024)) { "无效或过大的远程归档" }
                        body.bytes()
                    }
            } finally {
                if (RemoteServerManager.usesManagedRustAgy() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                    framed == AuthPreferences.currentFramedHeader)
                    AgyCsrfManager.clearIfCurrent(observed.csrf)
            }
            verify()
            val title = java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
                check(zip.nextEntry?.name == "manifest.json") { "无效的远程归档清单" }
                val buffer = ByteArray(65537)
                var n = 0
                while (n < buffer.size) {
                    val read = zip.read(buffer, n, buffer.size - n)
                    if (read < 0) break
                    n += read
                }
                check(n in 1..65536)
                val manifest = JSONObject(String(buffer, 0, n, Charsets.UTF_8))
                check(manifest.optString("format") == "antigem_chat_archive" &&
                    manifest.optInt("version") == 1 && manifest.optString("conversation_id") == conversationId)
                manifest.optString("title").ifBlank { conversationId }
            }
            val name = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            return@withContext Result.success(ExportedArchiveResult(bytes, "${name}_${stamp}.antigem", title))
        }
        val request = Request.Builder()
            .url("$httpBaseUrl/api/conversations/$conversationId/export")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@withContext Result.failure(Exception("HTTP ${response.code}"))
            }
            val bytes = response.body?.bytes() ?: ByteArray(0)
            val title = response.header("X-Conversation-Title") ?: conversationId
            val contentDisposition = response.header("Content-Disposition") ?: ""
            var filename = ""
            val fnMatch = Regex("filename=\"?([^\";]+)\"?").find(contentDisposition)
            if (fnMatch != null) {
                filename = fnMatch.groupValues[1]
            }
            if (filename.isBlank()) {
                val sanitized = title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40).ifBlank { "conversation" }
                val timeStamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
                filename = "${sanitized}_${timeStamp}.antigem"
            }

            Result.success(ExportedArchiveResult(bytes, filename, title))
        }
    } catch (e: Exception) {
        Log.e(TAG, "downloadConversationArchive failed: ${e.message}")
        Result.failure(e)
    }
}

internal suspend fun AgyBridgeService.restoreConversationArchiveImpl(
    archiveBytes: ByteArray,
    httpBaseUrl: String
): Result<AgyConversationSummary> = withContext(Dispatchers.IO) {
    try {
        if (LocalServerManager.ownsAgyHub()) {
            check(httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
            if (!ai.antigem.data.local.AgyNativeConversationArchive.isZip(archiveBytes)) {
                return@withContext Result.failure(IllegalArgumentException("HTTP 400: not a native archive"))
            }
            // Only lack of a ready owner is retryable by the launch import UI.
            if (LocalServerManager.currentAgyHubRpcBinding() == null) {
                return@withContext Result.failure(IllegalStateException("Rust Hub is not ready"))
            }
            val restored = try {
                LocalServerManager.withStoppedAgyHubStore(
                    { AgyAccounts.replyRunning() || AgyAccounts.busy.value }) { home ->
                    ai.antigem.data.local.AgyNativeConversationArchive.restore(home, archiveBytes)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return@withContext Result.failure(IllegalStateException("HTTP 409: " +
                    (failure.message ?: "Native archive operation failed"), failure))
            }
            return@withContext Result.success(AgyConversationSummary(
                id = restored.id, title = restored.title, createdAt = restored.timestamp,
                stepsCount = restored.steps, isRunning = false, lastActivity = restored.timestamp))
        }
        val body = archiveBytes.toRequestBody("application/octet-stream".toMediaType())
        val request = Request.Builder()
            .url("$httpBaseUrl/api/conversations/restore")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@withContext Result.failure(Exception("HTTP ${response.code}: ${response.body?.string()}"))
            }
            val responseStr = response.body?.string() ?: "{}"
            val json = JSONObject(responseStr)
            val convObj = json.optJSONObject("conversation") ?: json
            val summary = AgyConversationSummary(
                id = convObj.optString("id", convObj.optString("conversation_id", "")),
                title = convObj.optString("title", "Restored Chat"),
                createdAt = convObj.optString("created_at", ""),
                stepsCount = convObj.optInt("steps_count", 1),
                isRunning = false,
                lastActivity = convObj.optString("lastActivity").takeIf { it.isNotBlank() }
            )
            Result.success(summary)
        }
    } catch (e: Exception) {
        Log.e(TAG, "restoreConversationArchive failed: ${e.message}")
        Result.failure(e)
    }
}

internal suspend fun AgyBridgeService.cloneRepositoryImpl(
    repoUrl: String,
    name: String,
    httpBaseUrl: String,
    onLine: (String) -> Unit
): Int = withContext(Dispatchers.IO) {
    try {
        val payload = JSONObject().put("url", repoUrl).put("name", name).toString()
        val request = Request.Builder()
            .url("${httpBaseUrl.trimEnd('/')}/api/git/clone")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        // a clone can take minutes: no read timeout, the server ends the stream
        client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val err = runCatching { JSONObject(response.body?.string().orEmpty()).optString("error") }.getOrNull()
                onLine("❌ Error: ${err?.takeIf { it.isNotBlank() } ?: "the server answered HTTP ${response.code} (is the bridge up to date?)"}")
                return@withContext 1
            }
            var exit = -1
            response.body?.source()?.let { source ->
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.startsWith("ANTIGEM_EXIT=")) exit = line.removePrefix("ANTIGEM_EXIT=").trim().toIntOrNull() ?: 1
                    if (line.startsWith("ANTIGEM_CLONED_PATH=")) exit = 0
                    onLine(line)
                }
            }
            if (exit < 0) 1 else exit
        }
    } catch (e: Exception) {
        onLine("❌ Error: ${e.message}")
        1
    }
}
