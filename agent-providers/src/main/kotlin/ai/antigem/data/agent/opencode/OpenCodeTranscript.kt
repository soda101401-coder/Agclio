package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.domain.model.toSemanticCategory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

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
    val reservedTokens: Int? = null
)

/**
 * One OpenCode chat as the app shows it. OpenCode's v2 messages (`GET /session/{id}/message`) and its live events
 * (`/event`) describe the same thing — user prompts, assistant steps made of text / reasoning / tool parts — so both
 * are folded into the same model here and rendered into [ChatMessage]s. Consecutive assistant steps after a prompt
 * become one assistant message (like a Claude turn), with their token usage summed.
 *
 * Not thread safe: the backend only touches it on its single worker.
 */
class OpenCodeTranscript(var sessionId: String = "", private val attachmentContext: android.content.Context? = null) {

    class Part(val key: String, val kind: Kind) {
        enum class Kind { TEXT, REASONING, TOOL }
        val text = StringBuilder()
        var streaming = false
        // tool
        var toolName: String = ""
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

    private data class StepVersion(val id: String, val version: Long)
    private data class AssistantProjectionKey(
        val conversationId: String,
        val trailing: Boolean,
        val steps: List<StepVersion>,
    )
    private val completedProjections = HashMap<AssistantProjectionKey, ChatMessage>()
    private val messages = LinkedHashMap<String, Msg>()
    val pendingPermissions = LinkedHashMap<String, Permission>()
    val pendingForms = LinkedHashMap<String, Form>()

    /** A turn is running (OpenCode's execution.started … succeeded / failed / interrupted). */
    var isTurnActive = false
        private set

    /** Last retry notice while the provider is busy ("Retrying (attempt 3): overloaded"). */
    var retryNotice: String? = null
        private set
    var compacting = false
        private set
    var lastTitle: String? = null
        private set

    private val compactionRecords = mutableListOf<ContextCompactionRecord>()
    private var compactionBeforeTokens: Int? = null
    private var lastTurnOutcome: String? = null
    private var isRateLimited = false
    private var retryStatusActive = false

    fun reset(id: String) {
        cachedUsageSummary = null
        sessionId = id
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
        lastTurnOutcome = null
        isRateLimited = false
        retryStatusActive = false
    }

    val isEmpty get() = messages.isEmpty()

    // ------------------------------------------------------------------ history

    /** Replaces everything with the stored messages ([items] newest or oldest first, both work). */
    fun loadHistory(items: List<JsonObject>, active: Boolean) {
        replaceHistory(items, active, emptyList())
    }

    /** A partial newest page is usable only if its oldest record overlaps
     * the current transcript. Preserve everything strictly before it. */
    fun mergeRecentHistory(items: List<JsonObject>): Boolean {
        val oldest = items.minOfOrNull { it.o("time").long("created") ?: return false } ?: return false
        val ids = items.mapNotNull { it.str("id") }.toSet()
        if (messages.values.none { it.id in ids && it.created == oldest }) return false
        // Reject a split boundary or a page that has not persisted the
        // observed tail yet. Do not treat missing live records as deletions.
        if (messages.values.any { it.created >= oldest && it.id !in ids && !it.local && !it.pending }) return false
        val prefix = messages.values.filter { it.created < oldest && it.id !in ids }
        replaceHistory(items, false, prefix)
        return true
    }

    private fun replaceHistory(items: List<JsonObject>, active: Boolean, prefix: List<Msg>) {
        cachedUsageSummary = null
        // prompts sent a moment ago (and the app's own error cards) that the stored list does not show yet stay visible:
        // without this a prompt sent while the previous turn's history was loading vanished, and its reply was glued
        // to the answer before it
        val storedIds = items.mapNotNull { it.str("id") }.toHashSet()
        val prefixIds = prefix.map { it.id }.toHashSet()
        val keep = messages.values.filter { (it.local || it.pending) && it.id !in storedIds && it.id !in prefixIds }
        val childIds = messages.values.flatMap { msg ->
            msg.parts.mapNotNull { part -> part.nativeChildId?.let { (msg.id to part.key) to it } }
        }.toMap()
        if (prefix.isEmpty()) completedProjections.clear()
        else completedProjections.keys.removeAll { key -> key.steps.any { it.id !in prefixIds } }
        messages.clear()
        for (msg in prefix) messages[msg.id] = msg
        val sorted = items.sortedWith(compareBy({ it.o("time").long("created") ?: 0L }, { it.str("id") ?: "" }))
        for (m in sorted) applyStored(m)
        for (msg in messages.values) for (part in msg.parts) {
            if (part.nativeChildId == null) part.nativeChildId = childIds[msg.id to part.key]
        }
        if (keep.isNotEmpty()) {
            val merged = (messages.values + keep).sortedBy { it.created }
            messages.clear()
            for (m in merged) messages[m.id] = m
        }
        isTurnActive = active
        if (!active) {
            for (msg in messages.values) for (part in msg.parts) {
                part.streaming = false
                if (part.kind == Part.Kind.TOOL && part.toolStatus == "RUNNING") part.toolStatus = "TERMINATED"
            }
        }
    }

