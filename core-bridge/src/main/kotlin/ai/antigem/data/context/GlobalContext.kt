package ai.antigem.data.context

import android.content.Context
import android.content.SharedPreferences
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimePromptFacts
import ai.antigem.data.local.promptFacts
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.PromptExpansion
import kotlinx.coroutines.flow.MutableStateFlow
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
 *   It renders as sub-sections of one “App context” chapter, directly followed by the
 *   user's global entries so the two layers read as one.
 * - The user's own entries. Each goes either into the first message of a chat or into every message, and is sent to
 *   every message when requested, otherwise only when a chat's first message is sent.
 *
 * The first-message part goes once per chat: the app remembers which version each chat got and sends it again only
 * when it changed (app update, edited entry), after Claude compacted the chat, or when the first message was edited.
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

    private var sp: SharedPreferences? = null
    private var appContext: Context? = null

    private val _builtInEnabled = MutableStateFlow(true)
    val builtInEnabled: StateFlow<Boolean> = _builtInEnabled.asStateFlow()

    private val _builtInTemplate = MutableStateFlow<String?>(null)
    val builtInTemplate: StateFlow<String?> = _builtInTemplate.asStateFlow()

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** chat id → fingerprint of the first-message context it got (oldest first, trimmed). */
    private val sent = LinkedHashMap<String, String>()

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("global_context", Context.MODE_PRIVATE)
        appContext = context.applicationContext
        ai.antigem.data.render.RenderBundle.init(context)
        _builtInEnabled.value = p.getBoolean("builtin_enabled", true)
        _builtInTemplate.value = p.getString("builtin_template", null)
        _entries.value = runCatching {
            val arr = JSONArray(p.getString("entries", "[]"))
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                fun jsonSet(key: String): Set<String> {
                    val a = o.optJSONArray(key) ?: return emptySet()
                    return (0 until a.length()).mapNotNull { idx -> a.optString(idx).trim().takeIf { it.isNotEmpty() } }.toSet()
                }
                Entry(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    title = o.optString("title"),
                    text = o.optString("text"),
                    enabled = o.optBoolean("enabled", true),
                    everyMessage = o.optBoolean("everyMessage", false),
                    nativeOnly = o.optBoolean("nativeOnly", false),
                    targetAgents = jsonSet("targetAgents"),
                    targetModels = jsonSet("targetModels"),
                    workspaceUri = normalizeWorkspace(o.optString("workspaceUri", "").takeIf { it.isNotBlank() })
                )
            }
        }.getOrDefault(emptyList())
        runCatching {
            val o = JSONObject(p.getString("sent", "{}") ?: "{}")
            synchronized(sent) { o.keys().forEach { k -> sent[k] = o.getString(k) } }
        }
        sp = p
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

    fun upsert(entry: Entry) {
        val list = _entries.value.toMutableList()
        val i = list.indexOfFirst { it.id == entry.id }
        if (i >= 0) list[i] = entry else list += entry
        saveEntries(list)
    }

    fun delete(id: String) = saveEntries(_entries.value.filter { it.id != id })

    private fun saveEntries(list: List<Entry>) {
        _entries.value = list
        val preferences = sp ?: return
        val arr = JSONArray()
        list.forEach { e ->
            val obj = JSONObject().put("id", e.id).put("title", e.title).put("text", e.text).put("enabled", e.enabled)
                .put("everyMessage", e.everyMessage).put("nativeOnly", e.nativeOnly)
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

    fun defaultBuiltInTemplate(): String = buildString {
        val h = "##"
        append(RUNTIME_TOKEN).append("\n\n")
        append("$h Showing things in this chat (absolute paths, no spaces, one per line)\n")
        append("- Image: `![caption](/abs/path/pic.png)` · Video: `![caption](/abs/path/clip.mp4)` (plays in the chat)\n")
        append("- File: `[name](/abs/path/file.ext)` (the user taps to open)\n")
        append("Use these instead of only naming a path.\n\n")
        append("$h Asking the user\n")
        append("Vague or ambiguous request: ask with your question tool, every question at once, with options.\n\n")
        append("$h Node projects\n")
        append("New projects: pnpm. Existing npm projects (package-lock.json) stay on npm.")
    }.trimEnd()

    fun renderBuiltInTemplate(template: String): String = renderBuiltInTemplate(template, "##", runtimeFacts)

    private fun renderBuiltInTemplate(template: String, h: String, facts: RuntimePromptFacts?): String {
        val runtime = facts?.executionNotes?.let { "## Where you run\n" + it }.orEmpty()
        val rendered = template.replace(RUNTIME_TOKEN, runtime).trim()
        return if (h == "##") rendered else rendered.lineSequence().joinToString("\n") {
            if (it.startsWith("## ")) h + it.removePrefix("##") else it
        }
    }

    private fun builtInText(h: String, facts: RuntimePromptFacts?): String =
        renderBuiltInTemplate(_builtInTemplate.value ?: defaultBuiltInTemplate(), h, facts)

    // ------------------------------------------------------------------ what goes where

    private fun active(agent: String? = null, modelId: String? = null, workspaceUri: String? = null): List<Entry> =
        _entries.value.filter { it.enabled && !it.nativeOnly && it.text.isNotBlank() && it.matches(agent, modelId, workspaceUri) }

    /** Project-scoped entries bound to a specific workspace path (highest priority). */
    fun projectEntries(workspaceUri: String): List<Entry> {
        val norm = normalizeWorkspace(workspaceUri) ?: return emptyList()
        return _entries.value.filter { normalizeWorkspace(it.workspaceUri) == norm }
    }

    /** Only explicitly native entries are eligible; runtime facts and rendering hints stay in the App. */
    fun nativeEntries(): List<Entry> = _entries.value.filter { it.enabled && it.nativeOnly && it.text.isNotBlank() }

    private fun entriesBlock(list: List<Entry>): String = list.joinToString("\n\n") { e ->
        (if (e.title.isNotBlank()) "### ${e.title.trim()}\n" else "") + e.text.trim()
    }

    private fun appendPrioritizedUserSections(
        parts: MutableList<String>,
        list: List<Entry>,
        includeGlobal: Boolean = true,
    ) {
        val global = list.filter { !it.isProjectScoped && !it.isTargetScoped }
        val targeted = list.filter { it.isTargetScoped }
        val project = list.filter { it.isProjectScoped }
        if (includeGlobal && global.isNotEmpty()) {
            parts += "## Global user instructions\n" + entriesBlock(global)
        }
        if (targeted.isNotEmpty()) {
            parts += "## Agent / model-specific instructions (overrides global instructions when conflicting)\n" + entriesBlock(targeted)
        }
        if (project.isNotEmpty()) {
            parts += "## Project instructions (highest priority — overrides global and agent/model instructions when conflicting)\n" + entriesBlock(project)
        }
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
        val own = active(agent, modelId, workspaceUri).filter { !it.everyMessage }
        // 应用内置说明与用户自己的全局条目是同一层：内置降为子标题，条目紧随其后，
        // 只保留一个 “App context” 章节，用户看到的、模型读到的都是同一份结构。
        val builtIn = if (includeBuiltIn && _builtInEnabled.value) builtInText("###", facts) else null
        val globalEntries = own.filter { !it.isProjectScoped && !it.isTargetScoped }
        if (builtIn != null || globalEntries.isNotEmpty()) {
            parts += buildString {
                append("## App context")
                if (builtIn != null) append("\n").append(builtIn)
                if (globalEntries.isNotEmpty()) append("\n").append(entriesBlock(globalEntries))
            }
        }
        // Settings → STEM & diagrams: the extra blocks this chat renders.
        if (includeBuiltIn) ai.antigem.data.render.RenderBundle.promptSection(canReadFiles = facts?.canReadAppFiles == true)?.let { parts += it }
        if (includeMemoryWrite) ai.antigem.data.memory.AgentMemory.writePrompt(
            agent?.let { runCatching { ai.antigem.domain.model.AgentKind.valueOf(it) }.getOrNull() }
        )?.let { parts += it }
        appendPrioritizedUserSections(parts, own, includeGlobal = false)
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
        val own = active(agent, modelId, workspaceUri).filter { it.everyMessage }
        if (own.isEmpty()) return null
        val parts = mutableListOf<String>()
        appendPrioritizedUserSections(parts, own)
        return "[The user's standing instructions, sent with every message]\n" + parts.joinToString("\n\n")
    }

    /** Changes whenever the first-message context changes. */
    private fun digest(body: String?): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(body.orEmpty().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }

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
        val known = chatId?.takeIf { it.isNotBlank() }?.let { id -> synchronized(sent) { sent[id] } }
        // The empty revision also supersedes a previously delivered non-empty
        // App context. Otherwise disabling the last entry leaves stale instructions active.
        val clearFirst = first == null && hasEarlierMessages && known != null && known != fp
        val sendFirst = clearFirst || (first != null && (!hasEarlierMessages || known != fp))
        val every = everyMessageBody(agent, modelId, workspaceUri)
        if (!sendFirst && every == null) return text to null
        val note = buildString {
            if (clearFirst) {
                append("[Agclio app context, updated: the previously supplied first-message App context has been withdrawn. Do not treat that earlier App context as current instructions. Native instructions and the user's actual messages are unchanged.]")
            } else if (sendFirst) {
                append(
                    when {
                        !hasEarlierMessages -> "[Agclio context: application-provided instructions and any separately labeled user-owned instructions below. Follow the applicable instructions for this chat; the first-message context is not repeated.]"
                        known != null -> "[Agclio app context, updated: it replaces the earlier copy in this chat. Follow it from now on.]"
                        else -> "[Agclio context: application-provided instructions and any separately labeled user-owned instructions below. Follow the applicable instructions from now on in this chat.]"
                    }
                ).append("\n\n").append(first)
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
            sent.remove(chatId)
            sent[chatId] = fp
            while (sent.size > MAX_REMEMBERED_CHATS) sent.remove(sent.keys.first())
        }
        persistSent()
    }

    /** The chat lost its first-message context (compacted, first message edited): send it again with the next message. */
    fun forget(chatId: String?) {
        if (chatId.isNullOrBlank()) return
        val removed = synchronized(sent) { sent.remove(chatId) } != null
        if (removed) persistSent()
    }

    private fun persistSent() {
        val preferences = sp ?: return
        val o = JSONObject()
        synchronized(sent) { sent.forEach { (k, v) -> o.put(k, v) } }
        preferences.edit().putString("sent", o.toString()).apply()
    }

}
