package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.dsh.DshTranscript.*
import ai.antigem.data.agent.dsh.DshTranscript.Companion.ACTION_CARD_OPEN_REGEX
import ai.antigem.data.agent.dsh.DshTranscript.Companion.SUBAGENT_TOOL_NAMES
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

// ChatMessage projection, workflow/subagent blocks, attachments, tools, usage, todos, and action cards.

internal fun DshTranscript.toChatMessagesImpl(): List<ChatMessage> {
    val cached = resolveDurableProjectionCache()
    lastCompletedTurnAssistantId = cached.lastCompletedTurnAssistantId

    val hasDraft = draftText.isNotEmpty() || draftReasoning.isNotEmpty() || draftToolCalls.isNotEmpty()
    val workflowBlocks = cached.workflowBlocks
    val result = ArrayList<ChatMessage>(cached.messages.size + 1)
    result.addAll(cached.messages)

    if (hasDraft) {
        val liveTools = draftToolCalls.values.map { td ->
            val argsText = td.args.toString()
            ToolCall(
                id = td.callId,
                name = formatToolName(td.name),
                toolType = classifyToolType(td.name),
                command = argsText,
                status = "RUNNING",
                output = "",
                inputRaw = argsText
            )
        }
        val draftMessage = ChatMessage(
            id = "dsh-draft-${draftAttemptId ?: "live"}",
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = stripActionCardFences(draftText.toString(), "draft", 0).first,
            thoughtText = draftReasoning.toString().takeIf { it.isNotBlank() },
            toolCalls = liveTools,
            structuredBlocks = workflowBlocks,
            isStreaming = true
        )
        result += wrapAssistantStructuredBlocks(draftMessage)
    } else if (workflowBlocks.isNotEmpty()) {
        val lastAssistantIdx = findLatestAssistantIndex(result, cached.turnStartIndex)
        if (lastAssistantIdx >= 0) {
            val existing = result[lastAssistantIdx]
            result[lastAssistantIdx] = existing.copy(
                structuredBlocks = existing.structuredBlocks + workflowBlocks
            )
        } else {
            result += wrapAssistantStructuredBlocks(
                ChatMessage(
                    id = "dsh-wf-summary",
                    conversationId = conversationId,
                    role = MessageRole.ASSISTANT,
                    content = "",
                    structuredBlocks = workflowBlocks,
                    createdAt = System.currentTimeMillis(),
                    sequence = cursorSeq.coerceAtLeast(0)
                )
            )
        }
    }
    return result
}

private fun DshTranscript.resolveDurableProjectionCache(): DurableProjectionCache {
    val existing = durableProjectionCache
    if (existing != null &&
        existing.revision == durableProjectionRevision &&
        existing.running == running &&
        existing.unresolvedImageIds.none { !resolveCachedImagePath(it).isNullOrBlank() }
    ) {
        return existing
    }
    return buildDurableProjectionCache().also { durableProjectionCache = it }
}

