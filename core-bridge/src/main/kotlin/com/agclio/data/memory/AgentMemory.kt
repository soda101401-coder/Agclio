package com.agclio.data.memory

import android.content.Context
import android.content.SharedPreferences
import com.agclio.data.local.KeystoreSecretPrefs
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified agent memory preferences and delivery tracker (~/.agclio/memory).
 *
 * Phase 1 (Zero-cost Push + Pull + Sync):
 * - Injects always-on memories + relevant passive index once on a chat's first user message
 *   (and again after compaction).
 * - Syncs top-level ```agclio-memory blocks from assistant replies to /api/memory/sync.
 *
 * Phase 2 (Optional Background Auto-Extraction):
 * - When enabled and configured with a lightweight OpenAI/Anthropic-compatible model,
 *   distills durable preferences, corrections, and project rules after turns that did not
 *   already write an explicit memory block.
 */
object AgentMemory {
    private const val MAX_REMEMBERED_CHATS = 400
    private val DEFAULT_AGENTS = AgentKind.entries.toSet()

    @Volatile private var sp: SharedPreferences? = null
    private var appCtx: Context? = null
    fun appContext(): Context? = appCtx

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _agents = MutableStateFlow(DEFAULT_AGENTS)
    val agents: StateFlow<Set<AgentKind>> = _agents.asStateFlow()

    /** Agents allowed to write/auto-extract new memories (subset of [agents]; others are read-only). */
    private val _writeAgents = MutableStateFlow(DEFAULT_AGENTS)
    val writeAgents: StateFlow<Set<AgentKind>> = _writeAgents.asStateFlow()

    private val _listLimit = MutableStateFlow(10)
    val listLimit: StateFlow<Int> = _listLimit.asStateFlow()

    private val _changes = MutableStateFlow(0)
    /** Bumps when memories changed (a reply saved one, auto-extractor saved one, or settings edited): lists reload. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    // ----- Phase 2: Background Memory Extraction Mode ("off" | "opencode" | "cloud" | "local") -----
    private val _extractMode = MutableStateFlow("off")
    val extractMode: StateFlow<String> = _extractMode.asStateFlow()

    val OPENCODE_FREE_MODELS: List<Pair<String, String>> = listOf(
        "deepseek-v4.1-flash-free" to "DeepSeek V4.1 Flash（首选 · 零留存）",
        "big-pickle" to "Big Pickle（常青树兜底）",
        "mimo-v2.6-flash-free" to "MiMo V2.6 Flash",
        "hy4-flash-free" to "Hy4 Flash（零留存）"
    )

    private val _opencodeModel = MutableStateFlow("deepseek-v4.1-flash-free")
    val opencodeModel: StateFlow<String> = _opencodeModel.asStateFlow()

    private val _opencodeFallback = MutableStateFlow(true)
    val opencodeFallback: StateFlow<Boolean> = _opencodeFallback.asStateFlow()

    private val _extractIntervalTurns = MutableStateFlow(1)
    val extractIntervalTurns: StateFlow<Int> = _extractIntervalTurns.asStateFlow()

    /** "openai" (OpenAI-compatible /chat/completions) | "anthropic" (/messages) */
    private val _extractFormat = MutableStateFlow("openai")
    val extractFormat: StateFlow<String> = _extractFormat.asStateFlow()

    private val _extractBaseUrl = MutableStateFlow("https://api.openai.com/v1")
    val extractBaseUrl: StateFlow<String> = _extractBaseUrl.asStateFlow()

    private val _extractApiKey = MutableStateFlow("")
    val extractApiKey: StateFlow<String> = _extractApiKey.asStateFlow()

    private val _extractModel = MutableStateFlow("gpt-4o-mini")
    val extractModel: StateFlow<String> = _extractModel.asStateFlow()

    private val _lastExtractStatus = MutableStateFlow("")
    val lastExtractStatus: StateFlow<String> = _lastExtractStatus.asStateFlow()

    /** chatId -> timestamp when memory context was injected (LRU-trimmed). */
    private val sent = LinkedHashMap<String, Long>()
    private var sentLoaded = false

    fun init(context: Context) {
        if (sp != null) return
        appCtx = context.applicationContext
        val p = context.applicationContext.getSharedPreferences("agent_memory", Context.MODE_PRIVATE)
        if (!p.getBoolean("v2_migrated", false)) {
            p.edit().putBoolean("enabled", true).putBoolean("v2_migrated", true).apply()
        }
        _enabled.value = p.getBoolean("enabled", true)
        _listLimit.value = p.getInt("list_limit", 10).coerceIn(0, 50)
        _agents.value = runCatching {
            val raw = p.getString("agents", null)
            if (raw == null) DEFAULT_AGENTS
            else {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    runCatching { AgentKind.valueOf(arr.optString(idx)) }.getOrNull()
                }.toSet()
            }
        }.getOrDefault(DEFAULT_AGENTS)

        _writeAgents.value = runCatching {
            val raw = p.getString("write_agents", null)
            if (raw == null) DEFAULT_AGENTS
            else {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    runCatching { AgentKind.valueOf(arr.optString(idx)) }.getOrNull()
                }.toSet()
            }
        }.getOrDefault(DEFAULT_AGENTS)

        val legacyAuto = p.getBoolean("auto_extract_enabled", false)
        val savedMode = p.getString("extract_mode", null)?.takeIf { it in setOf("off", "opencode", "cloud", "local") }
            ?: if (legacyAuto) "cloud" else "off"
        _extractMode.value = savedMode
        _opencodeModel.value = p.getString("opencode_model", "deepseek-v4.1-flash-free")
            .orEmpty().ifBlank { "deepseek-v4.1-flash-free" }
        _opencodeFallback.value = p.getBoolean("opencode_fallback", true)
        _extractIntervalTurns.value = p.getInt("extract_interval_turns", 1).coerceIn(1, 10)
        _extractFormat.value = p.getString("extract_format", "openai")?.takeIf { it in setOf("openai", "anthropic") } ?: "openai"
        _extractBaseUrl.value = p.getString("extract_base_url", "https://api.openai.com/v1").orEmpty().ifBlank { "https://api.openai.com/v1" }
        _extractApiKey.value = KeystoreSecretPrefs.getOrMigratePlaintext(
            context.applicationContext,
            legacyPrefs = p,
            legacyKey = "extract_api_key",
            namespace = "agent_memory",
            key = "extract_api_key",
        )
        _extractModel.value = p.getString("extract_model", "gpt-4o-mini").orEmpty().ifBlank { "gpt-4o-mini" }

        sp = p
    }

    // The UI needs preferences at startup, not the delivery receipts used by send and compaction.
    // Call only under the sent lock so the first receipt decision cannot race past hydration.
    private fun loadSentLocked() {
        if (sentLoaded) return
        val p = sp ?: return
        runCatching {
            val o = JSONObject(p.getString("sent", "{}") ?: "{}")
            o.keys().forEach { k -> sent[k] = o.optLong(k, 1L) }
        }
        sentLoaded = true
    }

    fun setEnabled(on: Boolean) {
        if (_enabled.value != on) {
            synchronized(recalled) { recalled.clear() }
            recallPolicyRevision.incrementAndGet()
        }
        _enabled.value = on
        sp?.edit()?.putBoolean("enabled", on)?.apply()
    }

    fun canRecall(agent: AgentKind): Boolean = _enabled.value && agent in _agents.value

    private data class RecallKey(val chatId: String, val storage: String)
    private val recalled = LinkedHashMap<RecallKey, String>()
    private val recallPolicyEpoch = java.util.UUID.randomUUID().toString()
    private val recallPolicyRevision = java.util.concurrent.atomic.AtomicLong()

    /** Freeze user settings, not retrieved content, in the existing native send intention. */
    fun nativeRecallIntent(
        agent: AgentKind, scope: String, namespace: String, project: String?,
        message: String, append: Boolean,
    ): kotlinx.serialization.json.JsonObject? {
        if (!canRecall(agent) || !isLocalRecallScope(scope) || message.isBlank()) return null
        return kotlinx.serialization.json.buildJsonObject {
            put("namespace", kotlinx.serialization.json.JsonPrimitive(MemoryBridgeClient.normalizeNamespace(namespace)))
            put("project", kotlinx.serialization.json.JsonPrimitive(project.orEmpty()))
            put("query", kotlinx.serialization.json.JsonPrimitive(message.take(4000)))
            put("limit", kotlinx.serialization.json.JsonPrimitive(listLimit.value.coerceIn(0, 3)))
            put("append", kotlinx.serialization.json.JsonPrimitive(append))
            put("policyRevision", kotlinx.serialization.json.JsonPrimitive("$recallPolicyEpoch:${recallPolicyRevision.get()}"))
            if (scope.startsWith("shared-local:"))
                put("profile", kotlinx.serialization.json.JsonPrimitive(scope.substringAfterLast(':')))
        }
    }

    /** Qualify cache keys by memory namespace so default dev memory and Dot chat memory never collide. */
    fun scopedKey(base: String, namespace: String): String {
        val ns = MemoryBridgeClient.normalizeNamespace(namespace)
        return if (ns == MemoryBridgeClient.DEFAULT_NAMESPACE) base else "$base#$ns"
    }

    /** Suppress the last accepted recall for this chat and storage. Compaction clears the receipt. */
    fun recallText(chatId: String?, storage: String, text: String?, force: Boolean = false): String? {
        if (text.isNullOrBlank() || force || chatId.isNullOrBlank()) return text
        return synchronized(recalled) {
            text.takeUnless { recalled[RecallKey(chatId, storage)] == it }
        }
    }

    fun markRecall(chatId: String, storage: String, text: String?) {
        if (chatId.isBlank() || text.isNullOrBlank()) return
        synchronized(recalled) {
            val key = RecallKey(chatId, storage)
            recalled.remove(key)
            recalled[key] = text
            while (recalled.size > MAX_REMEMBERED_CHATS) recalled.remove(recalled.keys.first())
        }
    }

    fun canWrite(agent: AgentKind): Boolean = _enabled.value && agent in _agents.value && agent in _writeAgents.value

    /** True only when master memory switch, per-agent recall access, and MCP auto-attach are all active. */
    fun shouldAutoAttachMcp(agent: AgentKind, autoInjectEnabled: Boolean): Boolean =
        autoInjectEnabled && canRecall(agent)

    /** True when MCP should expose only read-only tools for this agent. */
    fun isMcpReadOnly(agent: AgentKind): Boolean = !canWrite(agent)

    /** Same app output contract for all local models, independent of MCP and retrieval. */
    fun writePrompt(agent: AgentKind?): String? = writePrompt(agent, allowProjectScope = true)

    fun writePrompt(agent: AgentKind?, allowProjectScope: Boolean): String? {
        if (!_enabled.value || agent == null || !canWrite(agent)) return null
        return """
            ## Memory
            Save confirmed, lasting, non-sensitive preferences, corrections and rules in a reply block:
            ```agclio-memory
            file: stable-topic.md
            scope: global
            description: Short summary
            ---
            Concise durable fact
            ```
            Reuse the file for updates. ${if (allowProjectScope) "Use scope: project for project rules." else "Only use scope: global in this conversation."}
        """.trimIndent()
    }

    enum class Permission { READ_WRITE, READ_ONLY, OFF }

    fun setAgentPermission(agent: AgentKind, permission: Permission) {
        synchronized(recalled) { recalled.clear() }
        recallPolicyRevision.incrementAndGet()
        val curRead = if (permission == Permission.OFF) _agents.value - agent else _agents.value + agent
        val curWrite = if (permission == Permission.READ_WRITE) _writeAgents.value + agent else _writeAgents.value - agent
        // Revoke write access before exposing a newly enabled read-only agent to observers.
        if (permission != Permission.READ_WRITE) _writeAgents.value = curWrite
        _agents.value = curRead
        if (permission == Permission.READ_WRITE) _writeAgents.value = curWrite
        sp?.edit()
            ?.putString("agents", JSONArray(curRead.map { it.name }).toString())
            ?.putString("write_agents", JSONArray(curWrite.map { it.name }).toString())
            ?.apply()
    }

    fun setListLimit(limit: Int) {
        val clamped = limit.coerceIn(0, 50)
        _listLimit.value = clamped
        sp?.edit()?.putInt("list_limit", clamped)?.apply()
    }

    fun setExtractMode(mode: String) {
        val clean = if (mode in setOf("off", "opencode", "cloud", "local")) mode else "off"
        _extractMode.value = clean
        sp?.edit()?.putString("extract_mode", clean)?.apply()
    }

    fun setOpencodeModel(model: String) {
        val clean = model.trim().ifBlank { "deepseek-v4.1-flash-free" }
        _opencodeModel.value = clean
        sp?.edit()?.putString("opencode_model", clean)?.apply()
    }

    fun setOpencodeFallback(on: Boolean) {
        _opencodeFallback.value = on
        sp?.edit()?.putBoolean("opencode_fallback", on)?.apply()
    }

    fun setExtractIntervalTurns(turns: Int) {
        val clamped = turns.coerceIn(1, 10)
        _extractIntervalTurns.value = clamped
        sp?.edit()?.putInt("extract_interval_turns", clamped)?.apply()
    }

    fun setExtractFormat(format: String) {
        val clean = if (format == "anthropic") "anthropic" else "openai"
        _extractFormat.value = clean
        sp?.edit()?.putString("extract_format", clean)?.apply()
    }

    fun setExtractBaseUrl(url: String) {
        val clean = url.trim()
        _extractBaseUrl.value = clean
        sp?.edit()?.putString("extract_base_url", clean)?.apply()
    }

    fun setExtractApiKey(key: String) {
        val clean = key.trim()
        _extractApiKey.value = clean
        appCtx?.let { KeystoreSecretPrefs.set(it, "agent_memory", "extract_api_key", clean) }
        sp?.edit()?.remove("extract_api_key")?.apply()
    }

    fun setExtractModel(model: String) {
        val clean = model.trim()
        _extractModel.value = clean
        sp?.edit()?.putString("extract_model", clean)?.apply()
    }

    fun setLastExtractStatus(status: String) {
        _lastExtractStatus.value = status
    }

    /** True when this chat should receive the hidden memory context block on its next user message. */
    fun wants(chatId: String?, agent: AgentKind?): Boolean {
        if (!_enabled.value) return false
        if (agent != null && agent !in _agents.value) return false
        if (chatId.isNullOrBlank()) return true
        return synchronized(sent) {
            loadSentLocked()
            !sent.containsKey(chatId)
        }
    }

    fun markSent(chatId: String?) {
        if (chatId.isNullOrBlank()) return
        synchronized(sent) {
            loadSentLocked()
            sent.remove(chatId)
            sent[chatId] = System.currentTimeMillis()
            while (sent.size > MAX_REMEMBERED_CHATS) {
                sent.remove(sent.keys.first())
            }
        }
        persistSent()
    }

    /** After compaction or editing the first message, re-inject memory context on the next turn. */
    fun resendAfterCompaction(chatId: String?) {
        if (chatId.isNullOrBlank()) return
        synchronized(recalled) { recalled.keys.removeAll { it.chatId == chatId } }
        val removed = synchronized(sent) {
            loadSentLocked()
            sent.remove(chatId)
        } != null
        if (removed) persistSent()
    }

    private fun persistSent() {
        val p = sp ?: return
        val o = JSONObject()
        synchronized(sent) {
            loadSentLocked()
            sent.forEach { (k, v) -> o.put(k, v) }
        }
        p.edit().putString("sent", o.toString()).apply()
    }

    fun changed() = _changes.update { it + 1 }
}
