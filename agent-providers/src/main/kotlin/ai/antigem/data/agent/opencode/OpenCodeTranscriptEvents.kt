package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.opencode.OpenCodeTranscript.*
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.contentText
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.isRateLimitText
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.modelRef
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.FileDiffEntry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ------------------------------------------------------------------ history

internal fun OpenCodeTranscript.loadHistoryImpl(items: List<JsonObject>, active: Boolean, preserveInteractions: Boolean) {
    replaceHistory(items, active, emptyList(), preserveInteractions)
}

internal fun OpenCodeTranscript.mergeRecentHistoryImpl(items: List<JsonObject>, preserveInteractions: Boolean): Boolean {
    val oldest = items.minOfOrNull { it.o("time").long("created") ?: return false } ?: return false
    val ids = items.mapNotNull { it.str("id") }.toSet()
    if (messages.values.none { it.id in ids && it.created == oldest }) return false
    // Reject a split boundary or a page that has not persisted the
    // observed tail yet. Do not treat missing live records as deletions.
    if (messages.values.any { it.created >= oldest && it.id !in ids && !it.local && !it.pending }) return false
    val prefix = messages.values.filter { it.created < oldest && it.id !in ids }
    replaceHistory(items, false, prefix, preserveInteractions)
    return true
}

private fun OpenCodeTranscript.replaceHistory(
    items: List<JsonObject>, active: Boolean, prefix: List<Msg>, preserveInteractions: Boolean,
) {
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
        compacting = false
        compactionBeforeTokens = null
        retryNotice = null
        retries = 0
        retryStatusActive = false
        isRateLimited = false
        if (!preserveInteractions) {
            pendingPermissions.clear()
            pendingForms.clear()
        }
        for (msg in messages.values) for (part in msg.parts) {
            part.streaming = false
            part.awaitingPermission = false
            if (part.kind == Part.Kind.TOOL && part.toolStatus == "RUNNING") part.toolStatus = "TERMINATED"
        }
    }
}

