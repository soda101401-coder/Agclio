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

internal suspend fun AgyBridgeService.fetchConversationsImpl(
    searchQuery: String?,
    page: Int,
    limit: Int,
    httpBaseUrl: String
): Result<List<AgyConversationSummary>> = withContext(Dispatchers.IO) {
    try {
        val qParam =
            if (!searchQuery.isNullOrBlank()) "&q=${java.net.URLEncoder.encode(searchQuery, "UTF-8")}" else ""
        val request = Request.Builder()
            .url("$httpBaseUrl/api/conversations?page=$page&limit=$limit$qParam")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@withContext Result.failure(Exception("HTTP ${response.code}"))
            }
            val body = response.body?.string() ?: "{}"
            val json = JSONObject(body)
            val arr = json.optJSONArray("conversations") ?: JSONArray()
            val list = mutableListOf<AgyConversationSummary>()

            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    AgyConversationSummary(
                        id = obj.getString("id"),
                        title = obj.optString("title", "Conversation"),
                        createdAt = obj.optString("created_at", ""),
                        stepsCount = obj.optInt("steps_count", 0),
                        isRunning = obj.optBoolean("isRunning", false),
                        lastActivity = obj.optString("lastActivity").takeIf { it.isNotBlank() }
                    )
                )
            }
            Result.success(list)
        }
    } catch (e: Exception) {
        Log.e(TAG, "fetchConversations failed: ${e.message}")
        Result.failure(e)
    }
}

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

internal suspend fun AgyBridgeService.uploadAttachmentImpl(
    filename: String,
    base64Data: String,
    projectPath: String?,
    httpBaseUrl: String
): Result<ai.antigem.domain.model.ChatAttachment> = withContext(Dispatchers.IO) {
    try {
        val payload = JSONObject().apply {
            put("filename", filename)
            put("base64Data", base64Data)
            if (!projectPath.isNullOrBlank()) {
                put("projectPath", projectPath)
            }
        }.toString()

        val request = Request.Builder()
            .url("$httpBaseUrl/api/upload")
            .tag(ai.antigem.data.local.RustPublicServices.AttachmentRequest::class.java,
                ai.antigem.data.local.RustPublicServices.AttachmentRequest)
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@withContext Result.failure(Exception("Upload HTTP ${response.code}"))
            }
            val body = response.body?.string() ?: "{}"
            val obj = JSONObject(body)
            val att = ai.antigem.domain.model.ChatAttachment(
                id = obj.optString("id", "att_${System.currentTimeMillis()}"),
                name = obj.optString("name", filename),
                path = obj.optString("path", ""),
                isImage = obj.optBoolean("isImage", false),
                size = obj.optLong("size", 0L),
                url = obj.optString("url", "").let { value ->
                    if (value.startsWith("/attachments/project/")) httpBaseUrl.trimEnd('/') + value else value
                }
            )
            Result.success(att)
        }
    } catch (e: Exception) {
        Log.e(TAG, "uploadAttachment failed: ${e.message}")
        Result.failure(e)
    }
}

internal suspend fun AgyBridgeService.fetchConversationMessagesImpl(
    conversationId: String,
    httpBaseUrl: String
): Result<List<ChatMessage>> = withContext(Dispatchers.IO) {
    try {
        val request = Request.Builder()
            .url("$httpBaseUrl/api/conversations/$conversationId")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@withContext Result.failure(Exception("HTTP ${response.code}"))
            }
            val body = response.body?.string() ?: "{}"
            val json = JSONObject(body)
            val arr = json.optJSONArray("messages") ?: JSONArray()
            val chatMessages = mutableListOf<ChatMessage>()

            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val roleStr = obj.optString("role", "user")
                val role =
                    if (roleStr == "agent" || roleStr == "assistant") ai.antigem.domain.model.MessageRole.ASSISTANT
                    else ai.antigem.domain.model.MessageRole.USER
                val content = obj.optString("content", "")
                val thinking = obj.optString("thinking").takeIf { it.isNotBlank() }

                val toolCallsList = mutableListOf<ToolCall>()
                val toolsArr = obj.optJSONArray("tool_calls")
                if (toolsArr != null) {
                    for (t in 0 until toolsArr.length()) {
                        val toolObj = toolsArr.optJSONObject(t) ?: continue
                        val toolId = toolObj.optString("id").ifBlank { "tool_${conversationId}_$t" }
                        val toolName = toolObj.optString("name").ifBlank { toolObj.optString("tool_name", "tool") }
                        val toolCmd = toolObj.optString("command").ifBlank {
                            toolObj.optJSONObject("args")?.toString() ?: toolObj.optJSONObject("parameters")
                                ?.toString() ?: ""
                        }
                        val toolOut = toolObj.optString("output", "")
                        val toolStatus = toolObj.optString("status", "SUCCESS")
                        toolCallsList.add(
                            ToolCall(
                                id = toolId,
                                name = toolName,
                                command = toolCmd,
                                status = toolStatus,
                                output = toolOut
                            )
                        )
                    }
                }

                val rawContent = obj.optString("rawContent").takeIf { it.isNotBlank() && it != "null" }
                val contextSummary = obj.optString("contextSummary").takeIf { it.isNotBlank() && it != "null" }
                val stepIndex = if (obj.has("stepIndex")) obj.optInt("stepIndex") else null

                var tokenUsage: ai.antigem.domain.model.TokenUsage? = null
                val usageObj = obj.optJSONObject("tokenUsage")
                if (usageObj != null) {
                    val inTok = usageObj.optInt("inputTokens", 0)
                    val outTok = usageObj.optInt("outputTokens", 0)
                    val cacheTok = usageObj.optInt("cacheReadTokens", 0)
                    val totalTok = usageObj.optInt("totalTokens", inTok + outTok)
                    val dur = (obj.optDouble("durationSeconds", 0.0) * 1000).toLong()
                    tokenUsage = ai.antigem.domain.model.TokenUsage(
                        promptTokens = inTok,
                        outputTokens = outTok,
                        cachedTokens = cacheTok,
                        totalTokens = totalTok,
                        durationMs = dur
                    )
                }

                chatMessages.add(
                    ChatMessage(
                        id = "msg_${conversationId}_$i",
                        conversationId = conversationId,
                        role = role,
                        content = content,
                        thoughtText = thinking,
                        toolCalls = toolCallsList,
                        isStreaming = false,
                        rawContent = rawContent,
                        contextSummary = contextSummary,
                        stepIndex = stepIndex,
                        tokenUsage = tokenUsage
                    )
                )
            }

            Result.success(chatMessages)
        }
    } catch (e: Exception) {
        Log.e(TAG, "fetchConversationMessages failed: ${e.message}")
        Result.failure(e)
    }
}

