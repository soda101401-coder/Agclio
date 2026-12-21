package ai.antigem.data.agent.claude

import ai.antigem.data.agent.claude.ClaudeTranscript.AssistantTurn
import ai.antigem.data.agent.claude.ClaudeTranscript.CacheInfo
import ai.antigem.data.agent.claude.ClaudeTranscript.Companion.contentText
import ai.antigem.data.agent.claude.ClaudeTranscript.Companion.todoChecklist
import ai.antigem.data.agent.claude.ClaudeTranscript.Part
import ai.antigem.data.agent.claude.ClaudeTranscript.PendingPermission
import ai.antigem.data.agent.claude.ClaudeTranscript.SummaryTurn
import ai.antigem.data.agent.claude.ClaudeTranscript.ToolState
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ExecutionState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal fun ClaudeTranscript.applyLiveImpl(data: JsonObject): String {
    val type = data["type"]?.jsonPrimitive?.contentOrNull ?: return ""
    when (type) {
        "stream_event" -> onStreamEvent(decode(data) ?: return type)
        "assistant" -> {
            // the CLI marks a refused sign-in on the message itself ("Not logged in · Please run /login", "Failed to
            // authenticate: OAuth session expired and could not be refreshed"); a provider's rejected key is not a
            // Claude sign-in problem
            if ((data["error"] as? JsonPrimitive)?.contentOrNull == "authentication_failed" && !isCustomProvider()) needsLogin = true
            onAssistant(decode(data) ?: return type)
        }
        "user" -> onUser(decode(data) ?: return type, live = true)
        "result" -> onResult(decode(data) ?: return type)
        "system" -> onSystem(decode(data) ?: return type)
        "control_request" -> onControlRequest(decode(data) ?: return type)
        "control_cancel_request" -> decode<ClaudeControlCancelEvent>(data)?.let { cancel ->
            val entry = pending.entries.firstOrNull { it.value.requestId == cancel.request_id }
            if (entry != null) markPermissionAnswered(entry.key, "RUNNING")
        }
        "rate_limit_event" -> onRateLimit(data)
    }
    return type
}

internal fun ClaudeTranscript.applyHistoryImpl(entry: JsonObject) {
    when (entry["type"]?.jsonPrimitive?.contentOrNull) {
        "assistant" -> onAssistant(decode(entry) ?: return)
        "user" -> onUser(decode(entry) ?: return, live = false)
        "system" -> {
            val sys = decode<ClaudeSystemEvent>(entry) ?: return
            when (sys.subtype) {
                "local_command" -> sys.content?.let { addLocalCommandOutput(it) }
                "compact_boundary" -> {
                    recordCompactionBoundary(sys)
                    cacheInfo = cacheInfo?.copy(compacted = true)
                }
                "task_started", "task_progress", "task_updated", "task_notification" -> onSystem(sys)
            }
        }
    }
    entry["uuid"]?.jsonPrimitive?.contentOrNull?.let { lastEventUuid = it }
}