    private fun applyStored(m: JsonObject) {
        val id = m.str("id") ?: return
        val created = m.o("time").long("created") ?: 0L
        when (m.str("type")) {
            "user" -> {
                val msg = Msg(id, "user", created)
                msg.text = m.str("text") ?: m.o("payload").str("text") ?: ""
                val files = (m.a("files") ?: m.o("payload").a("files")).orEmpty().mapNotNull { it.obj() }
                // Native stored payloads are attachment cards, not just names.
                val inline = files.mapIndexedNotNull { i, f ->
                    val uri = f.str("uri").orEmpty()
                    val mime = f.str("mime") ?: uri.takeIf { it.startsWith("data:") }?.substringAfter("data:")?.substringBefore(';')
                        ?: "application/octet-stream"
                    val data = f.str("data")?.takeIf { it.isNotBlank() }
                        ?: uri.takeIf { it.startsWith("data:") && it.contains(";base64,") }?.substringAfter(";base64,")
                    if (data.isNullOrBlank()) null
                    else i to ai.antigem.domain.model.ChatAttachment(
                        id = "${id}_file_$i", name = f.str("name") ?: if (mime.startsWith("image/")) "image" else "attachment",
                        path = "", isImage = mime.startsWith("image/"), mimeType = mime, base64 = data
                    )
                }
                msg.images = ai.antigem.data.files.AttachedFiles.restoreMessage(
                    attachmentContext, sessionId, "opencode", id, "", inline.map { it.second }
                ).second
                val restoredIndices = inline.map { it.first }.toSet()
                val fileNames = files.map { f ->
                    f.str("name")?.takeIf { it.isNotBlank() }
                        ?: f.str("uri")?.takeUnless { it.startsWith("data:") }
                            ?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                }
                msg.attachmentNames = files.mapIndexedNotNull { i, f ->
                    if (i in restoredIndices) return@mapIndexedNotNull null
                    val name = fileNames[i]
                    // A local original can recover one omitted payload, but a shared filename
                    // cannot prove that two distinct native file parts are the same attachment.
                    val recovered = name != null && fileNames.count { it == name } == 1 &&
                        msg.images.count { original ->
                            original.name == name && !original.localUri.isNullOrBlank() &&
                                (f.str("mime") == null || f.str("mime") == original.mimeType) &&
                                inline.none { (_, native) ->
                                    !original.base64.isNullOrBlank() && original.base64 == native.base64
                                }
                        } == 1
                    if (recovered) null else name ?: "attachment"
                }
                messages[id] = msg
            }
            "assistant" -> {
                val msg = Msg(id, "assistant", created)
                msg.model = modelRef(m.o("model"))
                msg.agent = m.str("agent")
                msg.completed = m.o("time").long("completed")
                msg.finish = m.str("finish")
                applyTokens(msg, m.o("tokens"), m.dbl("cost"))
                m.o("error")?.let { setError(msg, it) }
                var textN = 0
                var reasoningN = 0
                for (c in m.a("content").orEmpty()) {
                    val co = c.obj() ?: continue
                    when (co.str("type")) {
                        "text" -> Part("text:${textN++}", Part.Kind.TEXT).also { it.text.append(co.str("text").orEmpty()); msg.parts.add(it) }
                        "reasoning" -> Part("reasoning:${reasoningN++}", Part.Kind.REASONING).also { it.text.append(co.str("text").orEmpty()); msg.parts.add(it) }
                        "tool" -> {
                            val p = Part("tool:${co.str("id")}", Part.Kind.TOOL)
                            p.toolName = co.str("name").orEmpty()
                            val state = co.o("state")
                            state.o("input")?.let { p.toolInput = it }
                            p.nativeChildId = childIdFromMetadata(state.o("metadata"))
                            p.toolOutput = contentText(state.a("content"))
                            p.toolStatus = when (state.str("status")) {
                                "completed" -> "SUCCESS"
                                "error", "failed" -> "FAILED"
                                else -> "RUNNING"
                            }
                            state.o("error")?.let { p.toolError = it.str("message"); if (p.toolStatus == "RUNNING") p.toolStatus = "FAILED" }
                            state.o("metadata").long("exit")?.let { p.exitCode = it.toInt() }
                            p.toolAnswers = answersOf(state.o("metadata"))
                            p.startedAt = co.o("time").long("ran") ?: co.o("time").long("created")
                            p.endedAt = co.o("time").long("completed")
                            msg.parts.add(p)
                        }
                    }
                }
                messages[id] = msg
            }
            "idle" -> {
                // a failed run leaves its error on the idle marker
                if (m.str("outcome") == "failed") {
                    m.o("error")?.let { err -> lastAssistant()?.let { setError(it, err) } }
                }
            }
            "compaction", "summary" -> {
                val msg = Msg(id, "summary", created)
                msg.text = m.str("text") ?: m.str("summary") ?: "The conversation was compacted."
                messages[id] = msg
            }
        }
    }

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

    /** Retries OpenCode scheduled in the current turn (provider busy / rate limited). */
    var retries = 0
        private set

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

    fun removeLocalPrompt(id: String) {
        if (messages[id]?.pending == true) messages.remove(id)
    }

