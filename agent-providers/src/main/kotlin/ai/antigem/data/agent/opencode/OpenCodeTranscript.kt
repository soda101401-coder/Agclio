package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

val OpenCodeJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; isLenient = true }

fun JsonElement?.obj(): JsonObject? = this as? JsonObject
fun JsonElement?.arr(): JsonArray? = this as? JsonArray
fun JsonObject?.str(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
fun JsonObject?.long(key: String): Long? = (this?.get(key) as? JsonPrimitive)?.longOrNull ?: (this?.get(key) as? JsonPrimitive)?.doubleOrNull?.toLong()
fun JsonObject?.dbl(key: String): Double? = (this?.get(key) as? JsonPrimitive)?.doubleOrNull
fun JsonObject?.bool(key: String): Boolean? = (this?.get(key) as? JsonPrimitive)?.booleanOrNull
fun JsonObject?.o(key: String): JsonObject? = this?.get(key) as? JsonObject
fun JsonObject?.a(key: String): JsonArray? = this?.get(key) as? JsonArray

/** Per-model token limits reported by OpenCode's `/model` endpoint (`limit.context`, `limit.input`, `limit.output`). */
data class OpenCodeModelLimits(
    val context: Int? = null,
    val input: Int? = null,
    val output: Int? = null
) {
    /** Effective usable context window: prefers `limit.input` over `limit.context`. */
    val effectiveContextTokens: Int?
        get() = input?.takeIf { it > 0 } ?: context?.takeIf { it > 0 }
}

/**
 * Compaction config from OpenCode's `/config` endpoint (`compaction.buffer` or legacy `compaction.reserved`).
 * [bufferSpec] accepts a percentage string (e.g. `"20%"`) or an integer token count; [reservedTokens] is an explicit token count.
 */
data class OpenCodeCompactionConfig(
    val bufferSpec: String? = null,
    val reservedTokens: Int? = null,
    val autoDisabled: Boolean = false,
)

/**
 * One OpenCode chat as the app shows it. OpenCode's v2 messages (`GET /session/{id}/message`) and its live events
 * (`/event`) describe the same thing — user prompts, assistant steps made of text / reasoning / tool parts — so both
 * are folded into the same model here and rendered into [ChatMessage]s. Consecutive assistant steps after a prompt
 * become one assistant message (like a Claude turn), with their token usage summed.
 *
 * Not thread safe: the backend only touches it on its single worker.
 */
class OpenCodeTranscript(var sessionId: String = "", internal val attachmentContext: android.content.Context? = null) {

    class Part(val key: String, val kind: Kind) {
        enum class Kind { TEXT, REASONING, TOOL }
        val text = StringBuilder()
        var streaming = false
        // tool
        var toolName: String = ""
        var toolTitle: String? = null
        var fileChanges: List<FileDiffEntry> = emptyList()
        var toolStatus: String = "RUNNING"
        var toolInput: JsonObject = JsonObject(emptyMap())
        var nativeChildId: String? = null
        var toolOutput: String = ""
        var toolError: String? = null
        var startedAt: Long? = null
        var endedAt: Long? = null
        var exitCode: Int? = null
        /** Waiting for a permission reply (status shown as such; the request itself is in [pendingPermissions]). */
        var awaitingPermission = false
        /** The question tool's answers, one list per question (its result's metadata.answers). */
        var toolAnswers: List<List<String>>? = null
    }

    class Msg(val id: String, val role: String, var created: Long) {
        internal var projectionVersion = 0L
        // user
        var text: String = ""
        var attachmentNames: List<String> = emptyList()
        /** Images sent with the prompt, shown as previews (OpenCode keeps their data with the message). */
        var images: List<ai.antigem.domain.model.ChatAttachment> = emptyList()
        // assistant
        val parts = mutableListOf<Part>()
        var model: String? = null
        var agent: String? = null
        var inputTokens = 0L
        var outputTokens = 0L
        var reasoningTokens = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var cost = 0.0
        var completed: Long? = null
        var finish: String? = null
        var error: String? = null
        var errorTitle: String? = null
        /** The provider rejected the account (expired sign-in, invalid key): the card offers to reconnect. */
        var errorAuth = false
        /** The user message was sent from the app and is not confirmed by OpenCode yet. */
        var pending = false
        /** Made in the app (a prompt just sent, an error card): kept until the stored history has it. */
        var local = false
    }

    data class Permission(
        val id: String,
        val sessionId: String,
        val action: String,
        val resources: List<String>,
        val save: List<String>,
        val toolCallId: String?,
        val messageId: String?,
        val metadata: JsonObject
    )

    class Form(
        val id: String, val sessionId: String, val title: String, val fields: List<JsonObject>,
        val metadata: JsonObject = JsonObject(emptyMap())
    ) {
        /** Question prompt → field key (the question panel answers by prompt text). */
        val keyByPrompt = HashMap<String, String>()
        /** Keys of the fields shown as questions, in order (answers come back in this order). */
        var questionKeys: List<String> = emptyList()
        /** Made by OpenCode's question tool: each field is one question (title = its short header). */
        val isQuestion: Boolean get() = metadata.str("kind") == "question"
        /** Id of the question tool call that asked it, null for other forms. */
        val toolCallId: String? get() = metadata.o("tool").str("id")?.takeIf { it.isNotBlank() }
    }

    internal data class StepVersion(val id: String, val version: Long)
    internal data class AssistantProjectionKey(
        val conversationId: String,
        val trailing: Boolean,
        val steps: List<StepVersion>,
    )
    internal val completedProjections = HashMap<AssistantProjectionKey, ChatMessage>()
    internal val inboxTracker = OpenCodeInboxTracker()
    internal class InteractionRead {
        val permissions = mutableSetOf<String>()
        val forms = mutableSetOf<String>()
    }
    internal var interactionRead: InteractionRead? = null
    internal val messages = LinkedHashMap<String, Msg>()
    val pendingPermissions = LinkedHashMap<String, Permission>()
    val pendingForms = LinkedHashMap<String, Form>()

    /** A turn is running (OpenCode's execution.started … succeeded / failed / interrupted). */
    var isTurnActive = false
        internal set

    /** Last retry notice while the provider is busy ("Retrying (attempt 3): overloaded"). */
    var retryNotice: String? = null
        internal set
    var compacting = false
        internal set
    var lastTitle: String? = null
        internal set

    internal val compactionRecords = mutableListOf<ContextCompactionRecord>()
    internal var compactionBeforeTokens: Int? = null
    internal data class PostCompactionContext(val endedAtMs: Long, val usage: MetricValue<Int> = MetricValue.unknown())
    internal var postCompactionContext: PostCompactionContext? = null
    internal var lastTurnOutcome: String? = null
    internal var executionTurnId: String? = null
    internal var executionSeq: Long? = null
    internal var nativeOutcome: String? = null
    internal var isRateLimited = false
    internal var retryStatusActive = false

    /** Retries OpenCode scheduled in the current turn (provider busy / rate limited). */
    var retries = 0
        internal set

    /** The last retry's reason (shown when the app gives up). */
    var lastRetryError: String = ""
        internal set

    // Token totals change on native usage/history events, not text deltas.
    internal var cachedUsageSummary: SessionUsageSummary? = null

    fun reset(id: String) {
        cachedUsageSummary = null
        sessionId = id
        inboxTracker.reset()
        interactionRead = null
        completedProjections.clear()
        messages.clear()
        pendingPermissions.clear()
        pendingForms.clear()
        isTurnActive = false
        retryNotice = null
        compacting = false
        lastTitle = null
        compactionRecords.clear()
        compactionBeforeTokens = null
        postCompactionContext = null
        lastTurnOutcome = null
        executionTurnId = null
        executionSeq = null
        nativeOutcome = null
        isRateLimited = false
        retryStatusActive = false
    }

    val isEmpty get() = messages.isEmpty()

    // ------------------------------------------------------------------ history

    /** Replaces everything with the stored messages ([items] newest or oldest first, both work). */
    fun loadHistory(items: List<JsonObject>, active: Boolean, preserveInteractions: Boolean = false) =
        loadHistoryImpl(items, active, preserveInteractions)

    /** A partial newest page is usable only if its oldest record overlaps
     * the current transcript. Preserve everything strictly before it. */
    fun mergeRecentHistory(items: List<JsonObject>, preserveInteractions: Boolean = false): Boolean =
        mergeRecentHistoryImpl(items, preserveInteractions)

    // ------------------------------------------------------------------ live events

    /** The prompt was sent from the app: shown at once (OpenCode confirms it with the same id). */
    fun addLocalPrompt(id: String, text: String, attachmentNames: List<String>, images: List<ai.antigem.domain.model.ChatAttachment> = emptyList()) {
        val msg = Msg(id, "user", System.currentTimeMillis())
        msg.text = text
        msg.attachmentNames = attachmentNames
        msg.images = images
        msg.pending = true
        msg.local = true
        messages[id] = msg
        isTurnActive = true
        retries = 0
    }

    /** Removes a prompt shown before OpenCode had it (a command: OpenCode adds its own message for it). */
    fun dropLocal(id: String) {
        if (messages[id]?.local == true) messages.remove(id)
    }

    /** A stop drops local-only steered instructions that never received a native receipt. */
    fun dropPendingSupplements() {
        val pending = inboxTracker.pendingSupplements()
        if (pending.isEmpty()) return
        pending.forEach { id ->
            if (messages[id]?.role == "user") messages.remove(id)
            inboxTracker.cancel(id)
        }
    }

    /** The prompt the assistant message [assistantId] answers (the user message right before its turn). */
    fun promptBefore(assistantId: String): Msg? {
        var lastUser: Msg? = null
        for (m in messages.values) {
            if (m.id == assistantId) return lastUser
            if (m.role == "user") lastUser = m
        }
        return null
    }

    fun userMessage(id: String): Msg? = messages[id]?.takeIf { it.role == "user" }

    /** The user's prompts in this chat, oldest first (as sent: hidden blocks included). */
    fun userPrompts(): List<String> = messages.values.filter { it.role == "user" }.map { it.text }

    /**
     * The turn waits for the model itself: no command or tool is running, nothing waits for the user. Only then does
     * a long silence mean the provider is stuck.
     */
    val isWaitingOnModel: Boolean
        get() = isTurnActive && pendingPermissions.isEmpty() && pendingForms.isEmpty() && !compacting &&
            messages.values.none { m -> m.parts.any { it.kind == Part.Kind.TOOL && it.toolStatus == "RUNNING" && !it.awaitingPermission } }

    fun setNotice(text: String?) { retryNotice = text }

    /** A rejected, non-queued submission never started a native turn. */
    fun failLocalPrompt(id: String, title: String, message: String) {
        if (messages[id]?.pending == true) messages.remove(id)
        lastTurnOutcome = "failed"
        nativeOutcome = null
        endTurn(null)
        addError(title, message)
    }

    /** A rejected local draft is not a provider turn or a tool failure. */
    fun discardRejectedPrompt(id: String): Boolean {
        val local = messages[id] ?: return false
        if (!local.local || !local.pending) return false
        val wasCurrent = messages.values.lastOrNull { it.role == "user" }?.id == id
        messages.remove(id)
        if (wasCurrent) endTurn(null)
        return wasCurrent
    }

    /** Applies one event of this session; returns true when something visible changed. */
    fun apply(type: String, d: JsonObject, eventAtMs: Long = System.currentTimeMillis()): Boolean =
        applyImpl(type, d, eventAtMs)

    fun addPermission(p: Permission) {
        interactionRead?.permissions?.add(p.id)
        pendingPermissions[p.id] = p
        findTool(p.toolCallId)?.awaitingPermission = true
    }

    fun addForm(f: Form) {
        interactionRead?.forms?.add(f.id)
        pendingForms[f.id] = f
    }

    fun removePermission(id: String, rejected: Boolean): Boolean {
        interactionRead?.permissions?.add(id)
        val perm = pendingPermissions.remove(id) ?: return false
        findTool(perm.toolCallId)?.let {
            it.awaitingPermission = false
            if (rejected) { it.toolStatus = "REJECTED"; it.endedAt = System.currentTimeMillis() }
        }
        return true
    }

    fun removeForm(id: String) {
        interactionRead?.forms?.add(id)
        pendingForms.remove(id)
    }

    /** Merge native lists without rolling back changes observed while the request was in flight. */
    internal fun restoreInteractions(
        read: InteractionRead,
        permissions: List<Permission>?,
        forms: List<Form>?,
        active: Boolean = true,
    ): Boolean {
        val ownsRead = interactionRead === read
        if (ownsRead) {
            interactionRead = null
            if (permissions != null || !active) {
                pendingPermissions.keys.retainAll(read.permissions)
                for (permission in permissions.orEmpty()) {
                    if (permission.id !in read.permissions) pendingPermissions[permission.id] = permission
                }
            }
            if (forms != null || !active) {
                pendingForms.keys.retainAll(read.forms)
                for (form in forms.orEmpty()) {
                    if (form.id !in read.forms) pendingForms[form.id] = form
                }
            }
        }
        // History rebuilt the tool parts, so rebind the current approvals.
        for (permission in pendingPermissions.values) findTool(permission.toolCallId)?.awaitingPermission = true
        return ownsRead
    }

    /** A failure the app found itself (could not send, gave up after retries, no answer): an error card at the end. */
    fun addError(title: String, message: String) {
        val id = "err_" + System.nanoTime()
        val msg = Msg(id, "assistant", System.currentTimeMillis())
        msg.errorTitle = title
        msg.error = message
        msg.local = true
        messages[id] = msg
    }

    // ------------------------------------------------------------------ output & unified snapshots

    fun toChatMessages(conversationId: String): List<ChatMessage> = toChatMessagesImpl(conversationId)

    fun buildRunSnapshot(conversationId: String): AgentRunSnapshot = buildRunSnapshotImpl(conversationId)

    fun buildContextWindowState(
        modelLimits: OpenCodeModelLimits,
        compactionConfig: OpenCodeCompactionConfig? = null
    ): ContextWindowState = buildContextWindowState(
        maxContextTokens = modelLimits.effectiveContextTokens,
        autoCompactionThresholdTokens = computeAutoCompactionThreshold(modelLimits, compactionConfig)
    )

    fun buildContextWindowState(
        maxContextTokens: Int? = null,
        autoCompactionThresholdTokens: MetricValue<Int> = MetricValue.unknown()
    ): ContextWindowState = buildContextWindowStateImpl(maxContextTokens, autoCompactionThresholdTokens)

    fun buildSessionUsageSummary(conversationId: String): SessionUsageSummary = buildSessionUsageSummaryImpl(conversationId)

    companion object {
        /** Retries of a busy / rate-limited provider before the app stops the turn (OpenCode itself keeps going). */

        /** Tool ids as the chat renderer's markers accept them (some providers use ':' or '.'). */
        fun safeId(raw: String): String = ai.antigem.data.agent.safeTranscriptId(raw)

        fun formToolId(formId: String) = "form_" + safeId(formId)

        fun modelRef(m: JsonObject?): String? {
            val id = m.str("id") ?: return null
            val provider = m.str("providerID") ?: return id
            return "$provider/$id"
        }

        fun contentText(content: JsonArray?): String =
            content.orEmpty().mapNotNull { c -> c.obj()?.takeIf { it.str("type") == "text" }?.str("text") }.joinToString("\n").trim()

        fun toolTypeFor(name: String): ToolType = when (name.lowercase()) {
            "shell", "bash", "pty", "terminal" -> ToolType.BASH
            "read", "view" -> ToolType.VIEW_FILE
            "edit", "write", "patch", "apply_patch", "multiedit" -> ToolType.EDIT_FILE
            "glob", "find" -> ToolType.FIND
            "grep", "search", "codesearch" -> ToolType.GREP_SEARCH
            "list", "ls" -> ToolType.LIST_DIR
            "websearch", "web_search" -> ToolType.SEARCH_WEB
            "webfetch", "fetch", "web_fetch" -> ToolType.READ_URL
            "question" -> ToolType.ASK_CHOICE
            else -> if (name.contains("_") && !name.startsWith("todo")) ToolType.MCP else ToolType.UNKNOWN
        }

        fun describeTool(name: String, input: JsonObject): String {
            fun s(vararg keys: String) = keys.firstNotNullOfOrNull { input.str(it)?.takeIf { v -> v.isNotBlank() } }.orEmpty()
            fun file(vararg keys: String) = s(*keys).let { p -> p.substringAfterLast('/').ifBlank { p } }
            return when (name.lowercase()) {
                "shell", "bash" -> s("command", "cmd")
                "read", "view" -> file("path", "filePath", "file_path")
                "edit", "write", "patch", "multiedit" -> file("path", "filePath", "file_path")
                "apply_patch" -> "Apply a patch"
                "glob", "find" -> s("pattern", "glob")
                "grep", "search" -> s("pattern", "query") + s("path").takeIf { it.isNotBlank() }?.let { " in $it" }.orEmpty()
                "list", "ls" -> s("path").ifBlank { "." }
                "websearch", "web_search" -> s("query")
                "webfetch", "fetch" -> s("url")
                "task", "agent", "subagent" -> s("description", "prompt").take(80).ifBlank { "Subagent" }
                "todowrite" -> {
                    val todos = input.a("todos").orEmpty().mapNotNull { it.obj() }
                    "Todo list (${todos.count { it.str("status") == "completed" }}/${todos.size} done)"
                }
                "skill" -> s("name", "id")
                else -> input.entries.firstOrNull { it.value is JsonPrimitive }?.let { (it.value as JsonPrimitive).contentOrNull?.take(80) }.orEmpty()
            }.ifBlank { name }
        }

        internal fun isRateLimitText(text: String?): Boolean {
            val lower = text?.lowercase() ?: return false
            return listOf("rate limit", "rate-limit", "rate_limit", "429", "too many requests", "quota", "overloaded", "限流").any { lower.contains(it) }
        }

        /**
         * Parses OpenCode's `compaction` config object (`buffer` as percentage string or integer tokens, or legacy `reserved`).
         */
        fun parseCompactionConfig(obj: JsonObject?): OpenCodeCompactionConfig? {
            if (obj == null) return null
            val bufferSpec = (obj["buffer"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val reserved = obj.long("reserved")?.toInt()?.takeIf { it >= 0 }
            val autoDisabled = (obj["auto"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == false
            if (bufferSpec == null && reserved == null && !autoDisabled) return null
            return OpenCodeCompactionConfig(bufferSpec = bufferSpec, reservedTokens = reserved, autoDisabled = autoDisabled)
        }

        /**
         * Computes OpenCode v2's auto-compaction threshold (`usable - buffer`) and its [MetricSource].
         * - Explicit `compaction.buffer` (e.g. `"20%"` or integer token count) or legacy `compaction.reserved` -> [MetricSource.EXACT]
         * - OpenCode v2 default: `buffer = maxOf(16_000, (usable * 0.15).toInt())` when `usable > 16_000`,
         *   or `minOf(limit.output ?: 4096, usable / 4)` for tiny windows -> [MetricSource.ESTIMATED]
         */
        fun computeAutoCompactionThreshold(
            limits: OpenCodeModelLimits?,
            config: OpenCodeCompactionConfig? = null
        ): MetricValue<Int> {
            if (config?.autoDisabled == true) return MetricValue.unknown()
            val usable = limits?.effectiveContextTokens ?: return MetricValue.unknown()
            val explicitBuffer = parseExplicitBuffer(usable, config)
            if (explicitBuffer != null) {
                return MetricValue.exact((usable - explicitBuffer).coerceAtLeast(0))
            }
            val defaultBuffer = if (usable > 16_000) {
                maxOf(16_000, (usable * 0.15).toInt())
            } else {
                val outCap = limits.output?.takeIf { it > 0 } ?: 4_096
                minOf(outCap, usable / 4)
            }
            return MetricValue.estimated((usable - defaultBuffer).coerceAtLeast(0))
        }

        private fun parseExplicitBuffer(usable: Int, config: OpenCodeCompactionConfig?): Int? {
            if (config == null) return null
            val spec = config.bufferSpec?.trim()?.takeIf { it.isNotEmpty() }
            if (spec != null) {
                if (spec.endsWith("%")) {
                    val pct = spec.removeSuffix("%").trim().toDoubleOrNull()
                    if (pct != null && pct >= 0.0 && pct <= 100.0) {
                        return (usable * (pct / 100.0)).toInt().coerceAtLeast(0)
                    }
                } else {
                    val tokens = spec.toDoubleOrNull()?.toInt()
                    if (tokens != null && tokens >= 0) {
                        return tokens
                    }
                }
            }
            val reserved = config.reservedTokens
            if (reserved != null && reserved >= 0) {
                return reserved
            }
            return null
        }

        fun todoChecklist(input: JsonObject): String = ai.antigem.data.agent.renderTodoChecklist(input)
    }
}
