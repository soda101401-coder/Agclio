package ai.antigem.data.context

import android.content.Context
import android.content.SharedPreferences
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimePromptFacts
import ai.antigem.data.local.promptFacts
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.PromptExpansion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Application and user instructions precede the user's message (the chat never
 * shows it). Two parts, both in Settings → Agents → Global context:
 *
 * - The built-in context, written by the app: where the agent runs and how to
 *   show images, videos and files in this chat. Editable template, on by default, can be turned off.
 *   User entries have their own heading.
 * - The user's own entries. Each goes either into the first message of a chat or into every message, and is sent to
 *   every message when requested, otherwise only when a chat's first message is sent.
 *
 * Project instructions are not an App entry: they live in the workspace's own
 * `AGENTS.md` / `CLAUDE.md`, which each CLI reads natively, and are edited from the
 * workspace menu. Per-agent and per-model instructions are not an App entry either:
 * each CLI owns its native global instruction file, edited from that agent's settings.
 * Entries that still carry a `workspaceUri` or agent/model targets are legacy data and
 * are no longer injected.
 *
 * The first-message part goes once per chat: the app remembers which version each chat got and sends it again only
 * when it changed (app update, edited entry), after a reported chat compaction, or when the first message was edited.
 */
object GlobalContext {

    data class Entry(
        val id: String = UUID.randomUUID().toString(),
        val title: String,
        val text: String,
        val enabled: Boolean = true,
        /** Sent with every message instead of only the first one of a chat. */
        val everyMessage: Boolean = false,
        /** Native-file delivery is deliberately separate from App prompt injection. */
        val nativeOnly: Boolean = false,
        /** Optional AgentKind names (e.g. "CODEX", "AGY"). Empty = all agents. */
        val targetAgents: Set<String> = emptySet(),
        /** Optional model IDs or keywords (case-insensitive substring match). Empty = all models. */
        val targetModels: Set<String> = emptySet(),
        /** Optional workspace path for highest-priority project-scoped context. */
        val workspaceUri: String? = null,
        /** Delivery frequency aligned with Rust `ContextFrequency` (`first_turn`, `every_turn`, `manual`). */
        val frequency: ai.antigem.data.session.ContextFrequency = if (everyMessage) {
            ai.antigem.data.session.ContextFrequency.EVERY_TURN
        } else {
            ai.antigem.data.session.ContextFrequency.FIRST_TURN
        },
    ) {
        val isProjectScoped: Boolean get() = !workspaceUri.isNullOrBlank()
        val isTargetScoped: Boolean get() = !isProjectScoped && (targetAgents.isNotEmpty() || targetModels.isNotEmpty())
    }