internal suspend fun AgyBridgeService.fetchProjectsImpl(httpBaseUrl: String): Result<List<AgyProjectSummary>> =
    withContext(Dispatchers.IO) {
        try {
            if (!awaitBridgeReady()) {
                return@withContext Result.failure(Exception("IDE 桥接离线"))
            }
            val request = Request.Builder()
                .url("$httpBaseUrl/api/projects")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}"))
                }
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)
                val arr = json.optJSONArray("projects") ?: JSONArray()
                val list = mutableListOf<AgyProjectSummary>()

                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        AgyProjectSummary(
                            name = obj.getString("name"),
                            path = obj.getString("path")
                        )
                    )
                }
                Result.success(list)
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchProjects failed: ${e.message}")
            Result.failure(e)
        }
    }

internal suspend fun AgyBridgeService.prewarmImpl(
    conversationId: String?,
    model: String,
    workspaceDir: String?,
    httpBaseUrl: String
) = withContext(Dispatchers.IO) {
    try {
        val targetId = conversationId ?: "new"
        val payload = JSONObject().apply {
            put("model", model)
            if (!workspaceDir.isNullOrBlank()) {
                put("workspaceDir", workspaceDir)
            }
        }.toString()

        val request = Request.Builder()
            .url("$httpBaseUrl/api/conversations/$targetId/warm")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { }
    } catch (e: Exception) {
        Log.w(TAG, "prewarm failed (non-fatal): ${e.message}")
    }
}

internal suspend fun AgyBridgeService.fetchActiveInstancesImpl(httpBaseUrl: String): Result<List<AgyActiveInstance>> =
    withContext(Dispatchers.IO) {
        // Native Hub has one supervised process, not the removed Go
        // per-conversation process pool. Native terminals are listed separately.
        if (LocalServerManager.ownsAgyHub() &&
            httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) {
            return@withContext if (LocalServerManager.currentAgyHubRpcBinding() != null)
                Result.success(emptyList())
            else Result.failure(IllegalStateException("Rust Hub RPC is not ready"))
        }
        if (RemoteServerManager.usesManagedRustAgy() &&
            httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) {
            // The remote fixed Hub also has no per-conversation Go process pool.
            // Actual running conversations are projected by the native summaries stream.
            return@withContext if (awaitHubReady() && RemoteServerManager.usesManagedRustAgy() &&
                httpBaseUrl.trimEnd('/') == AuthPreferences.currentBridgeHttpUrl.trimEnd('/'))
                Result.success(emptyList())
            else Result.failure(IllegalStateException("Rust Hub RPC is not ready"))
        }
        try {
            if (!awaitBridgeReady()) {
                return@withContext Result.failure(Exception("IDE 桥接离线"))
            }
            val request = Request.Builder()
                .url("$httpBaseUrl/api/instances")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${response.code}"))
                }
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)
                val arr = json.optJSONArray("instances") ?: JSONArray()
                val list = mutableListOf<AgyActiveInstance>()

                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        AgyActiveInstance(
                            conversationId = obj.getString("conversationId"),
                            model = obj.optString("model", ""),
                            workspaceDir = obj.optString("workspaceDir", ""),
                            pid = obj.optLong("pid", 0),
                            uptimeSeconds = obj.optLong("uptimeSeconds", 0),
                            isBusy = obj.optBoolean("isBusy", false)
                        )
                    )
                }
                Result.success(list)
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchActiveInstances failed: ${e.message}")
            Result.failure(e)
        }
    }

internal suspend fun AgyBridgeService.terminateInstanceImpl(
    conversationId: String,
    httpBaseUrl: String
): Boolean = withContext(Dispatchers.IO) {
    try {
        val request = Request.Builder()
            .url("$httpBaseUrl/api/instances/$conversationId/terminate")
            .post("{}".toRequestBody(jsonMediaType))
            .build()

        client.newCall(request).execute().use { response ->
            response.isSuccessful
        }
    } catch (e: Exception) {
        Log.w(TAG, "terminateInstance failed: ${e.message}")
        false
    }
}
