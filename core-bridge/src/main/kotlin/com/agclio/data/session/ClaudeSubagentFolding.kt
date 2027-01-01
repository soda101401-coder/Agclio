package com.agclio.data.session

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private data class ClaudeChildActivityDigest(
    val toolCount: Int = 0,
    val lastToolName: String? = null,
    val lastTextSnippet: String? = null,
    val latestTimestampMs: Long = 0L,
) {
    fun toSummaryLine(): String {
        val parts = buildList {
            if (toolCount > 0) {
                val latest = lastToolName?.takeIf { it.isNotBlank() }
                if (latest != null) add("$toolCount 次子工具 · 最近: $latest")
                else add("$toolCount 次子工具")
            }
            lastTextSnippet?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        return parts.joinToString(" · ")
    }
}

private fun JsonElement.parentToolUseId(): String? {
    val obj = this as? JsonObject ?: return null
    val raw = (obj["parent_tool_use_id"] ?: obj["parentToolUseId"]) as? JsonPrimitive
    return raw?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

private fun SessionMessage.claudeParentToolUseId(): String? {
    meta.parentToolUseId()?.let { return it }
    if (toolCalls.isEmpty()) return null
    val ids = toolCalls.mapNotNull { it.meta.parentToolUseId() }.distinct()
    return if (ids.size == 1 && toolCalls.all { it.meta.parentToolUseId() == ids[0] }) ids[0] else null
}

private fun StructuredBlock.SubagentActivity.matchesParentToolId(parentToolUseId: String): Boolean {
    if (nativeEventId == parentToolUseId) return true
    if (id == parentToolUseId || id.endsWith(":$parentToolUseId")) return true
    return false
}

/**
 * Folds Claude Code child subagent messages carrying `parent_tool_use_id` into their owning
 * parent [StructuredBlock.SubagentActivity] card and suppresses scattered child rows from the
 * main timeline. Orphaned child messages without a matching parent card are preserved.
 */
internal fun foldClaudeSubagentMessages(
    rawMessages: List<SessionMessage>,
    projected: List<ChatMessage>,
    provider: ProviderId,
): List<ChatMessage> {
    if (provider != ProviderId.CLAUDE || rawMessages.size != projected.size || rawMessages.isEmpty()) {
        return projected
    }
    val rustTagged = rawMessages.any { msg ->
        ((msg.meta as? JsonObject)?.get("foldedIntoParentToolId") as? JsonPrimitive)
            ?.contentOrNull?.isNotBlank() == true
    }
    if (rustTagged) {
        return projected.filterIndexed { i, _ ->
            ((rawMessages[i].meta as? JsonObject)?.get("foldedIntoParentToolId") as? JsonPrimitive)
                ?.contentOrNull.isNullOrBlank()
        }
    }
    val parentIds = HashSet<String>()
    for (msg in projected) {
        for (block in msg.structuredBlocks) {
            if (block is StructuredBlock.SubagentActivity) {
                block.nativeEventId?.trim()?.takeIf { it.isNotEmpty() }?.let(parentIds::add)
                parentIds.add(block.id)
            }
        }
    }
    if (parentIds.isEmpty()) return projected

    val digests = LinkedHashMap<String, ClaudeChildActivityDigest>()
    val foldedIndices = HashSet<Int>()
    for (i in rawMessages.indices) {
        val raw = rawMessages[i]
        val parentId = raw.claudeParentToolUseId() ?: continue
        val hasOwner = parentId in parentIds || parentIds.any { it.endsWith(":$parentId") }
        if (!hasOwner) continue
        foldedIndices.add(i)
        val prev = digests[parentId] ?: ClaudeChildActivityDigest()
        val lastTool = raw.toolCalls.lastOrNull()?.name?.trim()?.takeIf { it.isNotEmpty() }
        val snippet = raw.text.trim()
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(120)
        digests[parentId] = prev.copy(
            toolCount = prev.toolCount + raw.toolCalls.size,
            lastToolName = lastTool ?: prev.lastToolName,
            lastTextSnippet = snippet ?: prev.lastTextSnippet,
            latestTimestampMs = maxOf(prev.latestTimestampMs, raw.updatedAtMs),
        )
    }
    if (foldedIndices.isEmpty()) return projected

    val result = ArrayList<ChatMessage>(projected.size - foldedIndices.size)
    for (i in projected.indices) {
        if (i in foldedIndices) continue
        val msg = projected[i]
        val hasMatchingBlock = msg.structuredBlocks.any { block ->
            block is StructuredBlock.SubagentActivity &&
                digests.keys.any { block.matchesParentToolId(it) }
        }
        if (!hasMatchingBlock) {
            result.add(msg)
            continue
        }
        val updatedBlocks = msg.structuredBlocks.map { block ->
            if (block !is StructuredBlock.SubagentActivity) return@map block
            val digest = digests.entries.firstOrNull { (pid, _) -> block.matchesParentToolId(pid) }?.value
                ?: return@map block
            val summaryLine = digest.toSummaryLine()
            val shouldUpdateSummary = summaryLine.isNotBlank() &&
                (block.resultSummary.isBlank() || block.status == ExecutionState.RUNNING)
            block.copy(
                timestampMs = maxOf(block.timestampMs, digest.latestTimestampMs),
                resultSummary = if (shouldUpdateSummary) summaryLine else block.resultSummary,
            )
        }
        result.add(msg.copy(structuredBlocks = updatedBlocks))
    }
    return result
}
