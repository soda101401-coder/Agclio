package ai.antigem.data.memory

import ai.antigem.data.local.OpenCodeExtractionScope
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import ai.antigem.data.remote.BridgeHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Phase 2 background memory extractor & consolidator.
 *
 * Supports two active extraction backends:
 * - "opencode": Zero-config local OpenCode 2.x CLI (`opencode run --model opencode/<id>`)
 *   defaulting to `deepseek-v4.1-flash-free` with optional automatic fallback to
 *   `big-pickle` / `mimo-v2.6-flash-free` / `hy4-flash-free`.
 * - "cloud": User-configured OpenAI-compatible (`/chat/completions`) or Anthropic-compatible
 *   (`/messages`) lightweight model endpoint.
 */
object MemoryAutoExtractor {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient by lazy {
        BridgeHttpClient.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .build()
    }

    /** chatId -> sha1 fingerprint of the last turn batch processed, preventing duplicate calls. */
    private val lastFingerprint = ConcurrentHashMap<String, String>()
    /** chatId -> in-flight guard. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    /** chatId -> completed turns seen since last extraction, for interval throttling. */
    private val turnCounter = ConcurrentHashMap<String, Int>()

    private fun isLocalEndpoint(baseUrl: String): Boolean {
        val lower = baseUrl.trim().lowercase()
        return lower.startsWith("http://127.0.0.1") || lower.startsWith("http://localhost")
    }

    private fun sha1(input: String): String =
        MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun nowClock(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    private fun resolveEndpoint(baseUrl: String, format: String): String {
        val base = baseUrl.trim().trimEnd('/')
        return if (format == "anthropic") {
            when {
                base.endsWith("/messages") -> base
                base.endsWith("/v1") -> "$base/messages"
                else -> "$base/v1/messages"
            }
        } else {
            when {
                base.endsWith("/chat/completions") -> base
                else -> "$base/chat/completions"
            }
        }
    }

    private fun opencodeCandidateModels(): List<String> {
        val primary = AgentMemory.opencodeModel.value.trim().ifBlank { "deepseek-v4.1-flash-free" }
        if (!AgentMemory.opencodeFallback.value) return listOf(primary)
        val pool = AgentMemory.OPENCODE_FREE_MODELS.map { it.first }
        return (listOf(primary) + pool).distinct()
    }

    /** Capture before a native user turn is submitted, not when its reply arrives. */
    fun captureOpenCodeScope(scope: String): OpenCodeExtractionScope? =
        AgentMemory.appContext()?.let { OpenCodeExtractionScope.capture(it, scope) }

    /** User opt-in is carried with the actual native send, never inferred
     * from an opened conversation or from the presence of an installed CLI. */
    fun rustIntent(scope: OpenCodeExtractionScope, namespace: String, agent: AgentKind): JsonObject? {
        if (AuthPreferences.isRemoteEndpoint() || AgentMemory.extractMode.value != "opencode" ||
            !AgentMemory.canWrite(agent)) return null
        return runCatching {
            scope.requireCurrent()
            rustConfig(scope, namespace, agent.name.lowercase())
        }.getOrNull()
    }

    private fun rustConfig(scope: OpenCodeExtractionScope, namespace: String, agent: String) = buildJsonObject {
        put("runtimeId", scope.runtimeId)
        put("namespace", MemoryBridgeClient.normalizeNamespace(namespace))
        put("agent", agent)
        put("models", JsonArray(opencodeCandidateModels().map { JsonPrimitive(it) }))
        put("interval", AgentMemory.extractIntervalTurns.value.coerceIn(1, 10))
    }

    private fun rustControl(path: String, scope: OpenCodeExtractionScope, body: JsonObject? = null): JSONObject {
        scope.requireCurrent()
        val builder = Request.Builder().url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + path)
            .tag(OpenCodeExtractionScope::class.java, scope)
        if (body != null) builder.post(body.toString().toRequestBody(jsonType))
        val transport = BridgeHttpClient.client.newBuilder().retryOnConnectionFailure(false)
            .readTimeout(if (body == null) 5 else 240, TimeUnit.SECONDS).build()
        return transport.newCall(builder.build()).execute().use { response ->
            val json = JSONObject(response.body?.string().orEmpty())
            scope.requireCurrent()
            check(response.isSuccessful && json.optBoolean("success")) { json.optString("error").ifBlank { "Rust 记忆服务不可用" } }
            json
        }
    }