internal fun ClaudeTranscript.finishHistoryImpl() {
    turns.filterIsInstance<AssistantTurn>().forEach {
        if (it.isStreaming) {
            it.isStreaming = false
            touch(it)
        }
    }
    tools.values.filter { it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE" }
        .forEach {
            it.status = "TERMINATED"
            touch(it.turn)
        }
    activeTurn = null
}

private fun ClaudeTranscript.onStreamEvent(e: ClaudeStreamEvent) {
    if (e.parent_tool_use_id != null) return
    val ev = e.event
    when (ev.type) {
        "message_start" -> {
            currentStreamMessageId = ev.message?.id
            ev.message?.usage?.let { recordCache(it, System.currentTimeMillis()) }
            val turn = activeTurn ?: beginAssistantTurn()
            turn.isStreaming = true
            touch(turn)
        }
        "content_block_start" -> {
            val turn = activeTurn ?: beginAssistantTurn()
            val key = blockKey(currentStreamMessageId, ev.index ?: return)
            if (turn.partByKey.containsKey(key)) return
            val block = ev.content_block ?: return
            val part = when (block.type) {
                "thinking" -> Part.Thinking(streaming = true)
                "text" -> Part.Text(StringBuilder(block.text.orEmpty()))
                "tool_use" -> {
                    val id = block.id ?: return
                    ensureTool(id, block.name ?: "tool", block.input, turn)
                    Part.Tool(id)
                }
                else -> return
            }
            turn.partByKey[key] = part
            if (part !is Part.Tool || turn.parts.none { it is Part.Tool && it.toolUseId == part.toolUseId }) {
                turn.parts.add(part)
            }
            touch(turn)
        }
        "content_block_delta" -> {
            val turn = activeTurn ?: return
            val part = turn.partByKey[blockKey(currentStreamMessageId, ev.index ?: return)] ?: return
            val delta = ev.delta ?: return
            when {
                part is Part.Text && delta.type == "text_delta" -> part.text.append(delta.text.orEmpty())
                part is Part.Thinking && delta.type == "thinking_delta" -> part.text.append(delta.thinking.orEmpty())
                else -> return
            }
            touch(turn)
        }
        "content_block_stop" -> {
            val turn = activeTurn ?: return
            val part = turn.partByKey[blockKey(currentStreamMessageId, ev.index ?: return)]
            if (part is Part.Thinking && part.streaming) {
                part.streaming = false
                touch(turn)
            }
        }
    }
}

private fun ClaudeTranscript.onAssistant(e: ClaudeAssistantEvent) {
    if (e.parent_tool_use_id != null || (e.isSidechain && !acceptSidechain)) return
    // events re-emitted after /compact carry the uuids we already showed
    if (e.uuid != null && !seenUuids.add(e.uuid)) return
    e.uuid?.let { lastEventUuid = it }
    val synthetic = e.message.model == "<synthetic>"
    // a synthetic message outside a turn (e.g. output of a live model switch) is complete on arrival
    val turn = activeTurn ?: beginAssistantTurn().also {
        if (synthetic) {
            it.isStreaming = false
            activeTurn = null
        }
    }
    if (!synthetic) e.message.model?.let {
        sessionModel = it
        turn.model = it
        cachedUsageSummary = null
    }
    val msgId = e.message.id ?: e.uuid ?: "msg"
    e.message.usage?.let { u ->
        if (!synthetic) {
            turn.lastMessageUsage = u
            cachedUsageSummary = null
            // history: no message_start events, so the cache timer comes from the stored timestamps
            parseTime(e.timestamp)?.let { recordCache(u, it) }
        }
    }
    for (block in e.message.content) {
        val index = turn.blockCounts.getOrDefault(msgId, 0)
        turn.blockCounts[msgId] = index + 1
        val key = blockKey(msgId, index)
        val existing = turn.partByKey[key]
        when (block.type) {
            "thinking" -> {
                val text = block.thinking.orEmpty()
                val part = existing as? Part.Thinking ?: Part.Thinking().also { turn.partByKey[key] = it; turn.parts.add(it) }
                if (text.isNotEmpty()) {
                    part.text.setLength(0)
                    part.text.append(text)
                }
                part.streaming = false
            }
            "text" -> {
                val part = existing as? Part.Text ?: Part.Text().also { turn.partByKey[key] = it; turn.parts.add(it) }
                part.text.setLength(0)
                part.text.append(block.text.orEmpty())
            }
            "tool_use" -> {
                val id = block.id ?: continue
                ensureTool(id, block.name ?: "tool", block.input, turn)
                if (existing == null && turn.parts.none { it is Part.Tool && it.toolUseId == id }) {
                    val part = Part.Tool(id)
                    turn.partByKey[key] = part
                    turn.parts.add(part)
                }
            }
        }
    }
    touch(turn)
}

private fun ClaudeTranscript.onUser(e: ClaudeUserEvent, live: Boolean) {
    if (e.parent_tool_use_id != null || (e.isSidechain && !acceptSidechain)) return
    if (e.uuid != null && e.uuid in seenUuids) return
    e.uuid?.let { seenUuids.add(it) }
    val content = e.message.content ?: return
    // transcripts flag the compaction summary; the live stream sends it as a synthetic message after the boundary
    if (e.isCompactSummary || (e.isSynthetic && pendingCompaction != null)) {
        val summary = pendingCompaction
        pendingCompaction = null
        val text = contentText(content).trim()
        if (text.isNotBlank()) {
            if (summary != null && summary in turns) {
                summary.text = text
                touch(summary)
            } else {
                turns.add(SummaryTurn("summary_${e.uuid ?: turns.size}", text))
            }
        }
        e.uuid?.let { lastEventUuid = it }
        return
    }
    val blocks: List<ClaudeContentBlock> = when (content) {
        is JsonPrimitive -> listOf(ClaudeContentBlock(type = "text", text = content.contentOrNull.orEmpty()))
        is JsonArray -> content.mapNotNull { runCatching { ClaudeJson.decodeFromJsonElement<ClaudeContentBlock>(it) }.getOrNull() }
        else -> return
    }

    val toolResults = blocks.filter { it.type == "tool_result" }
    if (toolResults.isNotEmpty()) {
        val structured = e.tool_use_result ?: e.toolUseResult
        for (r in toolResults) applyToolResult(r, if (toolResults.size == 1) structured else null)
        e.uuid?.let { lastEventUuid = it }
        return
    }
    if (e.isMeta) return

    val texts = blocks.filter { it.type == "text" }.mapNotNull { it.text }
    val joined = texts.joinToString("\n").trim()
    if (joined.startsWith("[Request interrupted by user")) {
        addNotice("已被你中断")
        endTurn()
        e.uuid?.let { lastEventUuid = it }
        return
    }
    if (joined.contains("<local-command-stdout>") || joined.contains("<local-command-stderr>")) {
        addLocalCommandOutput(joined)
        e.uuid?.let { lastEventUuid = it }
        return
    }
    if (joined.startsWith("<local-command-caveat>")) return

    val uuid = e.uuid ?: "u_${turns.size}"
    // files sent by path are listed in an <attached-files> block: show them as attachments, not text
    val (restoredText, nativeAttachments) = ai.antigem.data.files.AttachedFiles.restoreMessage(
        attachmentContext, conversationId, "claude", uuid, joined,
        blocks.mapIndexedNotNull { i, b -> b.toAttachment(uuid, i) }, inlineTextInPrompt = true
    )
    val (promptText, savedFiles) = ai.antigem.data.files.AttachedFiles.extract(restoredText, uuid)
    val attachments = nativeAttachments + savedFiles
    val displayText = commandDisplay(promptText) ?: stripContextTags(promptText)
    if (displayText.isBlank() && attachments.isEmpty()) return
    pendingCompaction = null
    val createdAt = parseTime(e.timestamp) ?: System.currentTimeMillis()
    // a message sent while Claude was replying arrives inside that turn (at a tool boundary): the reply so far
    // stops streaming and continues in a new turn below the message
    if (live) activeTurn?.let {
        it.isStreaming = false
        touch(it)
    }
    addUserTurn(uuid, displayText, attachments, createdAt, e.parentUuid ?: lastEventUuid)
    lastEventUuid = uuid
    if (live) beginAssistantTurn() else activeTurn = null
}

private fun ClaudeTranscript.onResult(r: ClaudeResultEvent) {
    cachedUsageSummary = null
    val turn = activeTurn
    val turnCost = (r.total_cost_usd - lastResultCost).takeIf { it > 0.0 }
    if (r.total_cost_usd > 0.0) {
        lastResultCost = r.total_cost_usd
        sessionCostUsd = r.total_cost_usd
    }
    if (turn != null) {
        turn.isStreaming = false
        turn.responseDurationMs = r.duration_ms.takeIf { it > 0L }
        r.usage?.toTokenUsage(r.duration_ms, turnCost)?.let { turn.resultUsage = it }
        nativeResultTurnId = turn.id
        val interrupted = r.terminal_reason?.startsWith("aborted") == true
        terminalPhase = when {
            interrupted -> AgentRunPhase.INTERRUPTED
            r.is_error -> AgentRunPhase.FAILED
            else -> AgentRunPhase.COMPLETED
        }
        if (r.is_error && !interrupted) {
            val msg = r.errors.joinToString("\n").ifBlank { r.result.orEmpty() }.ifBlank { r.subtype }
            val custom = isCustomProvider()
            // a provider's rejected key is not a Claude sign-in problem
            // "authenticat": "authentication_error" and "Failed to authenticate: OAuth session expired…"
            if (!custom && (msg.contains("/login", ignoreCase = true) || msg.contains("not logged in", ignoreCase = true) ||
                    msg.contains("authenticat", ignoreCase = true) || msg.contains("OAuth", ignoreCase = true))
            ) needsLogin = true
            // the CLI also writes the same text as a message of its own: show it once
            (turn.parts.lastOrNull() as? Part.Text)?.takeIf { it.text.toString().trim() == msg.trim() }?.let { turn.parts.remove(it) }
            turn.parts.add(Part.Error(if (custom) providerErrorTitle(msg) else errorTitle(r.subtype, msg), msg))
        }
        touch(turn)
    }
    pending.clear()
    // tools that never got a result in this turn are no longer running
    tools.values.filter { it.turn === turn && (it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE") }
        .forEach { it.status = "TERMINATED" }
    activeTurn = null
}

private fun ClaudeTranscript.recordCompactionBoundary(event: ClaudeSystemEvent) {
    val id = "compaction_${event.uuid ?: turns.size}"
    if (turns.any { it is SummaryTurn && it.id == id }) return
    pendingCompaction = SummaryTurn(id, "").also { turns.add(it) }
}

private fun ClaudeTranscript.onSystem(s: ClaudeSystemEvent) {
    when (s.subtype) {
        "init" -> {
            val model = s.model ?: sessionModel
            if (model != sessionModel) cachedUsageSummary = null
            sessionModel = model
            permissionMode = s.permissionMode ?: permissionMode
        }
        "status" -> s.permissionMode?.let { permissionMode = it }
        "compact_boundary" -> {
            recordCompactionBoundary(s)
            cacheInfo = cacheInfo?.copy(compacted = true) ?: CacheInfo(System.currentTimeMillis(), 0, 0, compacted = true)
        }
        "permission_denied" -> {
            val text = s.message?.substringBefore(" IMPORTANT:")?.trim().orEmpty()
            if (text.isNotBlank()) addNotice(text)
        }
        "task_started", "task_progress", "task_updated", "task_notification" -> {
            if (s.ambient == true) return
            val toolId = s.tool_use_id ?: s.task_id?.let { taskToTool[it] } ?: return
            val tool = tools[toolId] ?: return
            if (s.subtype == "task_started") {
                s.task_id?.let { taskToTool[it] = toolId }
                tool.taskRunId = s.run_id
                tool.taskStatus = ExecutionState.RUNNING
                tool.progress = null
            } else if (s.run_id != null && tool.taskRunId != null && s.run_id != tool.taskRunId) {
                return
            }
            val description = s.description ?: (s.patch?.get("description") as? JsonPrimitive)?.contentOrNull
            description?.takeIf(String::isNotBlank)?.let { tool.taskDescription = it }
            s.subagent_type?.takeIf(String::isNotBlank)?.let { tool.taskType = it }
            s.summary?.takeIf(String::isNotBlank)?.let { tool.progress = it }
            val taskStatus = s.status ?: (s.patch?.get("status") as? JsonPrimitive)?.contentOrNull
            taskStatus?.let {
                tool.taskStatus = when (it) {
                    "stopped", "killed" -> ExecutionState.CANCELED
                    else -> ExecutionState.fromLegacyStatus(it)
                }
            }
            touch(tool.turn)
        }
    }
}

private fun ClaudeTranscript.onRateLimit(data: JsonObject) {
    val windows = (data["rate_limit_info"] as? JsonObject)?.get("unifiedWindows") as? JsonObject ?: return
    rateLimits = windows.mapNotNull { (k, v) ->
        val o = v as? JsonObject ?: return@mapNotNull null
        k to ClaudeUnifiedWindow(
            utilization = o["utilization"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            resetsAt = o["resetsAt"]?.jsonPrimitive?.longOrNull
        )
    }.toMap()
}

private fun ClaudeTranscript.onControlRequest(c: ClaudeControlRequestEvent) {
    val req = c.request
    if (req.subtype != "can_use_tool") return
    val toolUseId = req.tool_use_id ?: return
    val toolName = req.tool_name ?: "tool"
    val input = req.input ?: JsonObject(emptyMap())
    val turn = activeTurn ?: beginAssistantTurn()
    val tool = ensureTool(toolUseId, toolName, input, turn)
    if (tool.turn.parts.none { it is Part.Tool && it.toolUseId == toolUseId }) {
        tool.turn.parts.add(Part.Tool(toolUseId))
    }
    tool.input = input
    tool.status = if (toolName == "AskUserQuestion") "AWAITING_CHOICE" else "PENDING_APPROVAL"
    pending[toolUseId] = PendingPermission(
        requestId = c.request_id,
        toolUseId = toolUseId,
        toolName = toolName,
        input = input,
        suggestions = req.permission_suggestions,
        reason = req.decision_reason ?: req.description,
        blockedPath = req.blocked_path
    )
    touch(tool.turn)
}

// ------------------------------------------------------------------ event helpers

private fun ClaudeTranscript.recordCache(u: ClaudeUsage, atMs: Long) {
    val cached = u.cache_read_input_tokens + u.cache_creation_input_tokens
    if (cached <= 0) return
    val cc = u.cache_creation
    val ttl = when {
        cc != null && cc.ephemeral_1h_input_tokens > 0 -> 3_600_000L
        cc != null && cc.ephemeral_5m_input_tokens > 0 -> 300_000L
        else -> cacheInfo?.ttlMs?.takeIf { it > 0 } ?: 300_000L
    }
    cacheInfo = CacheInfo(
        anchorMs = atMs,
        ttlMs = ttl,
        recacheTokens = (u.input_tokens + u.cache_read_input_tokens + u.cache_creation_input_tokens).toLong()
    )
}

private fun ClaudeTranscript.ensureTool(id: String, name: String, input: JsonObject?, turn: AssistantTurn): ToolState {
    val existing = tools[id]
    if (existing != null) {
        if (input != null && input.isNotEmpty()) existing.input = input
        if (name.isNotBlank()) existing.name = name
        return existing
    }
    return ToolState(id, name, input, stepCounter++, turn).also { tools[id] = it }
}

private fun ClaudeTranscript.applyToolResult(r: ClaudeContentBlock, structured: JsonElement?) {
    val id = r.tool_use_id ?: return
    val tool = tools[id] ?: return
    val text = contentText(r.content)
    val isError = r.is_error == true
    tool.output = toolOutput(tool, text, structured)
    if (tool.taskStatus == null) tool.progress = null
    tool.status = when {
        !isError -> "SUCCESS"
        text.contains("rejected", ignoreCase = true) || text.contains("denied", ignoreCase = true) ||
            text.contains("doesn't want to proceed", ignoreCase = true) -> "REJECTED"
        else -> "FAILED"
    }
    tool.durationMs = System.currentTimeMillis() - tool.startedAt
    pending.remove(id)
    touch(tool.turn)
}

private fun ClaudeTranscript.addNotice(text: String) {
    val turn = activeTurn ?: (turns.lastOrNull() as? AssistantTurn) ?: beginAssistantTurn().also { it.isStreaming = false }
    turn.parts.add(Part.Text(StringBuilder("_${text}_")))
    touch(turn)
}

private fun ClaudeTranscript.addLocalCommandOutput(raw: String) {
    val out = raw.replace(Regex("</?local-command-(stdout|stderr)>"), "").trim()
    if (out.isBlank()) return
    // output outside a turn (e.g. a live model switch) is complete on arrival
    val turn = activeTurn ?: beginAssistantTurn().also {
        it.isStreaming = false
        activeTurn = null
    }
    turn.parts.add(Part.Text(StringBuilder(out)))
    touch(turn)
}

private fun blockKey(messageId: String?, index: Int) = "${messageId ?: "msg"}#$index"

private inline fun <reified T> decode(obj: JsonObject): T? =
    runCatching { ClaudeJson.decodeFromJsonElement<T>(obj) }.getOrNull()

private fun toolOutput(tool: ToolState, text: String, structured: JsonElement?): String {
    val obj = structured as? JsonObject
    when (tool.name) {
        "Edit", "MultiEdit", "Write" -> {
            val patch = obj?.get("structuredPatch") as? JsonArray
            if (patch != null && patch.isNotEmpty()) {
                return patch.joinToString("\n") { hunkEl ->
                    val h = hunkEl.jsonObject
                    fun n(k: String) = h[k]?.jsonPrimitive?.intOrNull ?: 0
                    val lines = (h["lines"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
                    "@@ -${n("oldStart")},${n("oldLines")} +${n("newStart")},${n("newLines")} @@\n" + lines.joinToString("\n")
                }
            }
            if (tool.name == "Write") {
                val content = obj?.get("content")?.jsonPrimitive?.contentOrNull
                    ?: tool.input?.get("content")?.jsonPrimitive?.contentOrNull
                if (!content.isNullOrEmpty()) return content.lines().joinToString("\n") { "+$it" }
            }
        }
        "Bash" -> {
            val stdout = obj?.get("stdout")?.jsonPrimitive?.contentOrNull
            val stderr = obj?.get("stderr")?.jsonPrimitive?.contentOrNull
            if (stdout != null || stderr != null) {
                return listOfNotNull(stdout?.takeIf { it.isNotEmpty() }, stderr?.takeIf { it.isNotEmpty() })
                    .joinToString("\n").ifEmpty { text }
            }
        }
        "TodoWrite" -> tool.input?.let { return todoChecklist(it) }
        "Agent", "Task" -> {
            // drop the CLI's hand-back preamble so the card shows the subagent's report
            if (text.startsWith("[Subagent hand-back]")) {
                val body = text.substringAfter("\n\n", text)
                return body.trim()
            }
        }
    }
    return text
}

/** A short title for an error of a custom provider ("API Error: 429 …", "Connection refused…"). */
private fun providerErrorTitle(msg: String): String {
    val status = Regex("""\b(?:API Error:?|HTTP|status)\s*(?:Request rejected\s*)?\(?(\d{3})\b""", RegexOption.IGNORE_CASE).find(msg)?.groupValues?.get(1)?.toIntOrNull()
    return when {
        status == 429 || msg.contains("rate limit", ignoreCase = true) -> "Provider rate limit"
        status == 401 || status == 403 -> "Provider rejected the key"
        status == 402 || msg.contains("insufficient", ignoreCase = true) || msg.contains("balance", ignoreCase = true) -> "Provider account problem"
        status == 404 || (status == 400 && msg.contains("model", ignoreCase = true)) -> "Model not available"
        status != null && status >= 500 || msg.contains("overloaded", ignoreCase = true) -> "Provider is having problems"
        msg.contains("Connection refused", ignoreCase = true) || msg.contains("ECONN", ignoreCase = true) ||
            msg.contains("timed out", ignoreCase = true) || msg.contains("ENOTFOUND", ignoreCase = true) -> "Cannot reach the provider"
        else -> "Provider error"
    }
}

private fun errorTitle(subtype: String, msg: String): String = when {
    msg.contains("login", ignoreCase = true) || msg.contains("auth", ignoreCase = true) -> "Sign-in Required"
    msg.contains("rate", ignoreCase = true) || msg.contains("limit", ignoreCase = true) -> "Usage Limit Reached"
    subtype == "error_max_turns" -> "Turn Limit Reached"
    else -> "Claude Error"
}

private fun commandDisplay(text: String): String? {
    val name = Regex("<command-name>(.*?)</command-name>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)?.trim()
        ?: return null
    val args = Regex("<command-args>(.*?)</command-args>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)?.trim().orEmpty()
    return if (args.isBlank()) name else "$name $args"
}

private val contextTagRe = Regex(
    "<(ide_selection|ide_opened_file|system-reminder)>.*?</(ide_selection|ide_opened_file|system-reminder)>",
    RegexOption.DOT_MATCHES_ALL
)

private fun stripContextTags(text: String) = text.replace(contextTagRe, "").trim()

private fun parseTime(ts: String?): Long? = ts?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }

private fun ClaudeContentBlock.toAttachment(uuid: String, index: Int): ChatAttachment? {
    val src = source ?: return null
    return when (type) {
        "image" -> ChatAttachment(
            id = "${uuid}_att_$index",
            name = "image_${index + 1}",
            path = "",
            isImage = true,
            mimeType = src.media_type,
            base64 = src.data
        )
        "document" -> ChatAttachment(
            id = "${uuid}_att_$index",
            name = title ?: "document_${index + 1}",
            path = "",
            mimeType = src.media_type,
            base64 = if (src.type == "base64") src.data else null
        )
        else -> null
    }
}