    /** Applies one event of this session; returns true when something visible changed. */
    fun apply(type: String, d: JsonObject): Boolean {
        when (type) {
            "session.execution.started" -> {
                isTurnActive = true
                retryNotice = null
                retries = 0
                lastTurnOutcome = null
                isRateLimited = false
                retryStatusActive = false
            }
            "session.execution.succeeded" -> { lastTurnOutcome = "succeeded"; endTurn(null) }
            "session.idle" -> {
                // Legacy idle is a liveness signal, not a new execution result.
                if (!isTurnActive) return false
                lastTurnOutcome = lastTurnOutcome ?: "succeeded"
                endTurn(null)
            }
            "session.execution.interrupted" -> { lastTurnOutcome = "interrupted"; endTurn(null) }
            "session.execution.failed" -> { lastTurnOutcome = "failed"; endTurn(d.o("error")) }
            "session.status" -> {
                val status = d.o("status") ?: d
                when (status.str("type")) {
                    "idle" -> {
                        if (!isTurnActive) return false
                        lastTurnOutcome = lastTurnOutcome ?: "succeeded"
                        endTurn(null)
                    }
                    "busy" -> {
                        isTurnActive = true
                        retryNotice = null
                        lastTurnOutcome = null
                        isRateLimited = false
                        retryStatusActive = false
                    }
                    "retry" -> {
                        isTurnActive = true
                        retryStatusActive = true
                        retries = status.long("attempt")?.toInt() ?: retries
                        val msg = status.str("message")
                        retryNotice = msg
                        if (!msg.isNullOrBlank()) lastRetryError = msg.take(160)
                        isRateLimited = isRateLimitText(msg) || isRateLimitText(status.str("reason"))
                    }
                    else -> return false
                }
            }
            "session.inbox.enqueued" -> {
                val id = d.str("inboxID") ?: return false
                val item = d.o("item")
                if (item.str("type") != "user") return false
                val existing = messages[id]
                if (existing != null) {
                    existing.pending = false
                    return false
                }
                val msg = Msg(id, "user", System.currentTimeMillis())
                msg.text = item.o("payload").str("text").orEmpty()
                messages[id] = msg
            }
            "session.inbox.delivered" -> messages[d.str("inboxID")]?.pending = false
            "session.inbox.cancelled" -> messages.remove(d.str("inboxID"))
            "session.step.started" -> {
                isTurnActive = true
                retryNotice = null
                isRateLimited = false
                retryStatusActive = false
                val msg = assistant(d.str("assistantMessageID") ?: return false, d.long("started"))
                val nextModel = modelRef(d.o("model")) ?: msg.model
                if (msg.model != nextModel) cachedUsageSummary = null
                msg.model = nextModel
                msg.agent = d.str("agent") ?: msg.agent
            }
            "session.step.ended" -> {
                val msg = messages[d.str("assistantMessageID")] ?: return false
                msg.projectionVersion++
                msg.finish = d.str("finish")
                cachedUsageSummary = null
                msg.completed = System.currentTimeMillis()
                applyTokens(msg, d.o("tokens"), d.dbl("cost"))
                val ctxAfter = (msg.inputTokens + msg.cacheRead + msg.cacheWrite).toInt()
                if (ctxAfter > 0 && compactionRecords.isNotEmpty() && compactionRecords.last().afterTokens == null) {
                    val lastRec = compactionRecords.last()
                    compactionRecords[compactionRecords.lastIndex] = lastRec.copy(afterTokens = ctxAfter)
                }
                msg.parts.forEach { it.streaming = false }
            }
            "session.step.failed" -> {
                val msg = messages[d.str("assistantMessageID")] ?: return false
                msg.projectionVersion++
                d.o("error")?.let { setError(msg, it) }
                msg.parts.forEach { it.streaming = false }
            }
            "session.text.started", "session.text.delta", "session.text.ended",
            "session.reasoning.started", "session.reasoning.delta", "session.reasoning.ended" -> {
                val msg = assistant(d.str("assistantMessageID") ?: return false, null)
                val reasoning = type.startsWith("session.reasoning")
                val key = (if (reasoning) "reasoning:" else "text:") + (d.long("ordinal") ?: 0L)
                val part = msg.parts.find { it.key == key }
                    ?: Part(key, if (reasoning) Part.Kind.REASONING else Part.Kind.TEXT).also { msg.parts.add(it) }
                when {
                    type.endsWith(".started") -> part.streaming = true
                    type.endsWith(".delta") -> { part.text.append(d.str("delta").orEmpty()); part.streaming = true }
                    else -> {
                        d.str("text")?.let { part.text.setLength(0); part.text.append(it) }
                        part.streaming = false
                    }
                }
            }
            "session.tool.input.started", "session.tool.input.ended", "session.tool.called",
            "session.tool.progress", "session.tool.success", "session.tool.failed" -> {
                val msg = assistant(d.str("assistantMessageID") ?: return false, null)
                val toolId = d.str("id") ?: return false
                val key = "tool:$toolId"
                val part = msg.parts.find { it.key == key } ?: Part(key, Part.Kind.TOOL).also { msg.parts.add(it) }
                d.str("name")?.let { part.toolName = it }
                childIdFromMetadata(d.o("metadata"))?.let { part.nativeChildId = it }
                when (type) {
                    "session.tool.input.started" -> { part.toolStatus = "RUNNING"; part.startedAt = System.currentTimeMillis() }
                    "session.tool.input.ended" -> d.str("text")?.let { t ->
                        runCatching { OpenCodeJson.parseToJsonElement(t) }.getOrNull().obj()?.let { part.toolInput = it }
                    }
                    "session.tool.called" -> d.o("input")?.let { part.toolInput = it }
                    "session.tool.progress" -> d.o("metadata").let { md ->
                        (md.str("output") ?: md.str("stdout"))?.let { part.toolOutput = it }
                    }
                    "session.tool.success" -> {
                        part.toolStatus = "SUCCESS"
                        part.awaitingPermission = false
                        part.toolOutput = contentText(d.a("content")).ifBlank { part.toolOutput }
                        d.o("metadata").long("exit")?.let { part.exitCode = it.toInt() }
                        answersOf(d.o("metadata"))?.let { part.toolAnswers = it }
                        part.endedAt = System.currentTimeMillis()
                    }
                    "session.tool.failed" -> {
                        part.toolStatus = "FAILED"
                        part.awaitingPermission = false
                        part.toolError = d.o("error").str("message")
                        part.toolOutput = contentText(d.a("content")).ifBlank { part.toolOutput }
                        part.endedAt = System.currentTimeMillis()
                    }
                }
            }
            "session.retry.scheduled" -> {
                // "attempt" is the attempt about to run: attempt 2 is the first retry
                retries = d.long("attempt")?.let { (it - 1).toInt() } ?: (retries + 1)
                val error = d.o("error")
                val why = error.str("message").orEmpty().take(160)
                val status = error.long("status")
                val kind = error.str("type").orEmpty()
                isRateLimited = status == 429L || kind.contains("rate-limit", ignoreCase = true) || isRateLimitText(why)
                val reason = when {
                    status == 401L || status == 403L || kind.contains("auth", ignoreCase = true) -> "提供商认证失败"
                    isRateLimited -> "提供商限流或繁忙"
                    status != null -> "提供商 HTTP $status"
                    else -> "模型请求失败"
                }
                retryStatusActive = true
                retryNotice = "$reason —— 第 $retries 次重试" + if (why.isNotBlank()) ": $why" else kind.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                lastRetryError = why
            }
            "session.compaction.started" -> {
                compacting = true
                compactionBeforeTokens = latestContextTokens()
            }
            "session.compaction.ended" -> {
                cachedUsageSummary = null
                compacting = false
                compactionRecords.add(
                    ContextCompactionRecord(
                        timestampMs = System.currentTimeMillis(),
                        beforeTokens = compactionBeforeTokens,
                        afterTokens = null,
                        summary = "上下文已压缩"
                    )
                )
                compactionBeforeTokens = null
            }
            "session.compaction.failed" -> {
                compacting = false
                compactionBeforeTokens = null
            }
            "session.renamed" -> lastTitle = d.str("title")
            "permission.asked" -> {
                val id = d.str("id") ?: return false
                val src = d.o("source")
                val perm = Permission(
                    id = id,
                    sessionId = d.str("sessionID") ?: sessionId,
                    action = d.str("action").orEmpty(),
                    resources = d.a("resources").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    save = d.a("save").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    toolCallId = src.str("id"),
                    messageId = src.str("messageID"),
                    metadata = d.o("metadata") ?: JsonObject(emptyMap())
                )
                pendingPermissions[id] = perm
                findTool(perm.toolCallId)?.awaitingPermission = true
            }
            "permission.replied" -> {
                val perm = pendingPermissions.remove(d.str("requestID")) ?: return false
                findTool(perm.toolCallId)?.let {
                    it.awaitingPermission = false
                    if (d.str("reply") == "reject") { it.toolStatus = "REJECTED"; it.endedAt = System.currentTimeMillis() }
                }
            }
            "form.created" -> {
                val f = d.o("form") ?: return false
                val id = f.str("id") ?: return false
                pendingForms[id] = Form(id, f.str("sessionID") ?: sessionId, f.str("title").orEmpty(), f.a("fields").orEmpty().mapNotNull { it.obj() },
                    f.o("metadata") ?: JsonObject(emptyMap()))
            }
            "form.replied", "form.cancelled" -> pendingForms.remove(d.str("formID") ?: d.str("id") ?: d.o("form").str("id"))
            else -> return false
        }
        return true
    }

    fun addPermission(p: Permission) {
        pendingPermissions[p.id] = p
        findTool(p.toolCallId)?.awaitingPermission = true
    }