    @Volatile private var lastRustJob: String? = null
    /** View projection only; entering a settings page must not start any CLI. */
    suspend fun refreshRustStatus() = withContext(Dispatchers.IO) {
        if (AuthPreferences.isRemoteEndpoint() || AgentMemory.extractMode.value != "opencode" ||
            LocalServerManager.rustHostConnection().generation == null) return@withContext
        val binding = captureOpenCodeScope(MemoryBridgeClient.storageScope()) ?: return@withContext
        try {
            val status = rustControl("/api/v2/memory/extraction/status", binding).optJSONObject("status") ?: return@withContext
            val id = status.optString("jobId")
            if (id.isBlank() || id == lastRustJob) return@withContext
            binding.requireCurrent()
            lastRustJob = id
            val saved = status.optInt("saved")
            val atMs = status.optLong("at", 0L)
            val clock = if (atMs > 0L) SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(atMs)) else nowClock()
            AgentMemory.setLastExtractStatus("Rust 记忆提炼：${status.optString("status")} · $saved 条 · $clock")
            if (saved > 0) AgentMemory.changed()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* previous status is only a projection */ }
    }

    /** Quick connectivity check for the Settings screen (works for both "opencode" and "cloud"). */
    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        when (AgentMemory.extractMode.value) {
            "opencode" -> {
                val binding = captureOpenCodeScope(MemoryBridgeClient.storageScope())
                    ?: return@withContext Result.failure(IllegalStateException("运行环境尚未就绪。"))
                if (!AuthPreferences.isRemoteEndpoint()) {
                    return@withContext runCatching {
                        val result = rustControl("/api/v2/memory/extraction/test", binding, rustConfig(binding, MemoryBridgeClient.DEFAULT_NAMESPACE, "codex"))
                        "OpenCode 连接成功（${result.getString("model")}）"
                    }.onFailure { if (it is CancellationException) throw it }
                }
                // A separately connected remote legacy server has no phone host
                // broker; preserve its existing local helper compatibility.
                callOpencodeWithFallback(
                    binding = binding,
                    systemPrompt = "You are a connectivity check. Reply strictly with: []",
                    userPrompt = "Ping"
                ).map { (usedModel, _) -> "OpenCode 连接成功（$usedModel）" }
            }
            "cloud" -> {
                val baseUrl = AgentMemory.extractBaseUrl.value.trim()
                val apiKey = AgentMemory.extractApiKey.value.trim()
                val model = AgentMemory.extractModel.value.trim()
                val format = AgentMemory.extractFormat.value
                if (baseUrl.isBlank() || model.isBlank() || (apiKey.isBlank() && !isLocalEndpoint(baseUrl))) {
                    return@withContext Result.failure(IllegalStateException("请先填写 API 地址、模型名称和 API Key。"))
                }
                callCloudModel(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    model = model,
                    format = format,
                    systemPrompt = "You are a connectivity check. Reply strictly with: []",
                    userPrompt = "Ping"
                ).map { "连接成功（$model）" }
            }
            else -> Result.failure(IllegalStateException("请先选择「OpenCode 免费池」或「云端轻量模型」。"))
        }
    }

    /**
     * Inspects the recent turns of [chatId] and persists any newly discovered durable memories.
     * Safe to call on every completed turn: skips trivial/already-processed turns and never throws.
     */
    suspend fun extractAndSave(
        chatId: String,
        agent: String,
        project: String?,
        turns: List<MemoryBridgeClient.Turn>,
        scope: String = MemoryBridgeClient.storageScope(),
        namespace: String = MemoryBridgeClient.DEFAULT_NAMESPACE,
        openCodeScope: OpenCodeExtractionScope? = null,
    ) = withContext(Dispatchers.IO) {
        val mode = AgentMemory.extractMode.value
        if (mode != "cloud" && mode != "opencode") return@withContext
        if (mode == "opencode" && !AuthPreferences.isRemoteEndpoint()) {
            refreshRustStatus()
            return@withContext // Local Rust accepted-turn jobs own inference and persistence.
        }
        val binding = if (mode == "opencode") {
            openCodeScope?.takeIf { it.storageScope == scope } ?: return@withContext
        } else null
        if (binding != null && runCatching { binding.requireCurrent() }.isFailure) return@withContext

        if (mode == "cloud") {
            val baseUrl = AgentMemory.extractBaseUrl.value.trim()
            val apiKey = AgentMemory.extractApiKey.value.trim()
            val model = AgentMemory.extractModel.value.trim()
            if (baseUrl.isBlank() || model.isBlank() || (apiKey.isBlank() && !isLocalEndpoint(baseUrl))) {
                return@withContext
            }
        }

        val recent = turns.filter { it.role in setOf("user", "assistant") && it.text.isNotBlank() }.takeLast(6)
        val lastUser = recent.lastOrNull { it.role == "user" } ?: return@withContext
        val lastAssistant = recent.lastOrNull { it.role == "assistant" } ?: return@withContext
        if (lastUser.text.trim().length < 12 && lastAssistant.text.trim().length < 40) return@withContext

        val ns = MemoryBridgeClient.normalizeNamespace(namespace)
        val isDot = ns == MemoryBridgeClient.DOT_NAMESPACE
        val trackingKey = AgentMemory.scopedKey(
            if (binding == null) chatId else "$scope:$agent:$chatId", ns)
        val fp = sha1("$trackingKey\n${lastUser.text.take(400)}\n${lastAssistant.text.take(400)}")
        if (lastFingerprint[trackingKey] == fp) return@withContext
        val interval = AgentMemory.extractIntervalTurns.value.coerceAtLeast(1)
        val seenCount = (turnCounter[trackingKey] ?: 0) + 1
        if (seenCount < interval) {
            turnCounter[trackingKey] = seenCount
            return@withContext
        }
        if (!inFlight.add(trackingKey)) return@withContext
        turnCounter[trackingKey] = 0

        try {
            binding?.requireCurrent()
            val inventory = MemoryBridgeClient.list(scope, namespace = ns, extractionScope = binding)
            // OpenCode must never send a turn after a failed read of its original
            // store (including a connection/profile switch) as if it were empty.
            val existing = if (binding != null) inventory.getOrThrow().second
                else inventory.getOrNull()?.second.orEmpty()
            binding?.requireCurrent()
            val existingSummary = if (existing.isEmpty()) {
                "(none)"
            } else {
                existing.take(40).joinToString("\n") { m ->
                    "- id=${m.id} | scope=${m.scope} | mode=${m.mode} | desc=${m.description.take(100)}"
                }
            }
            val transcript = recent.joinToString("\n\n") { t ->
                val roleLabel = if (t.role == "user") "User" else "Assistant"
                "$roleLabel:\n${t.text.take(1500)}"
            }
            val systemPrompt = if (isDot) {
                """
                    You are a background memory curator for a personal IM chat companion (Dot).
                    Analyze the recent conversation turns and decide if there is ANY genuinely durable personal fact or conversational preference worth remembering in future chats:
                    - How the user likes to be addressed, personal background, hobbies, routines, or ongoing life/creative topics
                    - Conversational style preferences ("be more direct", "less formal", "talk like a friend")
                    - Explicit recurring personal facts or agreements the user wants Dot to remember

                    DO NOT save coding/repository conventions, one-off questions, temporary chatter, generic knowledge, or anything already covered by existing memories unless updating it with new info.
                    Most casual turns need NO memory — return `[]` if nothing durable should be saved.

                    Output ONLY a valid JSON array (no prose, no markdown outside JSON) with 0 to 3 objects:
                    [
                      {
                        "id": "existing id if updating, or empty string if creating new",
                        "file": "short-kebab-name.md",
                        "scope": "global",
                        "mode": "passive or always (use always ONLY for short core personal facts or tone rules)",
                        "description": "Concise 1-line summary in the user's language",
                        "text": "Clear, concise Markdown content"
                      }
                    ]
                """.trimIndent()
            } else {
                """
                    You are a background memory curator for a personal AI coding assistant.
                    Analyze the recent conversation turns and decide if there is ANY genuinely durable, reusable knowledge worth remembering in future chats:
                    - Lasting user preferences, communication style, tool/workflow choices
                    - Explicit user corrections ("don't do X", "always do Y")
                    - Stable project architecture facts, build/deploy conventions, or recurring constraints

                    DO NOT save one-off task details, temporary debugging steps, generic knowledge, or anything already covered by existing memories unless updating it with new info.
                    Most casual turns need NO memory — return `[]` if nothing durable should be saved.

                    Output ONLY a valid JSON array (no prose, no markdown outside JSON) with 0 to 3 objects:
                    [
                      {
                        "id": "existing id if updating, or empty string if creating new",
                        "file": "short-kebab-name.md",
                        "scope": "global or project",
                        "mode": "passive or always (use always ONLY for short universal rules)",
                        "description": "Concise 1-line summary in the user's language",
                        "text": "Clear, concise Markdown content"
                      }
                    ]
                """.trimIndent()
            }

            val userPrompt = buildString {
                append("Agent: ").append(agent).append('\n')
                if (!isDot && !project.isNullOrBlank()) append("Project path: ").append(project).append('\n')
                append("\nExisting memories:\n").append(existingSummary).append("\n\n")
                append("Recent conversation:\n").append(transcript)
            }

            val rawResult: Result<Pair<String, String>> = if (mode == "opencode") {
                callOpencodeWithFallback(checkNotNull(binding), systemPrompt, userPrompt)
            } else {
                val modelName = AgentMemory.extractModel.value.trim()
                callCloudModel(
                    baseUrl = AgentMemory.extractBaseUrl.value.trim(),
                    apiKey = AgentMemory.extractApiKey.value.trim(),
                    model = modelName,
                    format = AgentMemory.extractFormat.value,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt
                ).map { modelName to it }
            }

            binding?.requireCurrent()
            val (usedModel, raw) = rawResult.getOrElse { err ->
                AgentMemory.setLastExtractStatus("自动提炼失败：${err.message?.take(60) ?: "请求异常"} · ${nowClock()}")
                return@withContext
            }
            lastFingerprint[trackingKey] = fp

            val items = parseJsonArray(raw)
            if (items.isEmpty()) {
                AgentMemory.setLastExtractStatus("已检查本轮对话（$usedModel），无需新增记忆 · ${nowClock()}")
                return@withContext
            }

            val existingById = existing.associateBy { it.id }
            var savedCount = 0
            for (obj in items.take(3)) {
                val text = obj.optString("text").trim()
                if (text.isBlank()) continue
                val existingId = obj.optString("id").trim().takeIf { it.isNotBlank() && it in existingById }
                val rawScope = obj.optString("scope").trim().lowercase()
                val effScope = if (!isDot && rawScope == "project" && !project.isNullOrBlank()) "project" else "global"
                val file = obj.optString("file").trim().ifBlank {
                    existingById[existingId]?.file.orEmpty()
                }
                val modeVal = if (obj.optString("mode").trim().lowercase() == "always") "always" else "passive"
                val description = obj.optString("description").trim()
                binding?.requireCurrent()
                val res = MemoryBridgeClient.save(
                    id = existingId,
                    file = file,
                    scope = effScope,
                    project = if (effScope == "project") project else null,
                    mode = modeVal,
                    description = description,
                    text = text,
                    storageScope = scope,
                    namespace = ns,
                    extractionScope = binding,
                )
                binding?.requireCurrent()
                if (res.isSuccess) savedCount++
            }
            if (savedCount > 0) {
                AgentMemory.changed()
                AgentMemory.setLastExtractStatus("已自动提炼并保存 $savedCount 条记忆（$usedModel）· ${nowClock()}")
            } else {
                AgentMemory.setLastExtractStatus("已检查本轮对话（$usedModel），未写入新记忆 · ${nowClock()}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            // A retired extraction cannot update the newly selected UI context.
            if (binding != null && runCatching { binding.requireCurrent() }.isFailure) return@withContext
            AgentMemory.setLastExtractStatus("自动提炼异常：${e.message?.take(60) ?: "未知错误"} · ${nowClock()}")
        } finally {
            inFlight.remove(trackingKey)
        }
    }

    private suspend fun callOpencodeWithFallback(
        binding: OpenCodeExtractionScope,
        systemPrompt: String,
        userPrompt: String
    ): Result<Pair<String, String>> = try {
        binding.withRuntime { _ ->
            val combinedPrompt = "$systemPrompt\n\n---\n\n$userPrompt"
            var lastError = "OpenCode 免费模型调用失败"
            for (modelId in opencodeCandidateModels()) {
                binding.requireCurrent()
                val safeModel = modelId.replace("'", "")
                val res = try {
                    binding.executeModel(safeModel, combinedPrompt)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    binding.requireCurrent() // a stale scope must not try another model
                    lastError = err.message ?: "执行 OpenCode CLI 失败"
                    continue
                }
                binding.requireCurrent()
                val out = res.output.trim()
                val looksRateLimited = out.contains("FreeUsageLimitError", ignoreCase = true) ||
                    out.contains("Free usage exceeded", ignoreCase = true) ||
                    out.contains("429", ignoreCase = true)
                if (res.exitCode == 0 && !looksRateLimited && out.contains('[')) {
                    return@withRuntime Result.success(modelId to out)
                }
                lastError = when {
                    looksRateLimited -> "$modelId 触发免费限流"
                    out.isNotBlank() -> "$modelId: ${out.lines().lastOrNull().orEmpty().take(80)}"
                    else -> "$modelId 退出码 ${res.exitCode}"
                }
            }
            Result.failure(IllegalStateException(lastError))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private fun callCloudModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        format: String,
        systemPrompt: String,
        userPrompt: String
    ): Result<String> = runCatching {
        val url = resolveEndpoint(baseUrl, format)
        val reqBuilder = Request.Builder().url(url)
        val payload = if (format == "anthropic") {
            reqBuilder
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
            JSONObject()
                .put("model", model)
                .put("max_tokens", 1024)
                .put("temperature", 0.1)
                .put("system", systemPrompt)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userPrompt)))
        } else {
            if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
            JSONObject()
                .put("model", model)
                .put("temperature", 0.1)
                .put("max_tokens", 1024)
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", userPrompt))
                )
        }

        val req = reqBuilder.post(payload.toString().toRequestBody(jsonType)).build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    val o = JSONObject(body)
                    o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                }.getOrNull()
                error(errMsg ?: "HTTP ${resp.code}")
            }
            val root = JSONObject(body)
            if (format == "anthropic") {
                val content = root.optJSONArray("content")
                val sb = StringBuilder()
                if (content != null) {
                    for (i in 0 until content.length()) {
                        val block = content.optJSONObject(i) ?: continue
                        if (block.optString("type") == "text") sb.append(block.optString("text"))
                    }
                }
                sb.toString()
            } else {
                root.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    .orEmpty()
            }
        }
    }

    private fun parseJsonArray(raw: String): List<JSONObject> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val arr = runCatching { JSONArray(cleaned.substring(start, end + 1)) }.getOrNull() ?: return emptyList()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out += it }
        }
        return out
    }
}