private fun DshTranscript.buildDurableProjectionCache(): DurableProjectionCache {
    durableProjectionBuildCount += 1
    val result = ArrayList<ChatMessage>(durableEvents.size + 1)
    var completedTurnAssistantId: String? = null
    var turnStartIndex: Int? = null
    var turnStartTime: Long? = null
    val unresolvedImageIds = ArrayList<String>()
    val toolResults = HashMap<String, Pair<String, Boolean>>() // callId -> (output, ok)

    for (event in durableEvents.values) {
        if (event.str("type") == "tool/result") {
            val data = (event["data"] as? JsonObject) ?: event
            val callId = data.str("callId") ?: data.str("id") ?: continue
            val ok = data["failure"] == null
            val parts = data["parts"] as? JsonArray ?: data["content"] as? JsonArray
            val text = extractPartsByType(parts, "text")
                .ifBlank { (data["failure"] as? JsonObject)?.str("message").orEmpty() }
            toolResults[callId] = text to ok
        }
    }

    for ((seq, event) in durableEvents) {
        val type = event.str("type") ?: continue
        val data = (event["data"] as? JsonObject) ?: event
        val nativeTime = event.long("timestamp") ?: event.long("time")
        val ts = nativeTime ?: System.currentTimeMillis()
        when (type) {
            "turn/start" -> {
                completedTurnAssistantId = null
                turnStartIndex = result.size
                turnStartTime = nativeTime
            }
            "user/message" -> {
                val sourceKind = (data["source"] as? JsonObject)?.str("kind")
                if (sourceKind != null && sourceKind != "user") continue
                val parts = (data["content"] as? JsonArray) ?: ((data["message"] as? JsonObject)?.get("content") as? JsonArray)
                val rawText = extractPartsByType(parts, "text")
                val (text, refAttachments) = ai.antigem.data.files.AttachedFiles.extract(rawText, "dsh-u-$seq")
                val attachments = extractAttachments(parts, seq) + refAttachments
                if (text.isBlank() && attachments.isEmpty()) continue
                for (att in attachments) {
                    if (att.isImage && att.localUri.isNullOrBlank()) {
                        unresolvedImageIds += att.id
                    }
                }
                result += ChatMessage(
                    id = "dsh-u-$seq",
                    conversationId = conversationId,
                    role = MessageRole.USER,
                    isSupplement = steering.matches(seq, data),
                    content = text,
                    attachments = attachments,
                    createdAt = ts,
                    sequence = seq
                )
            }
            "assistant/message" -> {
                val msgObj = (data["message"] as? JsonObject) ?: data
                val contentArr = msgObj["content"] as? JsonArray
                val rawText = extractPartsByType(contentArr, "text")
                val msgId = msgObj.str("id")?.takeIf { it.isNotBlank() } ?: "dsh-a-$seq"
                val (text, inlineCard) = stripActionCardFences(rawText, msgId, data.int("turn") ?: 0)
                if (inlineCard != null && inlineCard.cardId !in actionCardProposals) {
                    actionCardProposals[inlineCard.cardId] = inlineCard
                }
                val reasoning = extractPartsByType(contentArr, "reasoning").takeIf { it.isNotBlank() }
                val calls = extractToolCalls(contentArr, toolResults)
                val subagentBlocks = extractSubagentBlocks(contentArr, toolResults, seq, ts)
                val rawUsage = data["usage"] as? JsonObject
                val usage = parseUsage(rawUsage)?.let { parsed ->
                    // Only native DSH counters are disjoint. Never price a restored message at refresh time.
                    if (nativeTime != null && rawUsage?.int("inputTokens") != null &&
                        rawUsage.int("outputTokens") != null
                    ) parsed.copy(updatedAtMs = nativeTime) else parsed
                }
                result += ChatMessage(
                    id = "dsh-a-$seq",
                    conversationId = conversationId,
                    role = MessageRole.ASSISTANT,
                    content = text,
                    thoughtText = reasoning,
                    toolCalls = calls,
                    structuredBlocks = subagentBlocks,
                    isStreaming = false,
                    tokenUsage = usage,
                    createdAt = ts,
                    modelId = data.str("model") ?: msgObj.str("model"),
                    sequence = seq
                )
            }
            "turn/end" -> {
                val startIndex = turnStartIndex
                val startTime = turnStartTime
                if (startIndex != null) {
                    val finalIndex = result.indexOfLast {
                        it.role == MessageRole.ASSISTANT && (it.content.isNotBlank() || it.structuredBlocks.isNotEmpty())
                    }
                    if (finalIndex >= startIndex) {
                        completedTurnAssistantId = result[finalIndex].id
                        if (startTime != null && nativeTime != null && nativeTime > startTime) {
                            result[finalIndex] = result[finalIndex].copy(responseDurationMs = nativeTime - startTime)
                        }
                    }
                }
                turnStartIndex = null
                turnStartTime = null
                val reason = data["reason"] as? JsonObject
                val kind = reason?.str("kind")
                val status = (data.str("status") ?: event.str("status"))?.lowercase()
                val fallbackErrObj = (reason?.get("error") as? JsonObject)
                    ?: (data["error"] as? JsonObject)
                    ?: (data["failure"] as? JsonObject)
                    ?: (event["error"] as? JsonObject)
                    ?: (event["failure"] as? JsonObject)
                val isError = kind == "error" ||
                    fallbackErrObj != null ||
                    data["error"] != null ||
                    data["failure"] != null ||
                    event["error"] != null ||
                    event["failure"] != null ||
                    status == "error" ||
                    status == "failed"
                if (isError) {
                    val code = fallbackErrObj?.str("code")?.takeIf { it.isNotBlank() }
                    val msg = fallbackErrObj?.str("message")?.takeIf { it.isNotBlank() }
                        ?: reason?.str("message")?.takeIf { it.isNotBlank() }
                        ?: data.str("error")?.takeIf { it.isNotBlank() }
                        ?: data.str("failure")?.takeIf { it.isNotBlank() }
                        ?: event.str("error")?.takeIf { it.isNotBlank() }
                        ?: event.str("failure")?.takeIf { it.isNotBlank() }
                        ?: "本轮请求执行失败"
                    val detail = dshSaveFailure("dsh-err-$seq", msg, code)
                        ?: StructuredBlock.ErrorDetail("dsh-err-$seq", title = code?.let { "执行失败（$it）" } ?: "执行失败", userMessage = msg)
                    result += ChatMessage(
                        id = "dsh-err-$seq",
                        conversationId = conversationId,
                        role = MessageRole.SYSTEM,
                        content = "**${detail.title}：** ${detail.userMessage}",
                        structuredBlocks = listOf(detail),
                        createdAt = ts,
                        sequence = seq
                    )
                } else if (kind == "max-tokens") {
                    result += ChatMessage(
                        id = "dsh-max-$seq",
                        conversationId = conversationId,
                        role = MessageRole.SYSTEM,
                        content = "本轮输出已达到最大 Token 上限。",
                        structuredBlocks = listOf(StructuredBlock.ErrorDetail("dsh-max-$seq",
                            title = "输出已中断", userMessage = "本轮输出已达到最大 Token 上限。")),
                        createdAt = ts,
                        sequence = seq
                    )
                }
            }
            "tool-workflow/run-start", "tool-workflow/agent-start",
            "tool-workflow/agent-end", "tool-workflow/run-end" -> {
                // Folded below into workflow blocks on assistant messages.
            }
            "deliverables/presented" -> {
                val files = (data["files"] as? JsonArray).orEmpty().mapIndexedNotNull { idx, el ->
                    val fObj = el as? JsonObject ?: return@mapIndexedNotNull null
                    val rawPath = fObj.str("path")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                    // Leave absolute file URIs and home references for the chat's scoped resolver.
                    val resolvedPath = when {
                        sessionCwd.isNullOrBlank() || rawPath.startsWith("/") -> rawPath
                        rawPath.startsWith("file:///", ignoreCase = true) || rawPath == "~" || rawPath.startsWith("~/") -> rawPath
                        else -> "${sessionCwd.trimEnd('/')}/$rawPath"
                    }
                    val fileName = resolvedPath.substringAfterLast('/').ifBlank { rawPath }
                    val desc = fObj.str("description")?.trim().orEmpty()
                    StructuredBlock.ArtifactDelivery(
                        id = "dsh-deliv-$seq-$idx",
                        sequence = seq,
                        timestampMs = ts,
                        status = ExecutionState.SUCCESS,
                        nativeEventId = data.str("callId") ?: "dsh-deliv-$seq",
                        name = fileName,
                        uri = resolvedPath,
                        summary = desc,
                        userFacing = true
                    )
                }
                if (files.isNotEmpty()) {
                    val lastAssistantIdx = findLatestAssistantIndex(result, turnStartIndex)
                    if (lastAssistantIdx >= 0) {
                        val existing = result[lastAssistantIdx]
                        result[lastAssistantIdx] = existing.copy(
                            structuredBlocks = existing.structuredBlocks + files
                        )
                    } else {
                        result += ChatMessage(
                            id = "dsh-deliv-msg-$seq",
                            conversationId = conversationId,
                            role = MessageRole.ASSISTANT,
                            content = "",
                            structuredBlocks = files,
                            createdAt = ts,
                            sequence = seq
                        )
                    }
                }
            }
            "todo/write" -> {
                val steps = parseTodoItems(data["todos"] as? JsonArray)
                val planBlock = buildPlanProgressBlock(
                    id = "dsh-todo-$seq",
                    seq = seq,
                    ts = ts,
                    steps = steps
                )
                val lastAssistantIdx = findLatestAssistantIndex(result, turnStartIndex)
                if (lastAssistantIdx >= 0) {
                    val existing = result[lastAssistantIdx]
                    result[lastAssistantIdx] = existing.copy(
                        structuredBlocks = existing.structuredBlocks + planBlock
                    )
                } else if (steps.isNotEmpty()) {
                    result += ChatMessage(
                        id = "dsh-todo-msg-$seq",
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = "",
                        structuredBlocks = listOf(planBlock),
                        createdAt = ts,
                        sequence = seq
                    )
                }
            }
            "turn/error", "session/error" -> {
                val errObj = (data["error"] as? JsonObject) ?: data
                val msg = errObj.str("message") ?: data.str("reason") ?: "会话发生错误"
                val detail = dshSaveFailure("dsh-err-$seq", msg, errObj.str("code"))
                    ?: StructuredBlock.ErrorDetail("dsh-err-$seq", title = "执行失败", userMessage = msg)
                result += ChatMessage(
                    id = "dsh-err-$seq",
                    conversationId = conversationId,
                    role = MessageRole.SYSTEM,
                    content = "**${detail.title}：** ${detail.userMessage}",
                    structuredBlocks = listOf(detail),
                    createdAt = ts,
                    sequence = seq
                )
            }
        }
    }

    // If the session snapshot holds active todos from before the loaded window, attach them so
    // Agclio's existing ExecutionPlanCapsule displays them immediately on open.
    if (snapshotTodos.isNotEmpty() && result.none { msg -> msg.structuredBlocks.any { it is StructuredBlock.PlanProgress } }) {
        val planBlock = buildPlanProgressBlock(
            id = "dsh-todo-snapshot",
            seq = (durableEvents.lastKeyOrNull() ?: 0) + 1,
            ts = System.currentTimeMillis(),
            steps = snapshotTodos
        )
        val lastAssistantIdx = findLatestAssistantIndex(result, turnStartIndex)
        if (lastAssistantIdx >= 0) {
            val existing = result[lastAssistantIdx]
            result[lastAssistantIdx] = existing.copy(
                structuredBlocks = existing.structuredBlocks + planBlock
            )
        } else {
            result += ChatMessage(id = "dsh-todo-snapshot", conversationId = conversationId,
                role = MessageRole.ASSISTANT, content = "", structuredBlocks = listOf(planBlock),
                createdAt = planBlock.timestampMs, sequence = planBlock.sequence)
        }
    }

    val workflowBlocks = buildWorkflowBlocks()

    // The renderer consumes structured blocks exclusively once a plan, artifact
    // or child activity is present. Project the other parts of that same message too.
    for (index in result.indices) {
        result[index] = wrapAssistantStructuredBlocks(result[index])
    }

    return DurableProjectionCache(
        revision = durableProjectionRevision,
        running = running,
        messages = result,
        lastCompletedTurnAssistantId = completedTurnAssistantId,
        turnStartIndex = turnStartIndex,
        workflowBlocks = workflowBlocks,
        unresolvedImageIds = unresolvedImageIds
    )
}