    fun addForm(f: Form) { pendingForms[f.id] = f }

    fun removePermission(id: String, rejected: Boolean) {
        val perm = pendingPermissions.remove(id) ?: return
        findTool(perm.toolCallId)?.let {
            it.awaitingPermission = false
            if (rejected) { it.toolStatus = "REJECTED"; it.endedAt = System.currentTimeMillis() }
        }
    }

    fun removeForm(id: String) { pendingForms.remove(id) }

    /** The last retry's reason (shown when the app gives up). */
    var lastRetryError: String = ""
        private set

    /** A failure the app found itself (could not send, gave up after retries, no answer): an error card at the end. */
    fun addError(title: String, message: String) {
        val id = "err_" + System.nanoTime()
        val msg = Msg(id, "assistant", System.currentTimeMillis())
        msg.errorTitle = title
        msg.error = message
        msg.local = true
        messages[id] = msg
    }

    private fun endTurn(error: JsonObject?) {
        isTurnActive = false
        retryNotice = null
        compacting = false
        isRateLimited = false
        retryStatusActive = false
        for (msg in messages.values) {
            msg.pending = false
            var changed = false
            for (p in msg.parts) {
                if (p.streaming) {
                    p.streaming = false
                    changed = true
                }
                if (p.kind == Part.Kind.TOOL && p.toolStatus == "RUNNING") {
                    p.toolStatus = "TERMINATED"
                    changed = true
                }
            }
            if (changed) msg.projectionVersion++
        }
        if (error != null) {
            val target = lastAssistant()
            if (target != null && target.error == null) setError(target, error) else if (target == null) {
                addError(errorTitle(error), error.str("message").orEmpty())
            }
        }
    }

    private fun assistant(id: String, started: Long?): Msg =
        (messages[id] ?: Msg(id, "assistant", started ?: System.currentTimeMillis()).also { messages[id] = it })
            .also { it.projectionVersion++ }

    private fun lastAssistant(): Msg? = messages.values.lastOrNull { it.role == "assistant" }

    private fun findTool(toolId: String?): Part? {
        if (toolId == null) return null
        val key = "tool:$toolId"
        for (msg in messages.values.reversed()) msg.parts.find { it.key == key }?.let {
            msg.projectionVersion++
            return it
        }
        return null
    }

    private fun applyTokens(msg: Msg, t: JsonObject?, cost: Double?) {
        if (t == null) return
        msg.inputTokens = t.long("input") ?: 0
        msg.outputTokens = t.long("output") ?: 0
        msg.reasoningTokens = t.long("reasoning") ?: 0
        msg.cacheRead = t.o("cache").long("read") ?: 0
        msg.cacheWrite = t.o("cache").long("write") ?: 0
        if (cost != null) msg.cost = cost
    }

    private fun setError(msg: Msg, err: JsonObject) {
        msg.projectionVersion++
        msg.errorTitle = errorTitle(err)
        msg.error = err.str("message") ?: err.toString()
        msg.errorAuth = isAuthError(err)
    }

    private fun isAuthError(err: JsonObject): Boolean {
        val type = err.str("type").orEmpty().lowercase()
        val status = err.long("status")
        val text = (err.str("message").orEmpty() + " " + err.o("response").str("body").orEmpty()).lowercase()
        return type.contains("auth") || status == 401L || status == 403L ||
            listOf("unauthorized", "invalid api key", "invalid_api_key", "incorrect api key", "expired", "not signed in", "invalid token", "authentication").any { text.contains(it) }
    }

    private fun errorTitle(err: JsonObject): String = when {
        err.str("type")?.contains("rate-limit") == true -> "Rate limited"
        err.str("type")?.contains("auth") == true -> "Not signed in to the provider"
        err.str("type")?.startsWith("provider") == true -> "Provider error"
        else -> "OpenCode error"
    }

    // ------------------------------------------------------------------ output

    fun toChatMessages(conversationId: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        val retained = HashSet<AssistantProjectionKey>()
        val group = mutableListOf<Msg>()
        // [trailing]: the replies after the last prompt (only those can be the one streaming now)
        fun flush(trailing: Boolean = false) {
            if (group.isNotEmpty()) {
                // A form can target an older step; keep pending form projections live.
                val message = if (!(trailing && isTurnActive) && pendingForms.isEmpty()) {
                    val key = AssistantProjectionKey(conversationId, trailing,
                        group.map { StepVersion(it.id, it.projectionVersion) })
                    retained.add(key)
                    completedProjections.getOrPut(key) { assistantMessage(conversationId, group, trailing) }
                } else assistantMessage(conversationId, group, trailing)
                out.add(message)
            }
            group.clear()
        }
        for (m in messages.values) {
            when (m.role) {
                "user" -> {
                    flush()
                    // files sent by path are listed in the message's hidden text: shown as cards
                    val (text, files) = ai.antigem.data.files.AttachedFiles.extract(m.text, m.id)
                    out.add(
                        ChatMessage(
                            id = m.id,
                            conversationId = conversationId,
                            role = MessageRole.USER,
                            content = text + m.attachmentNames.takeIf { it.isNotEmpty() }?.let { "\n\n📎 " + it.joinToString(", ") }.orEmpty(),
                            attachments = m.images + files,
                            createdAt = m.created
                        )
                    )
                }
                "summary" -> {
                    flush()
                    out.add(
                        ChatMessage(
                            id = m.id,
                            conversationId = conversationId,
                            role = MessageRole.SUMMARY,
                            content = m.text,
                            contextSummary = m.text,
                            createdAt = m.created,
                            structuredBlocks = listOf(
                                StructuredBlock.CompactionEvent(
                                    id = safeId(m.id),
                                    sequence = 0,
                                    timestampMs = m.created,
                                    status = ExecutionState.SUCCESS,
                                    nativeEventId = m.id,
                                    summary = m.text.ifBlank { "上下文已压缩" }
                                )
                            ),
                            nativeEventId = m.id
                        )
                    )
                }
                else -> group.add(m)
            }
        }
        flush(trailing = true)
        completedProjections.keys.retainAll(retained)
        // the last assistant block streams while the turn runs (keep live tokenUsage/turnUsage visible!)
        if (isTurnActive) {
            val i = out.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (i >= 0 && i == out.lastIndex) out[i] = out[i].copy(isStreaming = true)
        }
        return out
    }

