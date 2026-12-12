package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshToolTimingRow
import ai.antigem.protocol.dsh.DshTrajectoryKind
import ai.antigem.protocol.dsh.DshTrajectoryRecord
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshTurnLedgerRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

// Execution trajectory projection and per-turn / per-tool timing & token ledger.

internal fun DshTranscript.buildTrajectorySnapshotImpl(): DshTrajectorySnapshot {
    if (durableEvents.isEmpty()) return DshTrajectorySnapshot()

    data class ToolStart(
        val seq: Int,
        val turn: Int,
        val name: String,
        val args: String,
        val startedAtMs: Long?
    )

    val records = ArrayList<DshTrajectoryRecord>(durableEvents.size)
    val toolStarts = LinkedHashMap<String, ToolStart>()
    val toolResultSeen = HashSet<String>()
    var currentTurn = 0
    var lastStepStartMs: Long? = null
    var turnOpenSeen = false

    fun nextIdx(): Int = records.size + 1

    for ((seq, event) in durableEvents) {
        val type = event.str("type") ?: continue
        val data = (event["data"] as? JsonObject) ?: event
        val ts = event.long("time") ?: event.long("timestamp")

        when (type) {
            "turn/start" -> {
                currentTurn += 1
                turnOpenSeen = true
                if (ts != null) lastStepStartMs = ts
            }
            "step/start" -> {
                if (ts != null) lastStepStartMs = ts
            }
            "user/message" -> {
                val sourceObj = data["source"] as? JsonObject
                val sourceKind = sourceObj?.str("kind")
                val parts = data["content"] as? JsonArray
                val text = extractPartsByType(parts, "text").trim()
                val isUserPrompt = sourceKind == null || sourceKind == "user"
                if (isUserPrompt) {
                    if (!turnOpenSeen || currentTurn == 0) currentTurn += 1
                    turnOpenSeen = false
                    if (ts != null) lastStepStartMs = ts
                    val preview = text.replace('\n', ' ').take(120).ifBlank { "[附件消息]" }
                    records += DshTrajectoryRecord(
                        index = nextIdx(),
                        turn = currentTurn.coerceAtLeast(1),
                        seq = seq,
                        kind = DshTrajectoryKind.USER,
                        title = preview,
                        detail = text,
                        startedAtMs = ts
                    )
                } else {
                    val producer = when (sourceKind) {
                        "session-reference" -> "引用会话"
                        "agent-instructions" -> "指令注入"
                        "skill-invocation" -> "技能调用"
                        else -> "上下文 · $sourceKind"
                    }
                    records += DshTrajectoryRecord(
                        index = nextIdx(),
                        turn = currentTurn.coerceAtLeast(1),
                        seq = seq,
                        kind = DshTrajectoryKind.CONTEXT,
                        title = producer,
                        detail = text,
                        startedAtMs = ts
                    )
                }
            }
            "assistant/message" -> {
                val turn = (data.int("turn") ?: currentTurn).coerceAtLeast(1)
                val msgObj = (data["message"] as? JsonObject) ?: data
                val contentArr = msgObj["content"] as? JsonArray
                val text = extractPartsByType(contentArr, "text").trim()
                val thinking = extractPartsByType(contentArr, "reasoning").trim().takeIf { it.isNotEmpty() }
                val usage = parseUsage(data["usage"] as? JsonObject)

                // Register tool calls embedded in assistant message as fallback start timestamps
                contentArr?.forEach { blockEl ->
                    val b = blockEl as? JsonObject ?: return@forEach
                    if (b.str("type") == "tool-call") {
                        val cid = b.str("id") ?: b.str("callId") ?: return@forEach
                        val tName = b.str("name") ?: "tool"
                        val args = b.str("arguments") ?: b["arguments"]?.toString().orEmpty()
                        toolStarts.putIfAbsent(cid, ToolStart(seq, turn, tName, args, ts))
                    }
                }

                val attemptId = data.str("attemptId")
                val streamObj = data["stream"] as? JsonObject
                val startedAt = data.long("startedAt")
                    ?: streamObj?.long("startTime")
                    ?: streamObj?.long("startedAt")
                    ?: attemptId?.let { attemptStartTimes[it] }
                    ?: lastStepStartMs
                val firstTokenAt = streamObj?.long("firstTokenTime")
                    ?: streamObj?.long("firstTokenAt")
                    ?: attemptId?.let { attemptFirstTokenTimes[it] }
                val durationMs = usage?.durationMs?.takeIf { it > 0L }
                    ?: if (startedAt != null && ts != null && ts >= startedAt) ts - startedAt else null
                val ttftMs = if (startedAt != null && firstTokenAt != null && firstTokenAt >= startedAt) {
                    firstTokenAt - startedAt
                } else null
                val outTok = usage?.outputTokens?.takeIf { it > 0L }
                val decodeWindowMs = when {
                    firstTokenAt != null && ts != null && ts > firstTokenAt -> ts - firstTokenAt
                    durationMs != null && ttftMs != null && durationMs > ttftMs -> durationMs - ttftMs
                    else -> durationMs
                }
                val decodeTps = if (outTok != null && decodeWindowMs != null && decodeWindowMs >= 50L) {
                    outTok * 1000.0 / decodeWindowMs.toDouble()
                } else null

                val toolCount = contentArr?.count { (it as? JsonObject)?.str("type") == "tool-call" } ?: 0
                val summary = when {
                    text.isNotEmpty() -> text.replace('\n', ' ').take(100)
                    toolCount > 0 -> "调用 $toolCount 个工具"
                    thinking != null -> "思考过程（${thinking.length} 字）"
                    else -> "模型回复"
                }
                val hasFailure = data["failure"] != null
                records += DshTrajectoryRecord(
                    index = nextIdx(),
                    turn = turn,
                    seq = seq,
                    kind = if (hasFailure) DshTrajectoryKind.ERROR else DshTrajectoryKind.ASSISTANT,
                    title = summary,
                    detail = text,
                    thinking = thinking,
                    startedAtMs = startedAt ?: ts,
                    durationMs = durationMs,
                    ttftMs = ttftMs,
                    decodeTokPerSec = decodeTps,
                    inputTokens = usage?.promptTokens?.toLong(),
                    cacheReadTokens = usage?.cachedTokens?.toLong(),
                    cacheWriteTokens = usage?.cacheCreationTokens?.toLong(),
                    outputTokens = usage?.outputTokens?.toLong(),
                    reasoningTokens = usage?.reasoningTokens?.toLong(),
                    isError = hasFailure
                )
                if (ts != null) lastStepStartMs = ts
            }
            "tool/call" -> {
                val cid = data.str("callId") ?: data.str("id") ?: continue
                val tName = data.str("name") ?: data.str("toolName") ?: "tool"
                val args = data.str("arguments") ?: data["arguments"]?.toString().orEmpty()
                toolStarts[cid] = ToolStart(
                    seq = seq,
                    turn = currentTurn.coerceAtLeast(1),
                    name = tName,
                    args = args,
                    startedAtMs = ts
                )
            }
            "tool/result" -> {
                val cid = data.str("callId")
                    ?: (data["message"] as? JsonObject)?.str("toolCallId")
                    ?: continue
                toolResultSeen.add(cid)
                val start = toolStarts[cid]
                val tName = start?.name ?: data.str("name") ?: data.str("toolName") ?: "tool"
                val isErr = data["failure"] != null || data.bool("isError") == true
                val parts = data["parts"] as? JsonArray ?: data["content"] as? JsonArray
                val outText = extractPartsByType(parts, "text")
                    .ifBlank { (data["failure"] as? JsonObject)?.str("message").orEmpty() }
                    .trim()
                val durationMs = data.long("durationMs")
                    ?: if (start?.startedAtMs != null && ts != null && ts >= start.startedAtMs) {
                        ts - start.startedAtMs
                    } else null
                val detailCombined = buildString {
                    if (!start?.args.isNullOrBlank()) {
                        append("入参：\n").append(start!!.args.take(1500))
                    }
                    if (outText.isNotBlank()) {
                        if (isNotEmpty()) append("\n\n")
                        append(if (isErr) "错误：\n" else "输出：\n").append(outText.take(2500))
                    }
                }
                records += DshTrajectoryRecord(
                    index = nextIdx(),
                    turn = (start?.turn ?: currentTurn).coerceAtLeast(1),
                    seq = seq,
                    kind = DshTrajectoryKind.TOOL,
                    title = tName,
                    detail = detailCombined,
                    startedAtMs = start?.startedAtMs ?: ts,
                    durationMs = durationMs,
                    isError = isErr,
                    toolName = tName,
                    callId = cid
                )
                if (ts != null) lastStepStartMs = ts
            }
            "context/compacted", "compaction/applied", "session/compacted" -> {
                val summary = data.str("summary")?.trim().orEmpty()
                records += DshTrajectoryRecord(
                    index = nextIdx(),
                    turn = currentTurn.coerceAtLeast(1),
                    seq = seq,
                    kind = DshTrajectoryKind.COMPACTED,
                    title = "上下文已压缩",
                    detail = summary,
                    startedAtMs = ts
                )
            }
        }
    }

    // Include any in-flight tool calls without a result yet
    for ((cid, start) in toolStarts) {
        if (cid in toolResultSeen) continue
        records += DshTrajectoryRecord(
            index = nextIdx(),
            turn = start.turn,
            seq = start.seq,
            kind = DshTrajectoryKind.TOOL,
            title = "${start.name}（执行中…）",
            detail = if (start.args.isNotBlank()) "入参：\n${start.args.take(1500)}" else "",
            startedAtMs = start.startedAtMs,
            toolName = start.name,
            callId = cid
        )
    }

    // Build per-turn timing & token ledger
    val byTurn = records.groupBy { it.turn }.toSortedMap()
    val turnLedger = byTurn.map { (turn, items) ->
        val userPreview = items.firstOrNull { it.kind == DshTrajectoryKind.USER }?.title ?: "第 $turn 轮"
        val modelMs = items.filter { it.kind == DshTrajectoryKind.ASSISTANT || it.kind == DshTrajectoryKind.ERROR }
            .sumOf { it.durationMs ?: 0L }
        val toolMs = items.filter { it.kind == DshTrajectoryKind.TOOL }.sumOf { it.durationMs ?: 0L }
        val minStart = items.mapNotNull { it.startedAtMs }.minOrNull()
        val maxEnd = items.mapNotNull { r -> r.startedAtMs?.let { it + (r.durationMs ?: 0L) } }.maxOrNull()
        val wallMs = if (minStart != null && maxEnd != null && maxEnd >= minStart) {
            (maxEnd - minStart).coerceAtLeast(modelMs + toolMs)
        } else {
            modelMs + toolMs
        }
        DshTurnLedgerRow(
            turn = turn,
            userPromptPreview = userPreview,
            startedAtMs = minStart,
            totalDurationMs = wallMs,
            modelDurationMs = modelMs,
            toolDurationMs = toolMs,
            ttftMs = items.firstOrNull { it.ttftMs != null }?.ttftMs,
            assistantCalls = items.count { it.kind == DshTrajectoryKind.ASSISTANT || it.kind == DshTrajectoryKind.ERROR },
            toolCalls = items.count { it.kind == DshTrajectoryKind.TOOL },
            errorCount = items.count { it.isError },
            inputTokens = items.sumOf { it.inputTokens ?: 0L },
            cacheReadTokens = items.sumOf { it.cacheReadTokens ?: 0L },
            outputTokens = items.sumOf { it.outputTokens ?: 0L },
            reasoningTokens = items.sumOf { it.reasoningTokens ?: 0L }
        )
    }

    // Build per-tool timing breakdown sorted by total duration desc
    val toolLedger = records
        .filter { it.kind == DshTrajectoryKind.TOOL && !it.toolName.isNullOrBlank() }
        .groupBy { it.toolName!! }
        .map { (name, items) ->
            val durs = items.mapNotNull { it.durationMs }
            val total = durs.sum()
            DshToolTimingRow(
                toolName = name,
                callCount = items.size,
                errorCount = items.count { it.isError },
                totalDurationMs = total,
                avgDurationMs = if (durs.isNotEmpty()) total / durs.size else 0L,
                maxDurationMs = durs.maxOrNull() ?: 0L
            )
        }
        .sortedByDescending { it.totalDurationMs }

    val ttfts = records.mapNotNull { it.ttftMs }
    val tpsList = records.mapNotNull { it.decodeTokPerSec }

    return DshTrajectorySnapshot(
        records = records,
        turnLedger = turnLedger,
        toolLedger = toolLedger,
        totalModelDurationMs = turnLedger.sumOf { it.modelDurationMs },
        totalToolDurationMs = turnLedger.sumOf { it.toolDurationMs },
        avgTtftMs = if (ttfts.isNotEmpty()) ttfts.sum() / ttfts.size else null,
        avgDecodeTokPerSec = if (tpsList.isNotEmpty()) tpsList.average() else null,
        totalInputTokens = turnLedger.sumOf { it.inputTokens },
        totalCacheReadTokens = turnLedger.sumOf { it.cacheReadTokens },
        totalOutputTokens = turnLedger.sumOf { it.outputTokens },
        totalReasoningTokens = turnLedger.sumOf { it.reasoningTokens }
    )
}