private fun DshTranscript.buildWorkflowBlocks(): List<StructuredBlock.SubagentActivity> {
    data class WfMember(
        val runId: String,
        val runName: String,
        val phase: String?,
        val label: String,
        val childId: String?,
        var status: ExecutionState,
        val seq: Int,
        val ts: Long
    )
    val runNames = HashMap<String, String>()
    val members = LinkedHashMap<String, WfMember>()
    for ((seq, event) in durableEvents) {
        val type = event.str("type") ?: continue
        val data = (event["data"] as? JsonObject) ?: event
        val runId = data.str("runId") ?: continue
        val ts = event.long("timestamp") ?: event.long("ts") ?: 0L
        when (type) {
            "tool-workflow/run-start" -> {
                runNames[runId] = data.str("name") ?: data.str("workflowName") ?: "Workflow"
            }
            "tool-workflow/agent-start" -> {
                val childId = data.str("childId") ?: data.str("sessionId")
                val key = "$runId:${childId ?: seq}"
                members[key] = WfMember(
                    runId = runId,
                    runName = runNames[runId] ?: "Workflow",
                    phase = data.str("phase"),
                    label = data.str("label") ?: data.str("role") ?: data.str("name") ?: "工作流成员",
                    childId = childId,
                    status = ExecutionState.RUNNING,
                    seq = seq,
                    ts = ts
                )
            }
            "tool-workflow/agent-end" -> {
                val childId = data.str("childId") ?: data.str("sessionId")
                val key = "$runId:${childId ?: seq}"
                val outcome = data.str("outcome") ?: data.str("status") ?: "completed"
                val state = when (outcome.lowercase()) {
                    "completed", "ok", "success" -> ExecutionState.SUCCESS
                    "cancelled", "interrupted" -> ExecutionState.CANCELED
                    else -> ExecutionState.FAILED
                }
                members[key]?.status = state
            }
            "tool-workflow/run-end" -> {
                val reason = data.str("stopReason") ?: data.str("status") ?: "completed"
                val fallback = when (reason.lowercase()) {
                    "completed", "ok", "success" -> ExecutionState.SUCCESS
                    "cancelled", "interrupted" -> ExecutionState.CANCELED
                    else -> ExecutionState.FAILED
                }
                members.values.filter { it.runId == runId && it.status == ExecutionState.RUNNING }
                    .forEach { it.status = fallback }
            }
        }
    }
    return members.values.map { m ->
        val phasePrefix = m.phase?.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
        StructuredBlock.SubagentActivity(
            id = "dsh-wf-${m.runId}-${m.childId ?: m.seq}",
            sequence = m.seq,
            timestampMs = m.ts,
            status = m.status,
            nativeEventId = m.runId,
            childConversationId = m.childId,
            role = "$phasePrefix${m.label}",
            agentType = "Workflow · ${m.runName}",
            taskPrompt = m.label
        )
    }
}