    private fun assistantMessage(conversationId: String, steps: List<Msg>, trailing: Boolean): ChatMessage {
        val content = mutableListOf<String>()
        val thoughts = mutableListOf<String>()
        val tools = mutableListOf<ToolCall>()
        val blocks = mutableListOf<StructuredBlock>()
        var inputSum = 0
        var outputSum = 0
        var reasoningSum = 0
        var cacheReadSum = 0
        var cacheWriteSum = 0
        var requestCount = 0
        var cost = 0.0
        var model: String? = null
        // only the reply after the newest prompt streams: right after a new prompt (before its reply has a step) the
        // previous reply is finished and keeps its usage card and actions
        val active = isTurnActive && trailing
        var seq = 0

        // Scan once: text before any later tool is intermediate, without allocating
        // a flattened list or scanning its remaining suffix for each text part.
        var lastTextFlatIdx = -1
        var lastToolFlatIdx = -1
        var flatIdx = 0
        for (step in steps) for (part in step.parts) {
            if (part.kind == Part.Kind.TEXT && part.text.isNotBlank()) lastTextFlatIdx = flatIdx
            if (part.kind == Part.Kind.TOOL) lastToolFlatIdx = flatIdx
            flatIdx++
        }
        val trailingForms = if (trailing && pendingForms.isNotEmpty()) {
            val toolKeys = messages.values.asSequence().flatMap { it.parts.asSequence() }
                .map { it.key }.toHashSet()
            pendingForms.values.filter { it.toolCallId == null || "tool:${it.toolCallId}" !in toolKeys }
        } else emptyList()
        val hasTrailingExtraForms = trailingForms.isNotEmpty()
        flatIdx = 0

        for (step in steps) {
            model = step.model ?: model
            for (p in step.parts) {
                val curIdx = flatIdx++
                when (p.kind) {
                    Part.Kind.REASONING -> {
                        val t = p.text.toString().trim()
                        if (t.isNotBlank()) {
                            val isThoughtStreaming = p.streaming && active
                            val tag = if (isThoughtStreaming) ":streaming" else ""
                            content.add("<!-- thought$tag -->\n$t\n<!-- /thought -->")
                            thoughts.add(t)
                            blocks.add(
                                StructuredBlock.Thinking(
                                    id = safeId("${step.id}_${p.key}"),
                                    sequence = seq++,
                                    timestampMs = step.created,
                                    status = if (isThoughtStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                                    nativeEventId = p.key,
                                    text = t,
                                    isStreaming = isThoughtStreaming
                                )
                            )
                        }
                    }
                    Part.Kind.TEXT -> p.text.toString().trim().takeIf { it.isNotBlank() }?.let { txt ->
                        content.add(txt)
                        val hasFollowingTool = hasTrailingExtraForms || lastToolFlatIdx > curIdx
                        val isFinal = !active && !hasFollowingTool && curIdx == lastTextFlatIdx
                        blocks.add(
                            StructuredBlock.Text(
                                id = safeId("${step.id}_${p.key}"),
                                sequence = seq++,
                                timestampMs = step.created,
                                status = if (p.streaming && active) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                                nativeEventId = p.key,
                                markdown = txt,
                                isIntermediate = hasFollowingTool,
                                isFinal = isFinal,
                                isStreaming = p.streaming && active
                            )
                        )
                    }
                    Part.Kind.TOOL -> {
                        // a question waiting for its answer: the form's card takes the tool card's place (once the tool
                        // has finished it is answered, even if the form's "replied" event never came)
                        val form = if (p.toolStatus != "RUNNING") null
                            else pendingForms.values.firstOrNull { it.toolCallId != null && "tool:${it.toolCallId}" == p.key }
                        val call = form?.let { formCall(it) } ?: toolCall(p)
                        if (tools.none { it.id == call.id }) {
                            tools.add(call)
                            content.add("<!-- tool_call:${call.id} -->")
                            blocks.add(structuredBlockForTool(step, p, call, form, seq++))
                        }
                    }
                }
            }
            step.error?.let { e ->
                val title = step.errorTitle ?: "OpenCode error"
                val action = if (step.errorAuth) "opencode_providers" else null
                content.add(ChatErrorPresentation(title, e, action = action).marker())
                blocks.add(
                    StructuredBlock.ErrorDetail(
                        id = "err_${safeId(step.id)}",
                        sequence = seq++,
                        timestampMs = step.completed ?: step.created,
                        status = ExecutionState.FAILED,
                        nativeEventId = step.id,
                        title = title,
                        userMessage = e,
                        shortError = e,
                        actionHint = action
                    )
                )
            }
            inputSum += step.inputTokens.toInt()
            outputSum += step.outputTokens.toInt()
            reasoningSum += step.reasoningTokens.toInt()
            cacheReadSum += step.cacheRead.toInt()
            cacheWriteSum += step.cacheWrite.toInt()
            if (step.inputTokens > 0L || step.outputTokens > 0L || step.reasoningTokens > 0L || step.cacheRead > 0L) {
                requestCount++
            }
            cost += step.cost
        }
        // any other question (form) is shown as a choice card at the end of the newest reply only
        if (trailingForms.isNotEmpty()) {
            for (f in trailingForms) {
                val call = formCall(f) ?: continue
                if (tools.any { it.id == call.id }) continue
                tools.add(call)
                content.add("<!-- tool_call:${call.id} -->")
                blocks.add(
                    StructuredBlock.InteractionRequest(
                        id = call.id,
                        sequence = seq++,
                        timestampMs = System.currentTimeMillis(),
                        status = ExecutionState.WAITING_INPUT,
                        nativeEventId = f.id,
                        kind = "question",
                        title = call.questionnaire?.title ?: call.command,
                        description = call.questionnaire?.questions?.firstOrNull()?.prompt ?: call.command,
                        toolCall = call
                    )
                )
            }
        }
        val first = steps.first()
        val last = steps.last()
        val started = first.created
        val ended = last.completed
        val total = inputSum + outputSum + reasoningSum + cacheReadSum + cacheWriteSum
        val durationMs = if (ended != null && ended > started) ended - started else 0L
        val turnUsageStats = if (total == 0 && requestCount == 0) null else TurnUsageStats(
            turnId = first.id,
            modelId = model,
            inputTokens = inputSum,
            outputTokens = outputSum,
            reasoningTokens = reasoningSum,
            cacheReadTokens = cacheReadSum,
            cacheWriteTokens = cacheWriteSum,
            requestCount = requestCount,
            durationMs = durationMs,
            costUsd = cost.takeIf { it > 0 },
            source = MetricSource.EXACT,
            updatedAtMs = ended ?: System.currentTimeMillis(),
            isLive = active
        )
        return ChatMessage(
            id = first.id,
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = content.joinToString("\n\n").trim(),
            thoughtText = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() },
            toolCalls = tools,
            isStreaming = active,
            tokenUsage = turnUsageStats?.toLegacyTokenUsage(),
            createdAt = started,
            modelId = model,
            structuredBlocks = blocks,
            turnUsage = turnUsageStats,
            nativeTurnId = first.id,
            nativeEventId = first.id
        )
    }

