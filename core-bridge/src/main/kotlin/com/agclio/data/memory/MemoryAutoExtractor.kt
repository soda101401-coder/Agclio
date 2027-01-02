package com.agclio.data.memory

import com.agclio.data.local.OpenCodeExtractionScope
import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import com.agclio.data.remote.BridgeHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Android settings and status projection for Rust-owned local OpenCode memory extraction. */
object MemoryAutoExtractor {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private fun nowClock(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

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

    /** Explicit writes are part of the accepted local native turn, even when
     * optional background extraction is disabled. */
    fun rustTurnIntent(
        runtimeId: String, namespace: String, agent: AgentKind, extraction: OpenCodeExtractionScope?,
    ): JsonObject? {
        if (AuthPreferences.isRemoteEndpoint() || runtimeId.isBlank() || !AgentMemory.canWrite(agent)) return null
        val automatic = extraction?.takeIf { it.runtimeId == runtimeId }?.let { rustIntent(it, namespace, agent) }
        return buildJsonObject {
            put("runtimeId", runtimeId)
            put("namespace", MemoryBridgeClient.normalizeNamespace(namespace))
            put("agent", agent.name.lowercase())
            put("models", automatic?.get("models") ?: JsonArray(emptyList()))
            put("interval", automatic?.get("interval") ?: JsonPrimitive(1))
            put("explicitWrite", true)
        }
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

    /** Quick connectivity check for the selected local OpenCode extraction model. */
    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        when (AgentMemory.extractMode.value) {
            "opencode" -> {
                if (AuthPreferences.isRemoteEndpoint()) {
                    return@withContext Result.failure(IllegalStateException("OpenCode 免费池提炼仅在本地 Rust 运行时可用。"))
                }
                val binding = captureOpenCodeScope(MemoryBridgeClient.storageScope())
                    ?: return@withContext Result.failure(IllegalStateException("运行环境尚未就绪。"))
                runCatching {
                    val result = rustControl("/api/v2/memory/extraction/test", binding, rustConfig(binding, MemoryBridgeClient.DEFAULT_NAMESPACE, "codex"))
                    "OpenCode 连接成功（${result.getString("model")}）"
                }.onFailure { if (it is CancellationException) throw it }
            }
            else -> Result.failure(IllegalStateException("请先选择「OpenCode 免费池」。"))
        }
    }
}