internal fun DshTranscript.extractPartsByType(parts: JsonArray?, targetType: String): String {
    if (parts == null) return ""
    return buildString {
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") == targetType) {
                obj.str("text")?.takeIf { it.isNotEmpty() }?.let(::append)
            }
        }
    }
}

internal fun DshTranscript.countAttachments(parts: JsonArray?): Int {
    if (parts == null) return 0
    var count = 0
    for (el in parts) {
        val type = (el as? JsonObject)?.str("type")
        if (type == "image" || type == "file") count++
    }
    return count
}

private fun DshTranscript.extractAttachments(parts: JsonArray?, seq: Int): List<ChatAttachment> {
    if (parts == null) return emptyList()
    val list = ArrayList<ChatAttachment>()
    for ((idx, el) in parts.withIndex()) {
        val obj = el as? JsonObject ?: continue
        when (obj.str("type")) {
            "image" -> {
                val att = (obj["attachment"] as? JsonObject) ?: obj
                val attId = att.str("attachmentId") ?: obj.str("attachmentId") ?: "dsh-img-$seq-$idx"
                val name = (att.str("name") ?: obj.str("name"))?.takeIf { it.isNotBlank() } ?: "image.png"
                val mediaType = att.str("mediaType") ?: obj.str("mediaType") ?: "image/png"
                val cachedPath = resolveCachedImagePath(attId).orEmpty()
                list += ChatAttachment(
                    id = attId,
                    name = name,
                    path = cachedPath,
                    isImage = true,
                    localUri = cachedPath.takeIf { it.isNotBlank() }?.let { "file://$it" },
                    size = att.long("bytes") ?: obj.long("bytes") ?: 0L,
                    mimeType = mediaType,
                    base64 = obj.str("data") ?: att.str("data")
                )
            }
            "file" -> {
                val att = (obj["attachment"] as? JsonObject) ?: obj
                val attId = att.str("attachmentId")
                    ?: obj.str("attachmentId")
                    ?: obj.str("receiptId")
                    ?: "dsh-file-$seq-$idx"
                val name = (att.str("name") ?: obj.str("name"))?.takeIf { it.isNotBlank() } ?: "file"
                list += ChatAttachment(
                    id = attId,
                    name = name,
                    path = "",
                    isImage = false,
                    size = att.long("bytes") ?: obj.long("bytes") ?: 0L,
                    mimeType = att.str("mediaType") ?: obj.str("mediaType")
                )
            }
        }
    }
    return list
}

