package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexTranscript.AssistantProjectionKey
import ai.antigem.data.agent.codex.CodexTranscript.Companion.errorMarker
import ai.antigem.data.agent.codex.CodexTranscript.Companion.errorTitle
import ai.antigem.data.agent.codex.CodexTranscript.Companion.questionToolId
import ai.antigem.data.agent.codex.CodexTranscript.Companion.safeId
import ai.antigem.data.agent.codex.CodexTranscript.Item
import ai.antigem.data.agent.codex.CodexTranscript.Question
import ai.antigem.data.agent.codex.CodexTranscript.Turn
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.agent.transcriptAttachmentSuffix
import ai.antigem.data.agent.transcriptCompactionMessage
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonObject

// ------------------------------------------------------------------ output

/**
 * The chat as messages. [awaiting]: item ids waiting for an approval; [question]: a question Codex is waiting on
 * (shown as a choice card at the end of its turn).
 */
internal fun CodexTranscript.toChatMessagesImpl(conversationId: String, awaiting: Set<String>, question: Question?): List<ChatMessage> {
    val out = mutableListOf<ChatMessage>()
    val retained = HashSet<AssistantProjectionKey>()
    val group = mutableListOf<Item>()
    var groupTurn: Turn? = null
    fun flush(turnEnd: Boolean) {
        val t = groupTurn
        if (t != null && (group.isNotEmpty() || (turnEnd && (t.error != null || t.reroutes.isNotEmpty() || !t.unifiedDiff.isNullOrBlank() || (question != null && question.turnId == t.id))))) {
            // Completed assistant segments can be reused until their native turn changes.
            // Pending approvals/questions are projected live, including those targeting older turns.
            val message = if (t.status != "inProgress" && question?.turnId != t.id &&
                (awaiting.isEmpty() || group.none { it.id in awaiting })) {
                val key = AssistantProjectionKey(conversationId, t.id, group.firstOrNull()?.id,
                    turnEnd, t.projectionVersion, t.model ?: model)
                retained.add(key)
                completedProjections.getOrPut(key) {
                    assistantMessage(conversationId, t, group, turnEnd, awaiting, question)
                }
            } else assistantMessage(conversationId, t, group, turnEnd, awaiting, question)
            out.add(message)
        }
        group.clear()
    }
    for (t in turns.values) {
        groupTurn = t
        var seenUserInTurn = false
        for (item in t.items.values) {
            when (item.type) {
                "userMessage" -> {
                    // A hook observed before the echoed prompt still belongs to this turn.
                    if (seenUserInTurn || group.any { it.type != HOOK_RUN_ITEM }) flush(false)
                    out.add(userMessage(conversationId, item, t).copy(isSupplement = seenUserInTurn))
                    seenUserInTurn = true
                }
                "contextCompaction" -> {
                    flush(false)
                    val ts = item.startedAt ?: t.startedAt ?: 0L
                    out.add(transcriptCompactionMessage(
                        conversationId, item.id, "The conversation was compacted.", ts,
                        summary = "上下文已压缩", status = if (item.streaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                        nativeTurnId = t.id,
                    ))
                }
                else -> group.add(item)
            }
        }
        flush(true)
    }
    completedProjections.keys.retainAll(retained)
    for (lp in localPrompts.values) {
        val (text, files) = ai.antigem.data.files.AttachedFiles.extract(lp.text, "local_" + lp.clientId)
        out.add(ChatMessage(id = "local_" + lp.clientId, conversationId = conversationId, role = MessageRole.USER,
            content = text + transcriptAttachmentSuffix(lp.attachmentNames), attachments = lp.images + files, createdAt = lp.created,
            checkpointKey = lp.clientId, isSupplement = lp.supplementDelivery != null,
            supplementDelivery = lp.supplementDelivery, renderClientId = lp.clientId))
    }
    for ((at, e) in errorCards) {
        val id = "err_$at"
        val title = e.first
        val msg = e.second
        out.add(
            ChatMessage(
                id = id,
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                content = "",
                structuredBlocks = listOf(
                    StructuredBlock.ErrorDetail(
                        id = id,
                        sequence = 0,
                        timestampMs = at,
                        status = ExecutionState.FAILED,
                        title = title,
                        userMessage = msg,
                        shortError = conciseCodexError(msg, msg),
                        fullError = msg
                    )
                ),
                createdAt = at
            )
        )
    }
    return out
}

internal fun CodexTranscript.userMessage(conversationId: String, item: Item, t: Turn): ChatMessage {
    val parts = item.json.a("content").orEmpty().mapNotNull { it.obj() }
    // files sent by path are listed in the message's hidden text: shown as cards
    val text = parts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
    // images show as previews: a localImage is a file on the bridge machine, an image a data URL
    val images = codexImageAttachments(item.id, parts)
    val names = parts.mapNotNull { p ->
        when (p.str("type")) {
            "localAudio" -> p.str("path")?.substringAfterLast('/')
            "image" -> if (p.str("url")?.startsWith("data:") == true) null else "image"
            "mention" -> "@" + p.str("name").orEmpty()
            "skill" -> "$" + p.str("name").orEmpty()
            else -> null
        }
    }
    val (display, attachments) = ai.antigem.data.files.AttachedFiles.restoreMessage(
        attachmentContext, conversationId, "codex", item.json.str("clientId"), text, images, inlineTextInPrompt = true
    )
    val (clean, files) = ai.antigem.data.files.AttachedFiles.extract(display, item.id)
    return ChatMessage(id = item.id, conversationId = conversationId, role = MessageRole.USER,
        content = clean + transcriptAttachmentSuffix(names), attachments = attachments + files, createdAt = item.startedAt ?: t.startedAt ?: 0L,
        checkpointKey = t.id, nativeTurnId = t.id, nativeEventId = item.id,
        renderClientId = item.json.str("clientId")?.takeIf(String::isNotBlank))
}

/** Images embedded in Codex prompt input, reused for queued follow-up previews. */
internal fun codexImageAttachments(prefix: String, parts: List<JsonObject>): List<ai.antigem.domain.model.ChatAttachment> =
    parts.mapIndexedNotNull { i, p ->
        when (p.str("type")) {
            "localImage" -> p.str("path")?.takeIf { it.isNotBlank() }?.let { path ->
                ai.antigem.domain.model.ChatAttachment(
                    id = "${prefix}_img_$i", name = path.substringAfterLast('/'), path = path, isImage = true,
                    url = ai.antigem.data.files.FileExplorerApi.rawUrl(path),
                    mimeType = ai.antigem.data.files.AttachedFiles.mimeOf(path)
                )
            }
            "image" -> p.str("url")?.takeIf { it.startsWith("data:") }?.let { url ->
                val payloadAt = url.indexOf(";base64,", startIndex = "data:".length)
                if (payloadAt < 0) return@let null
                ai.antigem.domain.model.ChatAttachment(
                    id = "${prefix}_img_$i", name = "image", path = "", isImage = true,
                    mimeType = url.substring("data:".length, url.indexOf(';')),
                    base64 = url.substring(payloadAt + ";base64,".length)
                )
            }
            else -> null
        }
    }

/** Some replies repeat the terminal answer verbatim at the end of the preceding item.
 * Remove only that exact overlap in the display projection, never a distinct partial answer. */
private fun messageTextForDisplay(item: Item, next: Item?, legacyTerminal: Boolean): String {
    val text = item.text.toString().trim()
    if (item.type != "agentMessage" || next == null || next.type != "agentMessage" || next.streaming) return text
    val previousPhase = item.json.str("phase")
    val nextPhase = next.json.str("phase")
    if (previousPhase != null && previousPhase != "commentary") return text
    if (nextPhase != "final_answer" && !(legacyTerminal && nextPhase == null)) return text
    val finalText = next.text.toString().trim()
    if (finalText.isEmpty() || !text.endsWith(finalText)) return text
    val prefix = text.dropLast(finalText.length)
    // For phase-less output, only collapse a full repeated tail embedded in a longer item.
    if (nextPhase == null && (finalText.length < 16 || prefix.isBlank())) return text
    if (prefix.isNotEmpty() && !prefix.last().isWhitespace() && prefix.last() !in ".!?。！？") return text
    return prefix.trimEnd()
}

private fun CodexTranscript.assistantMessage(conversationId: String, t: Turn, items: List<Item>, turnEnd: Boolean, awaiting: Set<String>, question: Question?): ChatMessage {
    val content = mutableListOf<String>()
    val thoughts = mutableListOf<String>()
    val tools = mutableListOf<ToolCall>()
    val seenToolIds = HashSet<String>()
    val blocks = mutableListOf<StructuredBlock>()
    val subagents = t.projectSubagents()
    val running = t.status == "inProgress"
    val hasTrailingQuestion = turnEnd && question != null && question.turnId == t.id
    var seq = 0
    if (turnEnd && t.reroutes.isNotEmpty()) {
        for ((rIdx, r) in t.reroutes.withIndex()) {
            blocks.add(
                StructuredBlock.ModelSwitchEvent(
                    id = "reroute_${safeId(t.id)}_$rIdx",
                    sequence = seq++,
                    timestampMs = r.timestampMs,
                    status = ExecutionState.SUCCESS,
                    nativeEventId = "${t.id}_reroute_$rIdx",
                    fromModel = r.fromModel,
                    toModel = r.toModel,
                    reason = r.reason
                )
            )
        }
    }

    for ((idx, item) in items.withIndex()) {
        val itemTs = item.startedAt ?: t.startedAt ?: 0L
        when (item.type) {
            "agentMessage", "plan" -> messageTextForDisplay(
                item, items.getOrNull(idx + 1), !running && turnEnd && idx + 1 == items.lastIndex
            ).takeIf { it.isNotBlank() }?.let { txt ->
                content.add(txt)
                val msgPhase = if (item.type == "agentMessage") item.json.str("phase") else null
                val (isIntermediate, isFinal) = when (msgPhase) {
                    "commentary" -> true to false
                    "final_answer" -> false to true
                    "partial_answer" -> false to false
                    else -> false to false
                }
                blocks.add(
                    StructuredBlock.Text(
                        id = safeId(item.id.ifBlank { "txt_$seq" }),
                        sequence = seq++,
                        timestampMs = itemTs,
                        status = if (item.streaming && running) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                        nativeEventId = item.id.ifBlank { null },
                        markdown = txt,
                        isIntermediate = isIntermediate,
                        isFinal = isFinal,
                        isStreaming = item.streaming && running
                    )
                )
            }
            "reasoning" -> {
                val text = item.summary.joinToString("\n\n") { it.toString().trim() }.trim().ifBlank { item.reasoning.toString().trim() }
                if (text.isNotBlank()) {
                    val isThoughtStreaming = item.streaming && running
                    val tag = if (isThoughtStreaming) ":streaming" else ""
                    content.add("<!-- thought$tag -->\n$text\n<!-- /thought -->")
                    thoughts.add(text)
                    val dur = item.startedAt?.let { s -> item.completedAt?.let { e -> (e - s).coerceAtLeast(0L) } }
                    blocks.add(
                        StructuredBlock.Thinking(
                            id = safeId(item.id.ifBlank { "think_$seq" }),
                            sequence = seq++,
                            timestampMs = itemTs,
                            status = if (isThoughtStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                            nativeEventId = item.id.ifBlank { null },
                            text = text,
                            durationMs = dur,
                            isStreaming = isThoughtStreaming
                        )
                    )
                }
            }
            "enteredReviewMode" -> {
                val rev = item.json.str("review").orEmpty()
                content.add("*Reviewing: $rev*")
                blocks.add(
                    StructuredBlock.SystemNotice(
                        id = safeId(item.id.ifBlank { "rev_$seq" }),
                        sequence = seq++,
                        timestampMs = itemTs,
                        status = ExecutionState.SUCCESS,
                        nativeEventId = item.id.ifBlank { null },
                        title = "代码审查",
                        content = "Reviewing: $rev"
                    )
                )
            }
            "exitedReviewMode" -> item.json.str("review")?.takeIf { it.isNotBlank() }?.let { rev ->
                content.add(rev)
                blocks.add(
                    StructuredBlock.Text(
                        id = safeId(item.id.ifBlank { "rev_end_$seq" }),
                        sequence = seq++,
                        timestampMs = itemTs,
                        status = ExecutionState.SUCCESS,
                        nativeEventId = item.id.ifBlank { null },
                        markdown = rev,
                        isIntermediate = false,
                        isFinal = !running && turnEnd && idx == items.lastIndex,
                        isStreaming = false
                    )
                )
            }
            "userMessage", "contextCompaction", "hookPrompt", "functionCallOutput", "sleep" -> Unit
            else -> {
                val call = toolCall(item, t, awaiting, running, subagents.nativeActivityKinds)
                if (call != null) {
                    if (seenToolIds.add(call.id)) {
                        tools.add(call)
                        content.add("<!-- tool_call:${call.id} -->")
                        blocks.add(structuredBlockForTool(item, t, call, seq++, itemTs, subagents.states))
                    }
                } else {
                    blocks.add(
                        StructuredBlock.RawEventFallback(
                            id = safeId(item.id.ifBlank { "raw_$seq" }),
                            sequence = seq++,
                            timestampMs = itemTs,
                            status = if (item.streaming && running) ExecutionState.RUNNING else ExecutionState.UNKNOWN,
                            nativeEventId = item.id.ifBlank { null },
                            provider = "codex",
                            eventType = item.type.ifBlank { "unknown" },
                            summary = item.json.str("message") ?: item.json.str("summary") ?: item.type,
                            rawPayload = item.json.toString()
                        )
                    )
                }
            }
        }
    }
    if (turnEnd && !t.unifiedDiff.isNullOrBlank() && items.none { it.type == "fileChange" }) {
        val diffText = t.unifiedDiff!!
        val parsedEntries = parseUnifiedDiffEntries(diffText)
        val entries = if (parsedEntries.isNotEmpty()) parsedEntries else {
            val lines = diffText.lines()
            val added = lines.count { it.startsWith("+") && !it.startsWith("+++") }
            val removed = lines.count { it.startsWith("-") && !it.startsWith("---") }
            listOf(
                FileDiffEntry(
                    path = "变更汇总",
                    changeType = "modify",
                    addedLines = added.takeIf { it > 0 || diffText.isNotEmpty() },
                    removedLines = removed.takeIf { it > 0 || diffText.isNotEmpty() },
                    diffPreview = diffText
                )
            )
        }
        blocks.add(
            StructuredBlock.FileDiff(
                id = "diff_${safeId(t.id)}",
                sequence = seq++,
                timestampMs = t.completedAt ?: t.startedAt ?: System.currentTimeMillis(),
                status = if (running) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                nativeEventId = "${t.id}_diff",
                entries = entries,
                summary = if (entries.size > 1) "本轮文件变更汇总（${entries.size} 个文件）" else "本轮文件变更汇总"
            )
        )
    }
    if (hasTrailingQuestion) {
        questionnaireOf(question!!)?.let { q ->
            val id = questionToolId(question.key)
            val qCall = ToolCall(
                id = id, name = "question", toolType = ToolType.ASK_CHOICE, command = q.title,
                status = "AWAITING_CHOICE", interactionType = "codex", questionnaire = q
            )
            tools.add(qCall)
            content.add("<!-- tool_call:$id -->")
            blocks.add(
                StructuredBlock.InteractionRequest(
                    id = id,
                    sequence = seq++,
                    timestampMs = System.currentTimeMillis(),
                    status = ExecutionState.WAITING_INPUT,
                    nativeEventId = question.key,
                    kind = "question",
                    title = q.title,
                    description = q.questions.firstOrNull()?.prompt.orEmpty(),
                    toolCall = qCall
                )
            )
        }
    }
    if (turnEnd) t.error?.let { e ->
        val title = errorTitle(e)
        val msg = e.str("message").orEmpty()
        val details = e.str("additionalDetails")
        content.add(errorMarker(title, msg, details))
        blocks.add(
            StructuredBlock.ErrorDetail(
                id = "err_${safeId(t.id)}",
                sequence = seq++,
                timestampMs = t.completedAt ?: System.currentTimeMillis(),
                status = ExecutionState.FAILED,
                nativeEventId = t.id,
                title = title,
                userMessage = msg,
                shortError = msg,
                fullError = details.orEmpty(),
                rawJson = e.toString()
            )
        )
    }
    val streaming = running && turnEnd
    val started = items.firstOrNull()?.startedAt ?: t.startedAt ?: 0L
    val usage = t.usage
    val turnModel = t.model ?: model
    val liveTurnUsage = if (!turnEnd) null else t.turnUsage?.copy(
        durationMs = t.durationMs ?: t.turnUsage!!.durationMs,
        modelId = turnModel ?: t.turnUsage!!.modelId,
        isLive = running
    )
    val legacyUsage = if (!turnEnd || usage == null || usage.totalTokens == 0) null
    else usage.copy(durationMs = t.durationMs ?: usage.durationMs, model = turnModel)
    return ChatMessage(
        id = items.firstOrNull()?.id ?: "turn_${t.id}",
        conversationId = conversationId,
        role = MessageRole.ASSISTANT,
        content = content.joinToString("\n\n").trim(),
        thoughtText = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() },
        toolCalls = tools,
        isStreaming = streaming,
        tokenUsage = legacyUsage,
        createdAt = started,
        modelId = turnModel,
        structuredBlocks = deduplicateSubagentBlocks(
            blocks,
            items.asSequence().filter { it.type == "subAgentActivity" }.map { it.id }.toSet()
        ),
        turnUsage = liveTurnUsage,
        responseDurationMs = if (turnEnd && !running) t.durationMs else null,
        nativeTurnId = t.id,
        nativeEventId = items.firstOrNull()?.id
    )
}

private fun questionnaireOf(q: Question): ChoiceQuestionnaire? {
    val questions = q.questions.mapNotNull { o ->
        val qid = o.str("id") ?: return@mapNotNull null
        val opts = o.a("options").orEmpty().mapNotNull { it.obj() }
        ChoiceQuestion(
            id = qid,
            prompt = o.str("question") ?: o.str("header") ?: qid,
            description = o.str("header")?.takeIf { it != o.str("question") },
            options = opts.mapNotNull { op -> op.str("label")?.let { ChoiceOption(id = it, label = it, description = op.str("description")) } } +
                if (opts.isNotEmpty() && o["isOther"]?.toString() == "true" &&
                    opts.none { it.str("label") == "None of the above" })
                    listOf(ChoiceOption(id = "None of the above", label = "None of the above"))
                else emptyList(),
            allowCustomAnswer = opts.isEmpty(),
            allowEmpty = true,
            isSecret = o["isSecret"]?.toString() == "true",
            allowOptionNotes = true
        )
    }
    if (questions.isEmpty()) return null
    return ChoiceQuestionnaire(title = "Codex 有问题要问", questions = questions, allowCustomNote = false,
        isBlocking = q.isBlocking, description = if (q.isBlocking) null else "非阻塞问答，Codex 可继续执行任务。")
}

private fun parseUnifiedDiffEntries(diffText: String): List<FileDiffEntry> {
    val rawLines = diffText.lines()
    val sections = mutableListOf<MutableList<String>>()
    for (line in rawLines) {
        if (line.startsWith("diff --git ")) {
            sections.add(mutableListOf(line))
        } else if (sections.isNotEmpty()) {
            sections.last().add(line)
        } else if (line.startsWith("--- ") && sections.isEmpty()) {
            sections.add(mutableListOf(line))
        }
    }
    if (sections.isEmpty()) return emptyList()
    return sections.mapNotNull { sec ->
        val text = sec.joinToString("\n").trimEnd()
        if (text.isBlank()) return@mapNotNull null
        val gitHeader = sec.firstOrNull { it.startsWith("diff --git ") }
        val plusLine = sec.firstOrNull { it.startsWith("+++ ") }?.removePrefix("+++ ")?.trim()
        val minusLine = sec.firstOrNull { it.startsWith("--- ") }?.removePrefix("--- ")?.trim()
        val rawPath = when {
            !plusLine.isNullOrBlank() && plusLine != "/dev/null" -> plusLine.removePrefix("b/")
            !minusLine.isNullOrBlank() && minusLine != "/dev/null" -> minusLine.removePrefix("a/")
            gitHeader != null -> gitHeader.removePrefix("diff --git ").substringAfter(" b/", "").ifBlank {
                gitHeader.removePrefix("diff --git ").substringAfter(" ", "").removePrefix("b/")
            }
            else -> ""
        }.trim().trim('"')
        if (rawPath.isBlank()) return@mapNotNull null
        val changeType = when {
            sec.any { it.startsWith("new file mode") } || minusLine == "/dev/null" -> "add"
            sec.any { it.startsWith("deleted file mode") } || plusLine == "/dev/null" -> "delete"
            sec.any { it.startsWith("rename from ") || it.startsWith("rename to ") } -> "rename"
            else -> "modify"
        }
        val added = sec.count { it.startsWith("+") && !it.startsWith("+++") }
        val removed = sec.count { it.startsWith("-") && !it.startsWith("---") }
        FileDiffEntry(
            path = rawPath,
            changeType = changeType,
            addedLines = added.takeIf { it > 0 || text.isNotEmpty() },
            removedLines = removed.takeIf { it > 0 || text.isNotEmpty() },
            diffPreview = text
        )
    }
}