    fun normalizeWorkspace(uri: String?): String? =
        uri?.trim()?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }

    private fun Entry.matches(agent: String?, modelId: String?, workspaceUri: String?): Boolean {
        val entryWs = normalizeWorkspace(this.workspaceUri)
        if (entryWs != null) {
            val curWs = normalizeWorkspace(workspaceUri) ?: return false
            if (entryWs != curWs) return false
        }
        if (targetAgents.isNotEmpty()) {
            val curAgent = agent?.trim()?.takeIf { it.isNotBlank() } ?: return false
            if (targetAgents.none { it.equals(curAgent, ignoreCase = true) }) return false
        }
        if (targetModels.isNotEmpty()) {
            val curModel = modelId?.trim()?.takeIf { it.isNotBlank() } ?: return false
            if (targetModels.none { target ->
                    val t = target.trim()
                    t.isNotEmpty() && (curModel.equals(t, ignoreCase = true) || curModel.contains(t, ignoreCase = true))
                }) return false
        }
        return true
    }

    private const val MAX_REMEMBERED_CHATS = 600

    @Volatile private var sp: SharedPreferences? = null
    private var appContext: Context? = null

    private val _builtInEnabled = MutableStateFlow(true)
    val builtInEnabled: StateFlow<Boolean> = _builtInEnabled.asStateFlow()

    private val _builtInTemplate = MutableStateFlow<String?>(null)
    val builtInTemplate: StateFlow<String?> = _builtInTemplate.asStateFlow()

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    private val entriesState = _entries.asStateFlow()
    private var entriesLoaded = false
    val entries: StateFlow<List<Entry>>
        get() {
            loadEntries()
            return entriesState
        }

    /** chat id → fingerprint of the first-message context it got (oldest first, trimmed). */
    private val sent = LinkedHashMap<String, String>()
    private var sentLoaded = false

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("global_context", Context.MODE_PRIVATE)
        appContext = context.applicationContext
        ai.antigem.data.render.RenderBundle.init(context)
        _builtInEnabled.value = p.getBoolean("builtin_enabled", true)
        _builtInTemplate.value = p.getString("builtin_template", null)
        sp = p
    }

    /** User instruction bodies are needed by settings and outgoing prompts, not the first frame. */
    @Synchronized
    private fun loadEntries() {
        if (entriesLoaded) return
        val p = sp ?: return
        val loaded = runCatching {
            val arr = JSONArray(p.getString("entries", "[]"))
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                fun jsonSet(key: String): Set<String> {
                    val a = o.optJSONArray(key) ?: return emptySet()
                    return (0 until a.length()).mapNotNull { idx -> a.optString(idx).trim().takeIf { it.isNotEmpty() } }.toSet()
                }
                val legacyEvery = o.optBoolean("everyMessage", false)
                val freq = when (o.optString("frequency", "").lowercase()) {
                    "manual" -> ai.antigem.data.session.ContextFrequency.MANUAL
                    "every_turn" -> ai.antigem.data.session.ContextFrequency.EVERY_TURN
                    "first_turn" -> ai.antigem.data.session.ContextFrequency.FIRST_TURN
                    else -> if (legacyEvery) ai.antigem.data.session.ContextFrequency.EVERY_TURN
                        else ai.antigem.data.session.ContextFrequency.FIRST_TURN
                }
                Entry(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    title = o.optString("title"),
                    text = o.optString("text"),
                    enabled = o.optBoolean("enabled", true),
                    everyMessage = freq == ai.antigem.data.session.ContextFrequency.EVERY_TURN,
                    nativeOnly = o.optBoolean("nativeOnly", false),
                    targetAgents = jsonSet("targetAgents"),
                    targetModels = jsonSet("targetModels"),
                    workspaceUri = normalizeWorkspace(o.optString("workspaceUri", "").takeIf { it.isNotBlank() }),
                    frequency = freq,
                )
            }
        }.getOrDefault(emptyList())
        entriesLoaded = true
        _entries.value = loaded
    }

    // The initial screen does not use first-message delivery receipts.
    private fun loadSentLocked() {
        if (sentLoaded) return
        val p = sp ?: return
        runCatching {
            val o = JSONObject(p.getString("sent", "{}") ?: "{}")
            o.keys().forEach { k -> sent[k] = o.getString(k) }
        }
        sentLoaded = true
    }

    // ------------------------------------------------------------------ settings

    fun setBuiltInEnabled(on: Boolean) {
        _builtInEnabled.value = on
        sp?.edit()?.putBoolean("builtin_enabled", on)?.apply()
    }

    fun setBuiltInTemplate(text: String?) {
        val custom = text?.takeUnless { it == defaultBuiltInTemplate() }
        _builtInTemplate.value = custom
        sp?.edit()?.apply {
            if (custom == null) remove("builtin_template") else putString("builtin_template", custom)
        }?.apply()
    }

    private val v2Client by lazy { ai.antigem.data.session.AgclioV2ServicesClient.forSharedBridge() }

    private fun canSyncWithRust(): Boolean =
        AuthPreferences.isRemoteEndpoint() ||
            ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Running

    private fun Entry.toV2Dto(): ai.antigem.data.session.GlobalContextEntryDto =
        ai.antigem.data.session.GlobalContextEntryDto(
            id = id,
            title = title,
            content = text,
            enabled = enabled,
            frequency = frequency,
            updatedAtMs = System.currentTimeMillis(),
        )

    /** Syncs user global context entries with Rust `/api/v2/prompts/context`. */
    suspend fun syncFromRust(profile: String = "default") {
        if (!canSyncWithRust()) return
        val remote = v2Client.getGlobalContexts(profile = profile).getOrNull() ?: return
        val local = entries.value
        if (remote.entries.isNotEmpty()) {
            val localById = local.associateBy { it.id }
            val merged = remote.entries.map { dto ->
                val existing = localById[dto.id]
                Entry(
                    id = dto.id,
                    title = dto.title,
                    text = dto.content,
                    enabled = dto.enabled,
                    everyMessage = dto.frequency == ai.antigem.data.session.ContextFrequency.EVERY_TURN,
                    nativeOnly = existing?.nativeOnly ?: false,
                    targetAgents = existing?.targetAgents ?: emptySet(),
                    targetModels = existing?.targetModels ?: emptySet(),
                    workspaceUri = existing?.workspaceUri,
                    frequency = dto.frequency,
                )
            }
            entriesLoaded = true
            saveEntries(merged)
        } else if (local.isNotEmpty()) {
            v2Client.replaceGlobalContexts(local.map { it.toV2Dto() }, profile = profile)
        }
    }

    fun upsert(entry: Entry) {
        val list = entries.value.toMutableList()
        val i = list.indexOfFirst { it.id == entry.id }
        if (i >= 0) list[i] = entry else list += entry
        saveEntries(list)
        if (canSyncWithRust()) {
            val dto = entry.toV2Dto()
            persistScope.launch { v2Client.upsertGlobalContext(dto) }
        }
    }

    fun delete(id: String) {
        saveEntries(entries.value.filter { it.id != id })
        if (canSyncWithRust()) {
            persistScope.launch { v2Client.deleteGlobalContext(id) }
        }
    }

    private fun saveEntries(list: List<Entry>) {
        _entries.value = list
        val preferences = sp ?: return
        val arr = JSONArray()
        list.forEach { e ->
            val freqWire = when (e.frequency) {
                ai.antigem.data.session.ContextFrequency.FIRST_TURN -> "first_turn"
                ai.antigem.data.session.ContextFrequency.EVERY_TURN -> "every_turn"
                ai.antigem.data.session.ContextFrequency.MANUAL -> "manual"
            }
            val obj = JSONObject().put("id", e.id).put("title", e.title).put("text", e.text).put("enabled", e.enabled)
                .put("everyMessage", e.frequency == ai.antigem.data.session.ContextFrequency.EVERY_TURN)
                .put("frequency", freqWire)
                .put("nativeOnly", e.nativeOnly)
            if (e.targetAgents.isNotEmpty()) obj.put("targetAgents", JSONArray(e.targetAgents.toList()))
            if (e.targetModels.isNotEmpty()) obj.put("targetModels", JSONArray(e.targetModels.toList()))
            normalizeWorkspace(e.workspaceUri)?.let { obj.put("workspaceUri", it) }
            arr.put(obj)
        }
        preferences.edit().putString("entries", arr.toString()).apply()
    }

    // ------------------------------------------------------------------ the built-in text

    private val runtimeFacts: RuntimePromptFacts?
        get() = if (AuthPreferences.isRemoteEndpoint()) {
            RuntimePromptFacts.remote()
        } else {
            appContext?.let { RuntimeEnvironments.current(it).promptFacts }
        }

    val runtimeDisplayName: String get() = runtimeFacts?.displayName.orEmpty()
    val canReadAppFiles: Boolean get() = runtimeFacts?.canReadAppFiles == true

    /** The built-in context for the current setup (Settings shows exactly this). [h]: the heading level of its sections. */
    fun builtInText(h: String = "##"): String = builtInText(h, runtimeFacts)

    private const val RUNTIME_TOKEN = "{{runtime_notes}}"

    fun defaultBuiltInTemplate(): String = """
        $RUNTIME_TOKEN
        - Share one absolute path per line (space-free): `![image](/path/pic.png)`, `![video](/path/clip.mp4)`, `[file](/path/file.ext)`.
        - Keep replies concise and avoid unnecessary parentheses; file and commit links render as pills, so place them inline without wrapping them or brief notes in parentheses.
        - For ambiguous requests, use the question tool once with all questions and options.
        - Use pnpm for new Node projects and npm for existing package-lock.json projects.
    """.trimIndent()

    fun renderBuiltInTemplate(template: String): String = renderBuiltInTemplate(template, "##", runtimeFacts)

    private fun renderBuiltInTemplate(template: String, h: String, facts: RuntimePromptFacts?): String {
        val runtime = facts?.executionNotes.orEmpty()
        val rendered = template.replace(RUNTIME_TOKEN, runtime).trim()
        return if (h == "##") rendered else rendered.lineSequence().joinToString("\n") {
            if (it.startsWith("## ")) h + it.removePrefix("##") else it
        }
    }

    private fun builtInText(h: String, facts: RuntimePromptFacts?): String =
        renderBuiltInTemplate(_builtInTemplate.value ?: defaultBuiltInTemplate(), h, facts)

    // ------------------------------------------------------------------ what goes where

    private fun active(agent: String? = null, modelId: String? = null, workspaceUri: String? = null): List<Entry> =
        entries.value.filter { it.enabled && !it.nativeOnly && it.text.isNotBlank() && it.matches(agent, modelId, workspaceUri) }

    /** Only explicitly native entries are eligible; runtime facts and rendering hints stay in the App. */
    fun nativeEntries(): List<Entry> = entries.value.filter { it.enabled && it.nativeOnly && it.text.isNotBlank() }

    private fun entriesBlock(list: List<Entry>): String = list.joinToString("\n\n") { e ->
        (if (e.title.isNotBlank()) "### ${e.title.trim()}\n" else "") + e.text.trim()
    }

    /** The first-message context of a normal chat, or null when there is nothing to send. */
    fun firstMessageBody(
        includeBuiltIn: Boolean = true,
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null,
        includeMemoryWrite: Boolean = includeBuiltIn,
    ): String? = firstMessageBody(includeBuiltIn, runtimeFacts, agent, modelId, workspaceUri, includeMemoryWrite)

    private fun firstMessageBody(
        includeBuiltIn: Boolean,
        facts: RuntimePromptFacts?,
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null,
        includeMemoryWrite: Boolean = includeBuiltIn,
    ): String? {
        val parts = mutableListOf<String>()
        val own = active(agent, modelId, workspaceUri).filter {
            it.frequency == ai.antigem.data.session.ContextFrequency.FIRST_TURN
        }
        if (includeBuiltIn && _builtInEnabled.value) {
            builtInText("###", facts).takeIf { it.isNotBlank() }?.let { parts += "## Agclio\n$it" }
        }
        val globalEntries = own.filter { !it.isProjectScoped && !it.isTargetScoped }
        if (globalEntries.isNotEmpty()) parts += "## User instructions\n" + entriesBlock(globalEntries)
        // Settings → STEM & diagrams: the extra blocks this chat renders.
        if (includeBuiltIn) ai.antigem.data.render.RenderBundle.promptSection(canReadFiles = facts?.canReadAppFiles == true)?.let { parts += it }
        if (includeMemoryWrite) ai.antigem.data.memory.AgentMemory.writePrompt(
            agent?.let { runCatching { ai.antigem.domain.model.AgentKind.valueOf(it) }.getOrNull() }
        )?.let { parts += it }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    /** Non-mutating preview for a new local chat, using the same composition as actual delivery. */
    fun previewNewChat(): String = prepare(null, false, "",
        includeBuiltIn = !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode).first

    /** What every message of a normal chat carries, or null. */
    fun everyMessageBody(
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null
    ): String? {
        val entries = active(agent, modelId, workspaceUri).filter {
            it.frequency == ai.antigem.data.session.ContextFrequency.EVERY_TURN && !it.isProjectScoped && !it.isTargetScoped
        }
        return entries.takeIf { it.isNotEmpty() }?.let { "## User instructions\n" + entriesBlock(it) }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val persistScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)
    )

    /** Changes whenever the first-message context changes. */
    private fun digest(body: String?): String {
        val bytes = java.security.MessageDigest.getInstance("SHA-256")
            .digest(body.orEmpty().toByteArray(Charsets.UTF_8))
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0f]
        }
        return String(chars)
    }

    fun fingerprint(includeBuiltIn: Boolean = true): String = digest(firstMessageBody(includeBuiltIn))

    /** A late receipt for obsolete instructions must not overwrite the current delivery marker. */
    fun markAccepted(
        chatId: String,
        fp: String,
        includeBuiltIn: Boolean = true,
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null,
        includeMemoryWrite: Boolean = includeBuiltIn,
    ) = markAccepted(chatId, fp, includeBuiltIn, runtimeFacts, agent, modelId, workspaceUri, includeMemoryWrite)

    fun markAccepted(
        chatId: String,
        fp: String,
        includeBuiltIn: Boolean,
        facts: RuntimePromptFacts?,
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null,
        includeMemoryWrite: Boolean = includeBuiltIn,
    ) {
        if (fp == digest(firstMessageBody(includeBuiltIn, facts, agent, modelId, workspaceUri, includeMemoryWrite))) markSent(chatId, fp)
    }

    /**
     * A normal chat message with the hidden context in front. [chatId]: the chat on screen (blank for a new one);
     * [hasEarlierMessages]: the chat already has messages. Returns the prompt and, when the first-message context was
     * included, its fingerprint (record it with [markSent] once the chat id is known).
     */
    fun wrap(chatId: String?, hasEarlierMessages: Boolean, text: String): Pair<String, String?> {
        val prepared = prepare(chatId, hasEarlierMessages, text)
        if (prepared.second != null && !chatId.isNullOrBlank()) markSent(chatId, prepared.second!!)
        return prepared
    }

    /** Prepare without mutating delivery state. Protocol adapters mark only after native acceptance.
     *  Remote runtimes whose filesystem capabilities are unknown receive only explicit user instructions.
     */
    fun prepare(
        chatId: String?,
        hasEarlierMessages: Boolean,
        text: String,
        includeBuiltIn: Boolean = true,
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null,
        includeMemoryWrite: Boolean = includeBuiltIn,
    ): Pair<String, String?> = prepare(chatId, hasEarlierMessages, text, includeBuiltIn, runtimeFacts, agent, modelId, workspaceUri, includeMemoryWrite)

    /** Use the receiving session's facts, independent of the settings selection. */
    fun prepare(
        chatId: String?,
        hasEarlierMessages: Boolean,
        text: String,
        includeBuiltIn: Boolean,
        facts: RuntimePromptFacts?,
        agent: String? = null,
        modelId: String? = null,
        workspaceUri: String? = null,
        includeMemoryWrite: Boolean = includeBuiltIn,
    ): Pair<String, String?> {
        val first = firstMessageBody(includeBuiltIn, facts, agent, modelId, workspaceUri, includeMemoryWrite)
        val fp = digest(first)
        val known = chatId?.takeIf { it.isNotBlank() }?.let { id ->
            synchronized(sent) {
                loadSentLocked()
                sent[id]
            }
        }
        // The empty revision also supersedes a previously delivered non-empty
        // App context. Otherwise disabling the last entry leaves stale instructions active.
        val clearFirst = first == null && hasEarlierMessages && known != null && known != fp
        val sendFirst = clearFirst || (first != null && (!hasEarlierMessages || known != fp))
        val every = everyMessageBody(agent, modelId, workspaceUri)
        if (!sendFirst && every == null) return text to null
        val note = buildString {
            if (clearFirst) {
                append("[Agclio app context cleared. Continue with user and native instructions.]")
            } else if (sendFirst) {
                if (hasEarlierMessages && known != null) append("[Agclio context replaces the previous version.]\n")
                append(first)
            }
            if (every != null) {
                if (sendFirst) append("\n\n")
                append(every)
            }
        }
        return (PromptExpansion.labeled("", note) + text) to (if (sendFirst) fp else null)
    }

    fun markSent(chatId: String, fp: String) {
        if (chatId.isBlank()) return
        synchronized(sent) {
            loadSentLocked()
            sent.remove(chatId)
            sent[chatId] = fp
            while (sent.size > MAX_REMEMBERED_CHATS) sent.remove(sent.keys.first())
        }
        persistSent()
    }

    /** The chat lost its first-message context (compacted, first message edited): send it again with the next message. */
    fun forget(chatId: String?) {
        if (chatId.isNullOrBlank()) return
        val removed = synchronized(sent) {
            loadSentLocked()
            sent.remove(chatId)
        } != null
        if (removed) persistSent()
    }

    private fun persistSent() {
        val preferences = sp ?: return
        val snapshot = synchronized(sent) {
            loadSentLocked()
            LinkedHashMap(sent)
        }
        persistScope.launch {
            val o = JSONObject()
            snapshot.forEach { (k, v) -> o.put(k, v) }
            preferences.edit().putString("sent", o.toString()).apply()
        }
    }

}
