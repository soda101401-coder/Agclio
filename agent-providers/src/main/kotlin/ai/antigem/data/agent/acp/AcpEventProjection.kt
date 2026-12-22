package ai.antigem.data.agent.acp

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import kotlinx.serialization.json.*

private fun JsonObject.objects(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
private fun JsonObject.line(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
    ?.longOrNull?.takeIf { it in 1L..4294967295L }

internal fun acpDiffPreview(oldText: String?, newText: String): String {
    fun lines(text: String): List<String> =
        if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split('\n')
    val before = oldText.orEmpty()
    val old = lines(before)
    val new = lines(newText)
    val oldEndsWithNewline = before.endsWith('\n')
    val newEndsWithNewline = newText.endsWith('\n')
    fun sameLine(oldIndex: Int, newIndex: Int): Boolean =
        old[oldIndex] == new[newIndex] &&
            (oldIndex < old.lastIndex || oldEndsWithNewline) == (newIndex < new.lastIndex || newEndsWithNewline)

    val shared = minOf(old.size, new.size)
    var prefix = 0
    while (prefix < shared && sameLine(prefix, prefix)) prefix++
    var suffix = 0
    while (suffix < shared - prefix && sameLine(old.lastIndex - suffix, new.lastIndex - suffix)) suffix++
    if (prefix == old.size && prefix == new.size) return ""
    val removed = old.size - prefix - suffix
    val added = new.size - prefix - suffix
    val oldStart = prefix + if (removed == 0) 0 else 1
    val newStart = prefix + if (added == 0) 0 else 1
    return buildString {
        append("@@ -$oldStart,$removed +$newStart,$added @@")
        fun appendLines(mark: Char, lines: List<String>, endsWithNewline: Boolean) {
            for (index in prefix until lines.size - suffix) {
                append('\n').append(mark).append(lines[index])
                if (index == lines.lastIndex && !endsWithNewline) append("\n\\ No newline at end of file")
            }
        }
        appendLines('-', old, oldEndsWithNewline)
        appendLines('+', new, newEndsWithNewline)
    }
}

/** ACP updates are partial: omitted titles and locations retain the last reported values. */
internal fun projectAcpToolMetadata(tool: ToolCall, previous: ToolCall?, event: JsonObject, providerId: String? = null): ToolCall {
    val name = event.text("name")?.takeIf(String::isNotBlank) ?: tool.name
    val locations = event["locations"] as? JsonArray
    val rows = locations?.filterIsInstance<JsonObject>()
    val rawInput = event["rawInput"]?.takeUnless { it == JsonNull }
    // A partial update can repeat locations without the arguments that supplied their lines.
    val input = rawInput as? JsonObject ?: if (rawInput == null && !previous?.fileLineNumbers.isNullOrEmpty() &&
        rows?.any { it.line("line") == null } == true) {
        previous.inputRaw?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    } else null
    val inputPath = when {
        providerId == "agy" && name in setOf("read_file", "edit_file") -> input?.text("Path")?.takeIf(String::isNotBlank)
        providerId == "opencode" && name == "read" -> input?.text("path")?.takeIf(String::isNotBlank)
        else -> listOf("path", "file_path", "filePath", "Path").firstNotNullOfOrNull { key ->
            input?.text(key)?.takeIf(String::isNotBlank)
        }
    }
    val paths = rows?.mapNotNull { it.text("path")?.takeIf(String::isNotBlank) }?.distinct()
        ?: previous?.filePaths?.takeIf { it.isNotEmpty() } ?: listOfNotNull(inputPath)
    val lines = rows?.mapNotNull { row ->
        val path = row.text("path")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val line = row.line("line") ?: return@mapNotNull null
        path to line
    }?.distinctBy { it.first }?.toMap().orEmpty()
    val inputLine = when {
        providerId == "agy" && name in setOf("read_file", "edit_file") -> input?.line("StartLine")
        providerId == "opencode" && name == "read" -> input?.line("offset")
        else -> listOf("line", "start_line", "StartLine", "offset").firstNotNullOfOrNull { key ->
            input?.line(key)
        }
    }
    val inputLocation = paths.singleOrNull()?.takeIf { inputPath != null &&
        (it == inputPath || (!inputPath.startsWith('/') && it.endsWith("/${inputPath.removePrefix("./")}"))) }
    val fallback = if (inputLocation != null && inputLine != null) mapOf(inputLocation to inputLine)
        else previous?.fileLineNumbers.orEmpty().filterKeys { it in paths && (locations == null || rawInput != null && inputPath != null) }
    val summary = if (providerId == "agy") (rawInput as? JsonObject)?.text("toolSummary")?.takeIf(String::isNotBlank) else null
    val title = event.text("title")?.takeIf { it.isNotBlank() && (providerId != "opencode" || it != name) }
    val actionTitle = summary ?: title?.takeUnless {
        providerId == "agy" && previous?.actionTitle != null && it == tool.command
    } ?: previous?.actionTitle
    return tool.copy(
        name = name,
        inputRaw = rawInput?.toString() ?: previous?.inputRaw ?: tool.inputRaw,
        actionTitle = actionTitle,
        filePaths = paths,
        fileLineNumbers = fallback + lines
    )
}

/** Identity comes from the protocol envelope, not from an ID mentioned in tool content. */
internal fun acpEnvelopeHasSession(envelope: JsonObject, sessionId: String): Boolean =
    sessionId.isNotBlank() && envelope.obj("params")?.text("sessionId") == sessionId

/** OpenCode resolves file URIs on the CLI host, not the Android picker URI. */
internal fun openCodeAcpFileResource(path: String, name: String, mime: String?): JsonObject = buildJsonObject {
    put("type", "resource_link")
    put("uri", java.net.URI("file", "", path, null).toASCIIString())
    put("name", name)
    mime?.takeIf { it.isNotBlank() }?.let { put("mimeType", it) }
}

/** OpenCode's native ACP markers describe the foreground prompt, not a new task.
 * Child-session markers must not replace the root's state. */
internal fun projectOpenCodeAcpActivity(retry: JsonObject?, compactionId: String?, update: JsonObject?):
    Pair<JsonObject?, String?> {
    if (update?.text("sessionUpdate") != "session_info_update") return retry to compactionId
    val meta = update.obj("_meta") ?: return retry to compactionId
    if (meta.obj("opencode/child-session") != null) return retry to compactionId
    val nextRetry = when (val value = meta["opencode/retry"]) {
        JsonNull -> null
        is JsonObject -> value
        else -> retry
    }
    val marker = meta.obj("opencode/compaction")
    val id = marker?.text("messageId")?.takeIf { it.isNotBlank() }
    val nextCompaction = when (marker?.text("status")) {
        "started" -> id ?: compactionId
        "completed", "failed" -> if (id == null || id == compactionId) null else compactionId
        else -> compactionId
    }
    return nextRetry to nextCompaction
}

internal fun openCodeAcpActivityPhase(retry: JsonObject?, compactionId: String?): AgentRunPhase? {
    val error = retry?.obj("error")
    return when {
        compactionId != null -> AgentRunPhase.COMPACTING
        retry == null -> null
        error?.text("status") == "429" || error?.text("type") == "provider.rate-limit" ->
            AgentRunPhase.RATE_LIMITED
        else -> AgentRunPhase.RETRYING
    }
}

/** Stage setup metadata by both native session and event type until session/new returns its ID. */
internal fun stageAcpSetupUpdate(pending: List<JsonObject>, envelope: JsonObject): List<JsonObject> {
    if (envelope.text("method") != "session/update") return pending
    val params = envelope.obj("params") ?: return pending
    val sessionId = params.text("sessionId")?.takeIf { it.isNotBlank() } ?: return pending
    val type = params.obj("update")?.text("sessionUpdate") ?: return pending
    if (type !in setOf("usage_update", "config_option_update", "available_commands_update",
            "current_mode_update", "session_info_update")) return pending
    return (pending.filterNot {
        acpEnvelopeHasSession(it, sessionId) && it.obj("params")?.obj("update")?.text("sessionUpdate") == type
    } + envelope).takeLast(32)
}

/** Never turn a provider's URI, data or blob into executable Markdown or a local file grant. */
private fun JsonObject.acpAttachmentLabel(): String? = when (string("type")) {
    "image" -> "图片"
    "audio" -> "音频"
    "resource" -> "嵌入资源"
    "resource_link" -> "资源链接"
    else -> null
}

internal fun acpToolDisplayOutput(event: JsonObject, previous: String?): String {
    val rawOutput = event["rawOutput"]
    val raw = rawOutput as? JsonObject
    val rawText = when {
        rawOutput is JsonPrimitive && rawOutput.isString -> rawOutput.content
        raw?.text("output") != null -> raw.text("output")
        raw?.text("stdout") != null || raw?.text("stderr") != null ->
            listOfNotNull(raw?.text("stdout"), raw?.text("stderr")).joinToString("\n")
        else -> null
    }
    val parts = (event["content"] as? JsonArray).orEmpty().filterNot {
        (it as? JsonObject)?.text("type") in setOf("diff", "session")
    }
    val output = parts.mapNotNull { part ->
        val item = part as? JsonObject ?: return@mapNotNull null
        val content = item.obj("content") ?: item
        val label = content.acpAttachmentLabel()
        when {
            label != null -> "[$label]"
            rawText != null -> null // Keep the original stdout/stderr precedence without losing media.
            item.text("type") == "terminal" -> item.text("terminalId")?.takeIf { it.isNotBlank() }?.let { "terminal: $it" }
            else -> content.text("text") ?: item.text("text")
        }
    }
    return when {
        rawText != null && output.isEmpty() -> rawText
        output.isNotEmpty() -> (listOfNotNull(rawText?.takeIf { it.isNotEmpty() }) + output).joinToString("\n")
        rawOutput != null && rawOutput != JsonNull -> rawOutput.toString()
        parts.isNotEmpty() -> JsonArray(parts).toString()
        else -> previous.orEmpty()
    }
}

internal fun projectAcpBlocks(before: ChatMessage, after: ChatMessage, event: JsonObject,
    knownChild: (String) -> Boolean = { false }, providerId: String? = null): ChatMessage {
    val type = event.text("sessionUpdate")
    val content = event.obj("content")
    val attachment = if (type == "agent_message_chunk") content?.acpAttachmentLabel() else null
    val delta = content?.text("text").orEmpty()
    when (type) {
        "agent_message_chunk", "agent_thought_chunk" -> if (attachment == null && delta.isEmpty()) return after
        "tool_call", "tool_call_update", "plan", "plan_update" -> Unit
        else -> return after
    }
    val blocks = before.structuredBlocks.toMutableList()
    // Preserve old cached messages when an in-flight legacy transcript is upgraded.
    if (blocks.isEmpty()) {
        before.thoughtText?.takeIf { it.isNotEmpty() }?.let {
            blocks += StructuredBlock.Thinking("${before.id}:0", text = it)
        }
        if (before.content.isNotEmpty()) {
            blocks += StructuredBlock.Text("${before.id}:${blocks.size}", sequence = blocks.size, markdown = before.content)
        }
        before.toolCalls.forEach { tool ->
            blocks += StructuredBlock.ToolExecution("${before.id}:tool:${tool.id}", sequence = blocks.size,
                nativeEventId = tool.id, status = ExecutionState.fromLegacyStatus(tool.status),
                toolCallId = tool.id, toolCall = tool)
        }
    }
    fun key() = "${before.id}:${blocks.size}"
    fun put(block: StructuredBlock) {
        val index = blocks.indexOfFirst { it.id == block.id }
        if (index < 0) blocks += block else blocks[index] = block
    }
    fun putPlan(steps: List<PlanStepItem>, toolId: String? = null) {
        val id = "${before.id}:plan"
        val previous = blocks.firstOrNull { it.id == id }
        if (toolId != null && previous != null && previous.nativeEventId == null) return
        put(StructuredBlock.PlanProgress(id, sequence = previous?.sequence ?: blocks.size,
            nativeEventId = toolId,
            status = if (steps.isEmpty() || steps.all { it.status == "completed" })
                ExecutionState.SUCCESS else ExecutionState.RUNNING, steps = steps))
    }
    fun closeNarration(intermediate: Boolean) {
        val index = blocks.lastIndex
        when (val last = blocks.lastOrNull()) {
            is StructuredBlock.Text -> blocks[index] = last.copy(isStreaming = false,
                isIntermediate = last.isIntermediate || intermediate, status = ExecutionState.SUCCESS)
            is StructuredBlock.Thinking -> blocks[index] = last.copy(isStreaming = false, status = ExecutionState.SUCCESS)
            else -> Unit
        }
    }
    when (type) {
        "agent_message_chunk" -> {
            val last = blocks.lastOrNull()
            if (attachment != null) {
                closeNarration(false)
                blocks += StructuredBlock.ArtifactDelivery(key(), sequence = blocks.size,
                    name = attachment, summary = "暂不支持预览")
            } else if (last is StructuredBlock.Text && last.isStreaming) {
                blocks[blocks.lastIndex] = last.copy(markdown = last.markdown + delta)
            } else {
                closeNarration(false)
                blocks += StructuredBlock.Text(key(), sequence = blocks.size, markdown = delta,
                    isStreaming = true, status = ExecutionState.RUNNING)
            }
        }
        "agent_thought_chunk" -> {
            val last = blocks.lastOrNull()
            if (last is StructuredBlock.Thinking && last.isStreaming) {
                blocks[blocks.lastIndex] = last.copy(text = last.text + delta)
            } else {
                closeNarration(true)
                blocks += StructuredBlock.Thinking(key(), sequence = blocks.size, text = delta,
                    isStreaming = true, status = ExecutionState.RUNNING)
            }
        }
        "tool_call", "tool_call_update" -> {
            val id = event.text("toolCallId") ?: return after
            val tool = after.toolCalls.firstOrNull { it.id == id } ?: return after
            val blockId = "${before.id}:tool:$id"
            val old = blocks.firstOrNull { it.id == blockId }
            if (old == null) closeNarration(true)
            val status = ExecutionState.fromLegacyStatus(tool.status)
            val input by lazy {
                event.obj("rawInput") ?: tool.inputRaw?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            }
            val sequence = old?.sequence ?: blocks.size
            when {
                providerId == "agy" && tool.name == "invoke_subagent" -> {
                    put(StructuredBlock.SubagentActivity(blockId, sequence = sequence, nativeEventId = id,
                        status = status, role = input?.text("Role").orEmpty(),
                        agentType = input?.text("TypeName").orEmpty(), taskPrompt = input?.text("Prompt").orEmpty()))
                }
                providerId == "opencode" && tool.name == "subagent" -> {
                    val previous = old as? StructuredBlock.SubagentActivity
                    val metadata = event.obj("rawOutput")?.obj("metadata")
                    val childId = metadata?.text("sessionID")?.takeIf(knownChild) ?: previous?.childConversationId
                    val childStatus = metadata?.text("status")?.let(ExecutionState::fromLegacyStatus)
                    put(StructuredBlock.SubagentActivity(blockId, sequence = sequence, nativeEventId = id,
                        status = childStatus ?: previous?.status?.takeIf {
                            event.text("status") == null && it.isActive
                        } ?: status, childConversationId = childId, agentType = input?.text("agent").orEmpty(),
                        taskPrompt = (input?.text("description") ?: input?.text("prompt")).orEmpty()))
                }
                else -> put(StructuredBlock.ToolExecution(blockId, sequence = sequence,
                    nativeEventId = id, status = status, toolCallId = id, toolCall = tool, argumentsRaw = tool.inputRaw))
            }
            // AGY 1.5 publishes an accepted checklist as a native tool result on ACP.
            if (providerId == "agy" && tool.name == "update_steps" && event.text("status") == "completed" &&
                input?.get("steps") is JsonArray) {
                putPlan(input?.objects("steps").orEmpty().mapNotNull { entry ->
                    val text = entry.text("title") ?: return@mapNotNull null
                    val stepStatus = when (val raw = entry.text("status")) {
                        "done" -> "completed"
                        null -> "unknown"
                        else -> raw
                    }
                    PlanStepItem(text, stepStatus)
                }, toolId = id)
            }
            // Session content is a display reference only. It never registers
            // a child or grants control. A supplied array replaces prior links.
            val referenceContent = event["content"] as? JsonArray
            if (referenceContent != null) {
                val prefix = "${before.id}:session:${id.length}:$id:"
                val referenced = referenceContent.filterIsInstance<JsonObject>()
                    .filter { it.text("type") == "session" }
                    .mapNotNull { (it["sessionId"] as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
                    .filter { it.isNotBlank() && knownChild(it) }.distinct()
                val keep = referenced.map { prefix + it }.toSet()
                blocks.removeAll { it is StructuredBlock.SubagentActivity && it.id.startsWith(prefix) && it.id !in keep }
                for (childId in referenced) {
                    val refId = prefix + childId
                    val existing = blocks.firstOrNull { it.id == refId } as? StructuredBlock.SubagentActivity
                    put(StructuredBlock.SubagentActivity(refId,
                        sequence = existing?.sequence ?: ((blocks.maxOfOrNull { it.sequence } ?: -1) + 1),
                        nativeEventId = childId, parentTaskId = id, childConversationId = childId,
                        role = "子 Agent", agentType = "会话引用", status = ExecutionState.UNKNOWN))
                }
            }
            // ACP tool content is structured. Preserve the actual old/new text, not an invented edit count.
            val diffs = event.objects("content").filter { it.text("type") == "diff" }
                .mapNotNull { diff ->
                    val path = diff.text("path") ?: return@mapNotNull null
                    val oldText = diff.text("oldText")
                    val newText = diff.text("newText") ?: return@mapNotNull null
                    FileDiffEntry(path, changeType = if (oldText == null) "add" else "modify",
                        diffPreview = acpDiffPreview(oldText, newText))
                }
            val diffId = "${before.id}:diff:$id"
            val previous = blocks.firstOrNull { it.id == diffId } as? StructuredBlock.FileDiff
            if (diffs.isNotEmpty()) {
                put(StructuredBlock.FileDiff(diffId, sequence = previous?.sequence ?: blocks.size,
                    nativeEventId = id, status = ExecutionState.fromLegacyStatus(tool.status), entries = diffs))
            } else if (previous != null && referenceContent != null) {
                blocks.remove(previous)
            } else if (previous != null) {
                // A terminal update can omit the original diff content.
                put(previous.copy(status = ExecutionState.fromLegacyStatus(tool.status)))
            }
        }
        "plan" -> {
            val steps = event.objects("entries").mapNotNull { entry ->
                val text = entry.text("content") ?: return@mapNotNull null
                PlanStepItem(text, entry.text("status") ?: "unknown")
            }
            putPlan(steps)
        }
        "plan_update" -> {
            val plan = event.obj("plan") ?: return after
            val planId = plan.text("planId")?.takeIf { it.isNotBlank() } ?: return after
            val blockId = "${before.id}:plan:$planId"
            val previous = blocks.firstOrNull { it.id == blockId }
            when (plan.text("type")) {
                "items" -> {
                    val steps = plan.objects("entries").mapNotNull { entry ->
                        val text = entry.text("content") ?: return@mapNotNull null
                        PlanStepItem(text, entry.text("status") ?: "unknown")
                    }
                    put(StructuredBlock.PlanProgress(
                        id = blockId,
                        sequence = previous?.sequence ?: blocks.size,
                        status = if (steps.isEmpty() || steps.all { it.status == "completed" })
                            ExecutionState.SUCCESS else ExecutionState.RUNNING,
                        steps = steps
                    ))
                }
                "markdown" -> {
                    val content = plan.text("content").orEmpty()
                    val title = plan.text("path")?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "任务计划"
                    put(StructuredBlock.PlanProgress(
                        id = blockId,
                        sequence = previous?.sequence ?: blocks.size,
                        status = ExecutionState.SUCCESS,
                        title = title,
                        steps = emptyList(),
                        markdownSummary = content
                    ))
                }
            }
        }
        else -> return after
    }
    return if (after.structuredBlocks == blocks) after else after.copy(structuredBlocks = blocks)
}

internal fun JsonObject.acpRemovedPlanId(): String? =
    text("planId")?.takeIf { text("sessionUpdate") == "plan_removed" && it.isNotBlank() }

/** Discard only identified plans in this native session, without creating an assistant message. */
internal fun removeAcpSessionPlans(
    messages: List<ChatMessage>,
    planIds: Set<String>,
    previousMessageCount: Int = 0,
): List<ChatMessage> {
    if (planIds.isEmpty()) return messages
    var result: MutableList<ChatMessage>? = null
    for (index in previousMessageCount.coerceIn(0, messages.size) until messages.size) {
        val message = messages[index]
        if (message.role != MessageRole.ASSISTANT) continue
        val remaining = message.structuredBlocks.filterNot { block ->
            // History reconciliation can preserve the message's local UUID while replayed blocks
            // retain their original UUID prefix; the full suffix identifies this ACP plan.
            val suffix = block.id.substringAfter(':', "")
            block is StructuredBlock.PlanProgress && suffix.startsWith("plan:") &&
                suffix.removePrefix("plan:") in planIds
        }
        if (remaining.size != message.structuredBlocks.size) {
            val changed = result ?: messages.toMutableList().also { result = it }
            changed[index] = message.copy(structuredBlocks = remaining)
        }
    }
    return result ?: messages
}

/** Deterministic turn identity for ACP assistant messages so tool keys survive reconnect/replay. */
internal fun acpDeterministicTurnId(conversationId: String, assistantTurnIndex: Int): String =
    "acp-turn-$conversationId-$assistantTurnIndex"

internal fun acpNextAssistantTurnId(conversationId: String, existingMessages: List<ChatMessage>): String =
    acpDeterministicTurnId(conversationId, existingMessages.count { it.role == MessageRole.ASSISTANT })

/** A preparing request has no foreground assistant; native wake-ups still own their updates. */
internal fun acpHasForegroundAssistant(messages: List<ChatMessage>): Boolean =
    messages.lastOrNull()?.let { it.role == MessageRole.ASSISTANT && it.isStreaming } == true

/** Resolve a late tool update only within the current native session's transcript. */
internal fun acpToolUpdateOwnerIndex(messages: List<ChatMessage>, event: JsonObject, previousMessageCount: Int): Int {
    if (event.text("sessionUpdate") !in setOf("tool_call", "tool_call_update")) return -1
    val toolId = event.text("toolCallId")?.takeIf { it.isNotBlank() } ?: return -1
    return (messages.lastIndex downTo previousMessageCount.coerceIn(0, messages.size)).firstOrNull { index ->
        val message = messages[index]
        message.role == MessageRole.ASSISTANT && message.toolCalls.any { it.id == toolId }
    } ?: -1
}

/** Ending narration need not end a native tool (e.g. an AGY daemon). */
internal fun finishAcpMessage(message: ChatMessage, terminateUnfinishedWork: Boolean = true): ChatMessage {
    val tools = message.toolCalls.map { tool ->
        if (terminateUnfinishedWork && ExecutionState.fromLegacyStatus(tool.status).isActive)
            tool.copy(status = "TERMINATED") else tool
    }
    return message.copy(isStreaming = false, toolCalls = tools, structuredBlocks = message.structuredBlocks.map { block ->
        when (block) {
            is StructuredBlock.Text -> block.copy(isStreaming = false, status = ExecutionState.SUCCESS)
            is StructuredBlock.Thinking -> block.copy(isStreaming = false, status = ExecutionState.SUCCESS)
            is StructuredBlock.ToolExecution -> {
                val tool = tools.firstOrNull { it.id == block.toolCallId } ?: block.toolCall
                block.copy(toolCall = tool, status = ExecutionState.fromLegacyStatus(tool.status))
            }
            is StructuredBlock.PlanProgress -> if (terminateUnfinishedWork && block.status.isActive)
                block.copy(status = ExecutionState.TERMINATED) else block
            is StructuredBlock.FileDiff -> if (terminateUnfinishedWork && block.status.isActive)
                block.copy(status = ExecutionState.TERMINATED) else block
            else -> block
        }
    })
}

// A confirmed native child cancellation changes only locally unfinished tool
// displays in that child. Later protocol updates can still correct them.
internal fun cancelAcpChildMessage(message: ChatMessage): ChatMessage {
    val closed = finishAcpMessage(message, terminateUnfinishedWork = false)
    val cancelled = closed.toolCalls.filter { ExecutionState.fromLegacyStatus(it.status).isActive }.map { it.id }.toSet()
    if (cancelled.isEmpty()) return closed
    val tools = closed.toolCalls.map { if (it.id in cancelled) it.copy(status = "CANCELED") else it }
    return closed.copy(toolCalls = tools, structuredBlocks = closed.structuredBlocks.map { block ->
        when (block) {
            is StructuredBlock.ToolExecution -> if (block.toolCallId in cancelled) {
                val tool = tools.firstOrNull { it.id == block.toolCallId } ?: block.toolCall
                block.copy(status = ExecutionState.CANCELED, toolCall = tool)
            } else block
            is StructuredBlock.FileDiff -> if (block.nativeEventId?.let { it in cancelled } == true && block.status.isActive)
                block.copy(status = ExecutionState.CANCELED) else block
            else -> block
        }
    })
}

internal fun isPassiveWaitToolName(nameOrKind: String?): Boolean {
    val n = nameOrKind?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    return n == "sleep" || n == "wait" || n == "monitor" || n == "watch" ||
        n == "schedulewakeup" || n == "bashoutput" || n == "taskoutput" ||
        n.endsWith("_wait") || n.endsWith("_sleep") || n.endsWith("_monitor") || n.endsWith("_watch")
}

internal fun appendAcpTurnError(
    transcript: AcpChatBackend.Transcript,
    message: String,
    title: String = "执行失败",
    turnId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
): AcpChatBackend.Transcript {
    val clean = message.trim()
    if (clean.isEmpty()) return transcript
    val messages = transcript.messages.toMutableList()
    val lastAssistantIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    val targetIndex = if (lastAssistantIndex > lastUserIndex) lastAssistantIndex else -1
    val short = clean.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }?.take(120) ?: clean
    if (targetIndex >= 0) {
        val target = messages[targetIndex]
        val existingErrors = target.structuredBlocks.filterIsInstance<StructuredBlock.ErrorDetail>()
        if (existingErrors.any { it.userMessage == clean || it.shortError == short }) {
            return transcript
        }
        val blockId = "${target.id}:err:${target.structuredBlocks.size}"
        val detail = StructuredBlock.ErrorDetail(
            id = blockId,
            sequence = target.structuredBlocks.size,
            timestampMs = nowMs,
            status = ExecutionState.FAILED,
            nativeEventId = turnId,
            title = title,
            userMessage = clean,
            shortError = short,
            fullError = clean,
        )
        messages[targetIndex] = target.copy(
            structuredBlocks = target.structuredBlocks + detail,
            isStreaming = false,
        )
    } else {
        val msgId = "acp-err-${turnId?.takeIf(String::isNotBlank) ?: java.util.UUID.randomUUID()}-$nowMs"
        val detail = StructuredBlock.ErrorDetail(
            id = "$msgId:err:0",
            sequence = 0,
            timestampMs = nowMs,
            status = ExecutionState.FAILED,
            nativeEventId = turnId,
            title = title,
            userMessage = clean,
            shortError = short,
            fullError = clean,
        )
        messages += ChatMessage(
            id = msgId,
            conversationId = transcript.conversation.id,
            role = MessageRole.ASSISTANT,
            content = "",
            structuredBlocks = listOf(detail),
            createdAt = nowMs,
            isStreaming = false,
            nativeTurnId = turnId,
        )
    }
    return transcript.copy(messages = messages)
}