private fun DshTranscript.extractToolCalls(
    parts: JsonArray?,
    results: Map<String, Pair<String, Boolean>>
): List<ToolCall> {
    if (parts == null) return emptyList()
    val list = ArrayList<ToolCall>()
    for (el in parts) {
        val obj = el as? JsonObject ?: continue
        if (obj.str("type") != "tool-call") continue
        val callId = obj.str("callId") ?: obj.str("id") ?: continue
        val name = obj.str("name") ?: "tool"
        val rawArgs = obj.str("arguments") ?: obj["input"]?.toString() ?: ""
        val res = results[callId]
        list += ToolCall(
            id = callId,
            name = formatToolName(name),
            toolType = classifyToolType(name),
            command = rawArgs,
            status = when {
                res == null -> if (running) "RUNNING" else "SUCCESS"
                res.second -> "SUCCESS"
                else -> "FAILED"
            },
            output = res?.first.orEmpty(),
            inputRaw = rawArgs
        )
    }
    return list
}

internal fun DshTranscript.parseUsage(obj: JsonObject?): TokenUsage? {
    if (obj == null) return null
    val prompt = obj.int("inputTokens") ?: obj.int("promptTokens") ?: 0
    val output = obj.int("outputTokens") ?: obj.int("completionTokens") ?: 0
    val cached = obj.int("cacheReadTokens") ?: 0
    val reasoning = obj.int("reasoningTokens") ?: 0
    val cacheWrite = obj.int("cacheWriteTokens") ?: 0
    val duration = obj.long("durationMs")?.takeIf { it > 0L } ?: 0L
    val total = obj.int("totalTokens") ?: (prompt + output)
    if (total == 0 && prompt == 0 && output == 0 && cached == 0 && cacheWrite == 0 && reasoning == 0 && duration == 0L) return null
    return TokenUsage(
        promptTokens = prompt,
        outputTokens = output,
        cachedTokens = cached,
        cacheCreationTokens = cacheWrite,
        reasoningTokens = reasoning,
        durationMs = duration,
        totalTokens = total
    )
}