private fun OpenCodeTranscript.applyStored(m: JsonObject) {
    val id = m.str("id") ?: return
    val created = m.o("time").long("created") ?: 0L
    when (m.str("type")) {
        "user" -> {
            inboxTracker.delivered(id)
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
                        p.toolTitle = state.str("title")?.takeIf(String::isNotBlank)
                        state.o("input")?.let { p.toolInput = it }
                        p.nativeChildId = childIdFromMetadata(state.o("metadata"))
                        fileChangesOf(state.o("metadata"), p.toolInput)?.let { p.fileChanges = it }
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

internal fun OpenCodeTranscript.applyImpl(type: String, d: JsonObject, eventAtMs: Long): Boolean {
    if (type.startsWith("session.inbox.") && d.str("sessionID")?.let { sessionId.isNotEmpty() && it != sessionId } == true) return false
    when (type) {
        "session.execution.started" -> {
            isTurnActive = true
            nativeOutcome = null
            retryNotice = null
            retries = 0
            lastTurnOutcome = null
            isRateLimited = false
            retryStatusActive = false
        }
        "session.execution.succeeded" -> {
            lastTurnOutcome = "succeeded"
            nativeOutcome = lastTurnOutcome
            endTurn(null)
        }
        "session.idle" -> {
            // Legacy idle is a liveness signal, not a new execution result.
            val hasUnsettledState = compacting || retryStatusActive || pendingPermissions.isNotEmpty() || pendingForms.isNotEmpty()
            if (!isTurnActive && !hasUnsettledState) return false
            compacting = false
            retryStatusActive = false
            retryNotice = null
            isRateLimited = false
            endTurn(null)
        }
        "session.execution.interrupted" -> endInterruptedTurn(nativeConfirmed = true)
        "session.execution.failed" -> {
            lastTurnOutcome = "failed"
            nativeOutcome = lastTurnOutcome
            endTurn(d.o("error"))
        }
        "session.status" -> {
            val status = d.o("status") ?: d
            when (status.str("type")) {
                "idle" -> {
                    val hasUnsettledState = compacting || retryStatusActive || pendingPermissions.isNotEmpty() || pendingForms.isNotEmpty()
                    if (!isTurnActive && !hasUnsettledState) return false
                    compacting = false
                    retryStatusActive = false
                    retryNotice = null
                    isRateLimited = false
                    endTurn(null)
                }
                "busy" -> {
                    if (!isTurnActive && nativeOutcome != null) {
                        executionTurnId = null
                        nativeOutcome = null
                    }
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
            inboxTracker.observe(id, item.str("delivery"))
            val existing = messages[id]
            if (existing != null) {
                existing.pending = false
                return false
            }
            val msg = Msg(id, "user", System.currentTimeMillis())
            // Preserve a live user row through a stale history read until storage contains the same id.
            msg.local = true
            val (display, restored) = ai.antigem.data.files.AttachedFiles.restoreMessage(
                attachmentContext, sessionId, "opencode", id,
                item.o("payload").str("text").orEmpty(), emptyList(), inlineTextInPrompt = true
            )
            val (clean, files) = ai.antigem.data.files.AttachedFiles.extract(display, id)
            msg.text = clean
            msg.images = restored + files
            messages[id] = msg
        }
        "session.inbox.delivery.changed" -> {
            val id = d.str("inboxID") ?: return false
            inboxTracker.observe(id, d.str("delivery"), explicitChange = true)
        }
        "session.inbox.delivered" -> {
            val id = d.str("inboxID") ?: return false
            inboxTracker.delivered(id)
            messages[id]?.pending = false
        }
        "session.inbox.cancelled" -> {
            val id = d.str("inboxID") ?: return false
            if (inboxTracker.cancel(id) && messages[id]?.role == "user") messages.remove(id)
        }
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
            val isCurrentContext = postCompactionContext?.let { msg.created >= it.endedAtMs && eventAtMs >= it.endedAtMs } ?: true
            if (ctxAfter > 0 && isCurrentContext) postCompactionContext = null
            if (ctxAfter > 0 && isCurrentContext && compactionRecords.isNotEmpty() && compactionRecords.last().afterTokens == null) {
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
            d.str("title")?.takeIf(String::isNotBlank)?.let { part.toolTitle = it }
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
            fileChangesOf(d.o("metadata"), part.toolInput)?.let { part.fileChanges = it }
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
            compactionBeforeTokens = buildContextWindowState().currentTokens.value
        }
        "session.compaction.ended" -> {
            cachedUsageSummary = null
            compacting = false
            postCompactionContext = OpenCodeTranscript.PostCompactionContext(eventAtMs)
            compactionRecords.add(
                ContextCompactionRecord(
                    timestampMs = eventAtMs,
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
            addPermission(perm)
        }
        "permission.replied" -> {
            val id = d.str("requestID") ?: return false
            if (!removePermission(id, rejected = d.str("reply") == "reject")) return false
        }
        "form.created" -> {
            val f = d.o("form") ?: return false
            val id = f.str("id") ?: return false
            addForm(Form(id, f.str("sessionID") ?: sessionId, f.str("title").orEmpty(), f.a("fields").orEmpty().mapNotNull { it.obj() },
                f.o("metadata") ?: JsonObject(emptyMap())))
        }
        "form.replied", "form.cancelled" -> {
            val id = d.str("formID") ?: d.str("id") ?: d.o("form").str("id") ?: return false
            removeForm(id)
        }
        else -> return false
    }
    return true
}

// ------------------------------------------------------------------ turn & metadata helpers

internal fun OpenCodeTranscript.endInterruptedTurn(nativeConfirmed: Boolean) {
    lastTurnOutcome = "interrupted"
    nativeOutcome = if (nativeConfirmed) lastTurnOutcome else null
    endTurn(null)
}

internal fun OpenCodeTranscript.endTurn(error: JsonObject?) {
    isTurnActive = false
    retryNotice = null
    compacting = false
    compactionBeforeTokens = null
    isRateLimited = false
    retryStatusActive = false
    interactionRead = null
    pendingPermissions.clear()
    pendingForms.clear()
    for (msg in messages.values) {
        msg.pending = false
        var changed = false
        for (p in msg.parts) {
            if (p.streaming) {
                p.streaming = false
                changed = true
            }
            if (p.awaitingPermission) {
                p.awaitingPermission = false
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

private fun OpenCodeTranscript.assistant(id: String, started: Long?): Msg =
    (messages[id] ?: Msg(id, "assistant", started ?: System.currentTimeMillis()).also { messages[id] = it })
        .also { it.projectionVersion++ }

private fun OpenCodeTranscript.lastAssistant(): Msg? = messages.values.lastOrNull { it.role == "assistant" }

internal fun OpenCodeTranscript.findTool(toolId: String?): Part? {
    if (toolId == null) return null
    val key = "tool:$toolId"
    for (msg in messages.reversed().values) msg.parts.find { it.key == key }?.let {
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

private fun childIdFromMetadata(metadata: JsonObject?): String? =
    (metadata.str("sessionID") ?: metadata.str("sessionId") ?: metadata.o("metadata").str("sessionID"))
        ?.takeIf(String::isNotBlank)

private fun fileChangesOf(metadata: JsonObject?, input: JsonObject): List<FileDiffEntry>? {
    val files = metadata.a("files") ?: metadata.o("metadata").a("files") ?: return null
    val target = input.str("path")
    return files.mapNotNull { element ->
        val file = element.obj() ?: return@mapNotNull null
        val path = file.str("file")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val patch = file.str("patch") ?: return@mapNotNull null
        val resolvedPath = target?.takeIf { !path.startsWith('/') && it.endsWith("/$path") } ?: path
        FileDiffEntry(path = resolvedPath, changeType = when (file.str("status")) {
            "added" -> "add"
            "deleted" -> "delete"
            "modified" -> "modify"
            else -> file.str("status").orEmpty()
        }, addedLines = file.long("additions")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt(),
            removedLines = file.long("deletions")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt(), diffPreview = patch)
    }
}

/** metadata.answers of the question tool: one list of chosen labels / typed answers per question. */
private fun answersOf(md: JsonObject?): List<List<String>>? = md?.a("answers")?.map { a ->
    (a as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: listOfNotNull((a as? JsonPrimitive)?.contentOrNull)
}

private fun OpenCodeTranscript.latestContextTokens(): Int? {
    val last = messages.values.lastOrNull {
        it.role == "assistant" && (it.inputTokens > 0L || it.cacheRead > 0L || it.cacheWrite > 0L)
    } ?: return null
    return (last.inputTokens + last.cacheRead + last.cacheWrite).toInt().takeIf { it > 0 }
}