    private fun childIdFromMetadata(metadata: JsonObject?): String? =
        (metadata.str("sessionID") ?: metadata.str("sessionId"))?.takeIf { it.isNotBlank() }

    private fun structuredBlockForTool(step: Msg, p: Part, call: ToolCall, form: Form?, sequence: Int): StructuredBlock {
        val ts = p.startedAt ?: step.created
        val execState = ExecutionState.fromLegacyStatus(call.status)
        val lower = p.toolName.lowercase()
        return when {
            form != null || lower == "question" -> StructuredBlock.InteractionRequest(
                id = call.id,
                sequence = sequence,
                timestampMs = ts,
                status = execState,
                nativeEventId = form?.id ?: p.key,
                kind = "question",
                title = call.questionnaire?.title ?: call.command,
                description = call.questionnaire?.questions?.firstOrNull()?.prompt ?: call.command,
                toolCall = call
            )
            lower == "todowrite" -> {
                val planSteps = p.toolInput.a("todos").orEmpty().mapNotNull { it.obj() }.map { todo ->
                    PlanStepItem(
                        text = todo.str("content").orEmpty(),
                        status = todo.str("status") ?: "pending"
                    )
                }
                StructuredBlock.PlanProgress(
                    id = call.id,
                    sequence = sequence,
                    timestampMs = ts,
                    status = execState,
                    nativeEventId = p.key,
                    title = call.command,
                    steps = planSteps,
                    markdownSummary = call.output
                )
            }
            lower in setOf("task", "agent", "subagent") -> StructuredBlock.SubagentActivity(
                id = call.id,
                sequence = sequence,
                timestampMs = ts,
                status = execState,
                nativeEventId = p.key,
                childConversationId = p.nativeChildId ?: p.toolInput.str("sessionID") ?: p.toolInput.str("session_id"),
                role = p.toolInput.str("subagent_type") ?: p.toolInput.str("agent") ?: p.toolName,
                agentType = p.toolInput.str("subagent_type") ?: p.toolInput.str("agent") ?: p.toolName,
                taskPrompt = p.toolInput.str("description") ?: p.toolInput.str("prompt").orEmpty(),
                resultSummary = p.toolOutput.take(240),
                durationMs = call.durationMs
            )
            else -> StructuredBlock.ToolExecution(
                id = call.id,
                sequence = sequence,
                timestampMs = ts,
                status = execState,
                nativeEventId = p.key,
                toolCallId = call.id,
                toolCall = call,
                category = call.toolType.toSemanticCategory(call.name, call.command),
                argumentsSummary = call.command,
                argumentsRaw = p.toolInput.toString(),
                targetObject = extractTargetObject(p.toolName, p.toolInput, call.command)
            )
        }
    }

    private fun extractTargetObject(toolName: String, input: JsonObject, fallback: String): String? {
        fun firstNonBlank(vararg keys: String) = keys.firstNotNullOfOrNull { input.str(it)?.takeIf { v -> v.isNotBlank() } }
        return when (toolName.lowercase()) {
            "read", "view", "edit", "write", "patch", "multiedit" ->
                firstNonBlank("path", "filePath", "file_path")?.substringAfterLast('/')
            "shell", "bash" -> firstNonBlank("command", "cmd")?.take(64)
            "grep", "search", "glob", "find" -> firstNonBlank("pattern", "query", "glob")?.take(64)
            "webfetch", "fetch", "web_fetch" -> firstNonBlank("url")?.take(64)
            "websearch", "web_search" -> firstNonBlank("query")?.take(64)
            else -> fallback.take(64).ifBlank { null }
        }
    }

    private fun latestContextTokens(): Int? {
        val last = messages.values.lastOrNull {
            it.role == "assistant" && (it.inputTokens > 0L || it.cacheRead > 0L || it.cacheWrite > 0L)
        } ?: return null
        return (last.inputTokens + last.cacheRead + last.cacheWrite).toInt().takeIf { it > 0 }
    }

    // ------------------------------------------------------------------ unified snapshots