private fun DshTranscript.formatToolName(rawName: String): String {
    if (!rawName.startsWith("mcp__")) return rawName
    val parts = rawName.removePrefix("mcp__").split("__", limit = 2)
    return if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
        "${parts[0]} · ${parts[1]}"
    } else {
        rawName
    }
}

internal fun DshTranscript.classifyToolType(name: String): ToolType {
    val lower = name.lowercase()
    return when {
        lower.contains("bash") || lower.contains("shell") || lower.contains("exec") -> ToolType.BASH
        lower.contains("read") || lower.contains("view") -> ToolType.VIEW_FILE
        lower.contains("edit") || lower.contains("patch") || lower.contains("write") -> ToolType.EDIT_FILE
        lower.contains("grep") || lower.contains("search") -> ToolType.GREP_SEARCH
        lower.contains("glob") || lower.contains("find") -> ToolType.FIND
        lower.contains("list") || lower.contains("ls") -> ToolType.LIST_DIR
        lower.startsWith("mcp__") -> ToolType.MCP
        else -> ToolType.UNKNOWN
    }
}

internal fun DshTranscript.missingImageRefsImpl(): List<DshHistoryImage> {
    val refs = ArrayList<DshHistoryImage>()
    val seen = HashSet<String>()
    for (event in durableEvents.values) {
        if (event.str("type") != "user/message") continue
        val data = (event["data"] as? JsonObject) ?: event
        val parts = (data["content"] as? JsonArray)
            ?: ((data["message"] as? JsonObject)?.get("content") as? JsonArray)
            ?: continue
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") != "image") continue
            val att = (obj["attachment"] as? JsonObject) ?: obj
            val attId = (att.str("attachmentId") ?: obj.str("attachmentId"))?.takeIf { it.isNotBlank() } ?: continue
            if (!(obj.str("data") ?: att.str("data")).isNullOrBlank()) continue
            if (!resolveCachedImagePath(attId).isNullOrBlank()) continue
            if (seen.add(attId)) {
                refs += DshHistoryImage(
                    attachmentId = attId,
                    mediaType = att.str("mediaType") ?: obj.str("mediaType"),
                    name = att.str("name") ?: obj.str("name"),
                    bytes = att.long("bytes"),
                    width = att.int("width"),
                    height = att.int("height")
                )
            }
        }
    }
    return refs
}