    fun buildRunSnapshot(conversationId: String): AgentRunSnapshot {
        val now = System.currentTimeMillis()
        val allMsgs = messages.values.toList()
        val lastUserIdx = allMsgs.indexOfLast { it.role == "user" }
        val trailingSteps = if (lastUserIdx >= 0) {
            allMsgs.drop(lastUserIdx + 1).filter { it.role == "assistant" }
        } else {
            allMsgs.filter { it.role == "assistant" }
        }

        val counts = LinkedHashMap<ToolSemanticCategory, Int>()
        var activeSubagents = 0
        var totalSteps: Int? = null
        var completedSteps = 0
        var lastRunningTool: Part? = null
        var lastStreamingPart: Part? = null

        for (step in trailingSteps) {
            for (p in step.parts) {
                if (p.streaming) lastStreamingPart = p
                if (p.kind == Part.Kind.TOOL) {
                    val tt = toolTypeFor(p.toolName)
                    val desc = describeTool(p.toolName, p.toolInput)
                    val cat = tt.toSemanticCategory(p.toolName, desc)
                    counts[cat] = (counts[cat] ?: 0) + 1
                    if (p.toolStatus == "RUNNING") {
                        lastRunningTool = p
                        if (cat == ToolSemanticCategory.SUBAGENT) activeSubagents++
                    }
                    if (p.toolName.equals("todowrite", ignoreCase = true)) {
                        val todos = p.toolInput.a("todos").orEmpty().mapNotNull { it.obj() }
                        if (todos.isNotEmpty()) {
                            totalSteps = todos.size
                            completedSteps = todos.count { it.str("status") == "completed" }
                        }
                    }
                }
            }
        }

        val opCounts = counts.entries.map { OperationSummaryCount(it.key, it.value) }
        var targetObject: String? = null
        val phase = when {
            compacting -> AgentRunPhase.COMPACTING
            pendingPermissions.isNotEmpty() -> AgentRunPhase.WAITING_APPROVAL
            pendingForms.isNotEmpty() -> AgentRunPhase.WAITING_INPUT
            isTurnActive -> when {
                isRateLimited && (retryStatusActive || retries > 0 || !retryNotice.isNullOrBlank()) -> AgentRunPhase.RATE_LIMITED
                retryStatusActive || (retries > 0 && !retryNotice.isNullOrBlank()) -> AgentRunPhase.RETRYING
                lastRunningTool != null -> {
                    val tool = lastRunningTool!!
                    val desc = describeTool(tool.toolName, tool.toolInput)
                    targetObject = extractTargetObject(tool.toolName, tool.toolInput, desc)
                    AgentRunPhase.fromToolCategory(toolTypeFor(tool.toolName).toSemanticCategory(tool.toolName, desc))
                }
                lastStreamingPart?.kind == Part.Kind.REASONING -> AgentRunPhase.THINKING
                lastStreamingPart?.kind == Part.Kind.TEXT -> AgentRunPhase.GENERATING
                else -> AgentRunPhase.WAITING_MODEL
            }
            lastTurnOutcome == "failed" || trailingSteps.any { it.error != null } -> AgentRunPhase.FAILED
            lastTurnOutcome == "interrupted" -> AgentRunPhase.INTERRUPTED
            allMsgs.any { it.role == "assistant" } -> AgentRunPhase.COMPLETED
            else -> AgentRunPhase.IDLE
        }

        val noticeText = if (compacting) "正在压缩对话…" else retryNotice
        return AgentRunSnapshot(
            conversationId = conversationId,
            agent = AgentKind.OPENCODE,
            phase = phase,
            label = phase.defaultLabel(),
            targetObject = targetObject,
            startedAtMs = trailingSteps.firstOrNull()?.created,
            updatedAtMs = now,
            completedSteps = completedSteps,
            totalSteps = totalSteps,
            activeSubagentCount = activeSubagents,
            operationCounts = opCounts,
            retryAttempt = retries,
            notice = noticeText
        )
    }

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
    ): ContextWindowState {
        val lastWithTokens = messages.values.lastOrNull {
            it.role == "assistant" && (it.inputTokens > 0L || it.cacheRead > 0L || it.cacheWrite > 0L)
        }
        val current = if (lastWithTokens != null) {
            val ctxTokens = (lastWithTokens.inputTokens + lastWithTokens.cacheRead + lastWithTokens.cacheWrite).toInt()
            val ts = lastWithTokens.completed ?: lastWithTokens.created
            if (lastWithTokens.completed != null) MetricValue.exact(ctxTokens, ts) else MetricValue.lastKnown(ctxTokens, ts)
        } else {
            MetricValue.unknown()
        }
        val maxMetric = maxContextTokens?.takeIf { it > 0 }?.let { MetricValue.exact(it) } ?: MetricValue.unknown()
        val thresholdMetric = if (autoCompactionThresholdTokens.isKnown) {
            autoCompactionThresholdTokens
        } else {
            MetricValue.unknown()
        }
        val summaryCount = messages.values.count { it.role == "summary" }
        val compCount = maxOf(compactionRecords.size, summaryCount)
        val activeModel = messages.values.lastOrNull { it.role == "assistant" && it.model != null }?.model
        val updated = maxOf(
            lastWithTokens?.completed ?: lastWithTokens?.created ?: 0L,
            compactionRecords.lastOrNull()?.timestampMs ?: 0L
        )
        return ContextWindowState(
            currentTokens = current,
            maxContextTokens = maxMetric,
            autoCompactionThresholdTokens = thresholdMetric,
            isCompacting = compacting,
            compactionCount = compCount,
            lastCompaction = compactionRecords.lastOrNull(),
            modelId = activeModel,
            updatedAtMs = updated
        )
    }

    // Token totals change on native usage/history events, not text deltas.
    private var cachedUsageSummary: SessionUsageSummary? = null

    fun buildSessionUsageSummary(conversationId: String): SessionUsageSummary {
        cachedUsageSummary?.takeIf { it.conversationId == conversationId }?.let { return it }
        var inputSum = 0L
        var outputSum = 0L
        var reasoningSum = 0L
        var cacheReadSum = 0L
        var cacheWriteSum = 0L
        var totalRequests = 0
        var totalDuration = 0L
        var costSum = 0.0
        var hasCost = false
        var latestUpdated = 0L
        val byModel = LinkedHashMap<String, ModelUsageRecord>()

        for (m in messages.values) {
            if (m.role != "assistant") continue
            val stepHasTokens = m.inputTokens > 0L || m.outputTokens > 0L || m.reasoningTokens > 0L || m.cacheRead > 0L || m.cacheWrite > 0L
            if (!stepHasTokens && m.cost <= 0.0) continue
            inputSum += m.inputTokens
            outputSum += m.outputTokens
            reasoningSum += m.reasoningTokens
            cacheReadSum += m.cacheRead
            cacheWriteSum += m.cacheWrite
            if (stepHasTokens) totalRequests++
            m.completed?.let { end ->
                if (end > m.created) totalDuration += (end - m.created)
                if (end > latestUpdated) latestUpdated = end
            } ?: run { if (m.created > latestUpdated) latestUpdated = m.created }
            if (m.cost > 0.0) { costSum += m.cost; hasCost = true }
            val mid = m.model ?: "unknown"
            val prev = byModel[mid] ?: ModelUsageRecord(modelId = mid)
            byModel[mid] = prev.copy(
                requestCount = prev.requestCount + if (stepHasTokens) 1 else 0,
                inputTokens = prev.inputTokens + m.inputTokens.toInt(),
                outputTokens = prev.outputTokens + m.outputTokens.toInt(),
                reasoningTokens = prev.reasoningTokens + m.reasoningTokens.toInt(),
                cacheReadTokens = prev.cacheReadTokens + m.cacheRead.toInt(),
                cacheWriteTokens = prev.cacheWriteTokens + m.cacheWrite.toInt(),
                costUsd = if (prev.costUsd != null || m.cost > 0.0) (prev.costUsd ?: 0.0) + m.cost else null
            )
        }

        val hasData = (inputSum + outputSum + reasoningSum + cacheReadSum + cacheWriteSum) > 0L || totalRequests > 0 || hasCost
        return SessionUsageSummary(
            conversationId = conversationId,
            totalInputTokens = inputSum,
            totalOutputTokens = outputSum,
            totalReasoningTokens = reasoningSum,
            totalCacheReadTokens = cacheReadSum,
            totalCacheWriteTokens = cacheWriteSum,
            totalRequests = totalRequests,
            totalDurationMs = totalDuration,
            totalCostUsd = if (hasCost) costSum else null,
            source = if (hasData) MetricSource.EXACT else MetricSource.UNKNOWN,
            modelRecords = byModel.values.toList(),
            compactionRecords = compactionRecords.toList(),
            updatedAtMs = latestUpdated
        ).also { cachedUsageSummary = it }
    }