private fun DshTranscript.extractSubagentBlocks(
    parts: JsonArray?,
    results: Map<String, Pair<String, Boolean>>,
    seq: Int,
    ts: Long
): List<StructuredBlock.SubagentActivity> {
    if (parts == null) return emptyList()
    val out = ArrayList<StructuredBlock.SubagentActivity>()
    for (el in parts) {
        val obj = el as? JsonObject ?: continue
        if (obj.str("type") != "tool-call") continue
        val name = obj.str("name") ?: continue
        val lower = name.lowercase()
        if (lower !in SUBAGENT_TOOL_NAMES && !lower.contains("subagent")) continue
        val callId = obj.str("callId") ?: obj.str("id") ?: continue
        val argsObj = (obj["input"] as? JsonObject)
            ?: obj.str("arguments")?.let { runCatching { DshProtocol.json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val res = results[callId]
        val state = when {
            res == null -> if (running) ExecutionState.RUNNING else ExecutionState.SUCCESS
            res.second -> ExecutionState.SUCCESS
            else -> ExecutionState.FAILED
        }
        out += StructuredBlock.SubagentActivity(
            id = callId,
            sequence = seq,
            timestampMs = ts,
            status = state,
            nativeEventId = callId,
            childConversationId = argsObj?.str("sessionId") ?: argsObj?.str("agentId"),
            role = argsObj?.str("description") ?: argsObj?.str("role") ?: argsObj?.str("subagent_type") ?: name,
            agentType = argsObj?.str("subagent_type") ?: argsObj?.str("agentPreset") ?: "DSH Subagent",
            taskPrompt = argsObj?.str("prompt") ?: argsObj?.str("task") ?: argsObj?.str("description").orEmpty(),
            resultSummary = res?.first?.take(240).orEmpty()
        )
    }
    return out
}

internal fun DshTranscript.activeActionCardsImpl(): List<DshActionCard> =
    actionCardProposals.values.mapNotNull { card ->
        val phase = actionCardDecisions[card.cardId] ?: card.phase
        val merged = card.copy(phase = phase)
        merged.takeUnless { it.isSettled }
    }

internal fun DshTranscript.applyActionCardsProjection(obj: JsonObject?) {
    actionCardProposals.clear()
    actionCardDecisions.clear()
    invalidateDurableProjection()
    if (obj == null) return
    (obj["decisions"] as? JsonObject)?.entries?.forEach { (cardId, el) ->
        val phase = (el as? JsonObject)?.str("phase")
        if (!phase.isNullOrBlank()) actionCardDecisions[cardId] = phase
    }
    (obj["proposals"] as? JsonObject)?.entries?.forEach { (cardId, el) ->
        val pObj = el as? JsonObject ?: return@forEach
        val action = pObj.str("action")?.takeIf { it.isNotBlank() } ?: return@forEach
        val title = pObj.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
        val brief = pObj.str("brief")?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
        actionCardProposals[cardId] = DshActionCard(
            cardId = pObj.str("cardId")?.takeIf { it.isNotBlank() } ?: cardId,
            turn = pObj.int("turn") ?: 0,
            action = action,
            title = title,
            brief = brief,
            details = (pObj["details"] as? JsonObject) ?: buildJsonObject {},
            phase = actionCardDecisions[cardId]
        )
    }
}

/**
 * Strips ```` ```action-card ```` / `~~~action-card` fenced blocks from assistant text
 * (mirroring official `ui-action-cards`) and returns the first valid parsed proposal if any.
 */
private fun DshTranscript.stripActionCardFences(text: String, cardId: String, turn: Int): Pair<String, DshActionCard?> {
    if (!text.contains("action-card", ignoreCase = true)) return text to null
    val keptLines = ArrayList<String>()
    var inActionFence = false
    var fenceChar = '`'
    var fenceLen = 3
    val fenceBuf = StringBuilder()
    var parsedCard: DshActionCard? = null

    for (line in text.lines()) {
        if (!inActionFence) {
            val m = ACTION_CARD_OPEN_REGEX.matchEntire(line)
            if (m != null) {
                inActionFence = true
                val marker = m.groupValues[1]
                fenceChar = marker.first()
                fenceLen = marker.length
                fenceBuf.setLength(0)
            } else {
                keptLines += line
            }
        } else {
            val trimmed = line.trimStart()
            val closes = trimmed.length >= fenceLen &&
                trimmed.takeWhile { it == fenceChar }.length >= fenceLen &&
                trimmed.dropWhile { it == fenceChar }.isBlank()
            if (closes) {
                inActionFence = false
                if (parsedCard == null) {
                    parsedCard = parseActionCardJson(fenceBuf.toString(), cardId, turn)
                }
            } else {
                if (fenceBuf.isNotEmpty()) fenceBuf.append('\n')
                fenceBuf.append(line)
            }
        }
    }
    return keptLines.joinToString("\n").trimEnd() to parsedCard
}

private fun DshTranscript.parseActionCardJson(raw: String, cardId: String, turn: Int): DshActionCard? {
    val obj = runCatching { DshProtocol.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
    val action = obj.str("action")?.takeIf { it.isNotBlank() } ?: return null
    val title = obj.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val brief = obj.str("brief")?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val details = (obj["details"] as? JsonObject) ?: buildJsonObject {}
    return DshActionCard(
        cardId = cardId,
        turn = turn,
        action = action,
        title = title,
        brief = brief,
        details = details,
        phase = actionCardDecisions[cardId]
    )
}

internal fun DshTranscript.parseTodoItems(arr: JsonArray?): List<PlanStepItem> {
    if (arr == null) return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val text = obj.str("content")?.trim().orEmpty()
        if (text.isEmpty()) return@mapNotNull null
        PlanStepItem(
            text = text,
            status = obj.str("status") ?: "pending"
        )
    }
}

private fun DshTranscript.buildPlanProgressBlock(
    id: String,
    seq: Int,
    ts: Long,
    steps: List<PlanStepItem>
): StructuredBlock.PlanProgress {
    val status = when {
        steps.isEmpty() -> ExecutionState.SUCCESS
        steps.all { it.executionState == ExecutionState.SUCCESS } -> ExecutionState.SUCCESS
        steps.any { it.executionState == ExecutionState.RUNNING } || running -> ExecutionState.RUNNING
        else -> ExecutionState.QUEUED
    }
    return StructuredBlock.PlanProgress(
        id = id,
        sequence = seq,
        timestampMs = ts,
        status = status,
        nativeEventId = id,
        title = "待办清单",
        steps = steps
    )
}