    private fun toolCall(p: Part): ToolCall {
        val status = when {
            p.awaitingPermission && p.toolStatus == "RUNNING" -> "PENDING_APPROVAL"
            else -> p.toolStatus
        }
        if (p.toolName == "question") questionToolCall(p, status)?.let { return it }
        val output = buildString {
            append(p.toolOutput)
            p.toolError?.takeIf { it.isNotBlank() && !p.toolOutput.contains(it) }?.let { if (isNotEmpty()) append("\n"); append(it) }
            if (isEmpty() && p.toolName.equals("todowrite", true)) append(todoChecklist(p.toolInput))
        }
        return ToolCall(
            id = safeId(p.key.removePrefix("tool:")),
            name = p.toolName.ifBlank { "tool" },
            toolType = toolTypeFor(p.toolName),
            command = describeTool(p.toolName, p.toolInput),
            status = status,
            output = output,
            exitCode = p.exitCode,
            durationMs = p.startedAt?.let { s -> p.endedAt?.let { e -> (e - s).coerceAtLeast(0) } },
            interactionType = "opencode",
            inputRaw = p.toolInput.toString(),
            filePaths = if (toolTypeFor(p.toolName) in setOf(ToolType.VIEW_FILE, ToolType.EDIT_FILE)) {
                listOfNotNull(listOf("filePath", "file_path", "path").firstNotNullOfOrNull { p.toolInput.str(it)?.takeIf { value -> value.isNotBlank() } })
            } else emptyList()
        )
    }

    /** The choice card of a pending form. */
    private fun formCall(f: Form): ToolCall? {
        val q = if (f.isQuestion) questionnaireOf(f) ?: return null else null
        return ToolCall(id = formToolId(f.id), name = "question", toolType = ToolType.ASK_CHOICE, command = f.title.ifBlank { "Question" },
            status = "AWAITING_CHOICE", interactionType = "opencode", questionnaire = q)
    }

    /** The question tool's card once asked: its questions, and the answers when there are some. */
    private fun questionToolCall(p: Part, status: String): ToolCall? {
        val qs = p.toolInput.a("questions").orEmpty().mapNotNull { it.obj() }
        if (qs.isEmpty()) return null
        val questions = qs.mapIndexed { i, q ->
            ChoiceQuestion(
                id = "q$i",
                prompt = q.str("question")?.takeIf { it.isNotBlank() } ?: q.str("header").orEmpty(),
                description = q.str("header")?.takeIf { it.isNotBlank() && it != q.str("question") },
                isMultiSelect = q.bool("multiple") == true,
                options = q.a("options").orEmpty().mapNotNull { o ->
                    val oo = o.obj() ?: return@mapNotNull null
                    val label = oo.str("label") ?: return@mapNotNull null
                    ChoiceOption(id = label, label = label, description = oo.str("description"))
                },
                allowCustomAnswer = q.bool("custom") != false
            )
        }
        // the answers as OpenCode writes them ("Q"="A"): the card pairs each question with its own answer, also when a
        // question has a ":" in it
        val answers = p.toolAnswers
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val output = if (answers != null) questions.mapIndexed { i, qq ->
            q(qq.prompt) + "=" + q(answers.getOrNull(i)?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Skipped")
        }.joinToString(", ") else listOfNotNull(p.toolOutput.takeIf { it.isNotBlank() }, p.toolError).joinToString("\n")
        return ToolCall(
            id = safeId(p.key.removePrefix("tool:")),
            name = "question",
            toolType = ToolType.ASK_CHOICE,
            command = questions.first().prompt,
            status = status,
            output = output,
            durationMs = p.startedAt?.let { s -> p.endedAt?.let { e -> (e - s).coerceAtLeast(0) } },
            interactionType = "opencode",
            questionnaire = ChoiceQuestionnaire(title = "问题", questions = questions, allowCustomNote = false)
        )
    }

    /** metadata.answers of the question tool: one list of chosen labels / typed answers per question. */
    private fun answersOf(md: JsonObject?): List<List<String>>? = md?.a("answers")?.map { a ->
        (a as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: listOfNotNull((a as? JsonPrimitive)?.contentOrNull)
    }

    private fun optionsOf(field: JsonObject): List<ChoiceOption> = field.a("options").orEmpty().mapNotNull { o ->
        val oo = o.obj() ?: return@mapNotNull null
        val value = oo.str("value") ?: return@mapNotNull null
        ChoiceOption(id = value, label = oo.str("label") ?: value, description = oo.str("description"))
    }

    private fun questionnaireOf(f: Form): ChoiceQuestionnaire? {
        val keys = mutableListOf<String>()
        val questions = f.fields.mapNotNull { field ->
            if (field.bool("hidden") == true) return@mapNotNull null
            val key = field.str("key") ?: return@mapNotNull null
            val title = field.str("title")?.takeIf { it.isNotBlank() }
            val about = field.str("description")?.takeIf { it.isNotBlank() }
            // a question form: the field's description is the question, its title the short header (like Claude's and Codex's)
            val prompt = (if (f.isQuestion) about ?: title else title ?: about) ?: key
            val description = (if (f.isQuestion) title else about)?.takeIf { it != prompt }
            val q = when (field.str("type")) {
                "multiselect" -> {
                    val max = field.long("maxItems")
                    ChoiceQuestion(
                        id = key, prompt = prompt, description = description,
                        isMultiSelect = max == null || max > 1,
                        options = optionsOf(field),
                        allowCustomAnswer = field.bool("custom") == true
                    )
                }
                "boolean" -> ChoiceQuestion(
                    id = key, prompt = prompt, description = description,
                    options = listOf(ChoiceOption(id = "true", label = "是"), ChoiceOption(id = "false", label = "否")),
                    allowCustomAnswer = false
                )
                "string" -> {
                    // a single-choice question is a string field with options
                    val options = optionsOf(field)
                    ChoiceQuestion(
                        id = key, prompt = prompt, description = description ?: field.str("placeholder").takeIf { options.isEmpty() },
                        options = options, allowCustomAnswer = options.isEmpty() || field.bool("custom") == true
                    )
                }
                "number", "integer" -> ChoiceQuestion(
                    id = key, prompt = prompt, description = description ?: field.str("placeholder"),
                    options = emptyList(), allowCustomAnswer = true
                )
                else -> null
            } ?: return@mapNotNull null
            f.keyByPrompt[prompt] = key
            keys += key
            // Both question and general forms may omit fields that are not required.
            q.copy(allowEmpty = field.bool("required") != true)
        }
        f.questionKeys = keys
        if (questions.isEmpty()) return null
        return ChoiceQuestionnaire(title = f.title.ifBlank { "OpenCode has a question" }, questions = questions, allowCustomNote = false)
    }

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

        private fun isRateLimitText(text: String?): Boolean {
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
            if (bufferSpec == null && reserved == null) return null
            return OpenCodeCompactionConfig(bufferSpec = bufferSpec, reservedTokens = reserved)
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
