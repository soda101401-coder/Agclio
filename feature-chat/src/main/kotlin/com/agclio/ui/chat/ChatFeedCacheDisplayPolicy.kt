package com.agclio.ui.chat

import com.agclio.domain.model.CanonicalFileDiffEntry
import com.agclio.domain.model.CanonicalOperationCount
import com.agclio.domain.model.CanonicalTurnFeedSummary
import com.agclio.domain.model.ChatDisplayMode
import com.agclio.domain.model.ChatDisplayPolicy
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.OperationSummaryCount
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolSemanticCategory
import com.agclio.domain.model.ToolType
import com.agclio.domain.model.toSemanticCategory
import com.agclio.ui.components.MarkdownBlock

/**
 * Applies the user's [ChatDisplayPolicy] (Concise / Standard / Detailed + independent toggles)
 * and semantic per-turn step folding to [items], without mutating raw session data.
 *
 * Always preserves:
 * - User messages, final answers, uncertain text (`isIntermediate == false`), deliverables (`ArtifactDelivery`),
 *   errors, pending approvals, pending questions, and active streaming turns.
 */
internal fun applyDisplayPolicyAndFolding(
    items: List<ChatFeedItem>,
    policy: ChatDisplayPolicy,
    expandedKeys: Set<String>,
    foldMinimum: Int = 1,
    turnSummaries: Map<String, CanonicalTurnFeedSummary?> = emptyMap(),
): List<ChatFeedItem> {
    // Apply the independent visibility preferences in every mode; critical and
    // currently active operations remain accessible.
    val concise = policy.mode == ChatDisplayMode.CONCISE
    val filtered = buildList(items.size) {
        for (item in items) {
            when (item) {
                is ChatFeedItem.AssistantThinking -> {
                    if (policy.showThinking) add(item)
                }
                is ChatFeedItem.AssistantBlock -> {
                    when (val b = item.block) {
                        is MarkdownBlock.AgentThought -> {
                            if (policy.showThinking) add(item)
                        }
                        is MarkdownBlock.AgentTool -> {
                            val t = b.toolCall
                            val process = t.isRoutineProcess()
                            val active = ExecutionState.fromLegacyStatus(t.status).isActive
                            if (!process || active || policy.showToolCalls) {
                                val adjusted = if (!policy.showToolResults && process &&
                                    t.output.isNotEmpty() && t.toolType != ToolType.SYSTEM_NOTIFICATION &&
                                    t.toolType != ToolType.EDIT_FILE && t.name != "system_notice") {
                                    item.copy(block = b.copy(toolCall = t.copy(output = "")))
                                } else item
                                add(adjusted)
                            }
                        }
                        else -> {
                            if (!item.isIntermediate || policy.showIntermediateText ||
                                b is MarkdownBlock.AgentError) add(item)
                        }
                    }
                }
                is ChatFeedItem.Structured -> {
                    val sb = item.block
                    when (sb) {
                        is StructuredBlock.FileDiff, is StructuredBlock.SubagentActivity,
                        is StructuredBlock.PlanProgress -> {
                            if (!item.isFoldableStep() || sb.status.isActive || sb.status == ExecutionState.FAILED || policy.showToolCalls) {
                                val visible = if (policy.showToolResults || !item.isFoldableStep() || sb.status == ExecutionState.FAILED) sb else when (sb) {
                                    is StructuredBlock.SubagentActivity -> sb.copy(resultSummary = "")
                                    else -> sb
                                }
                                add(item.copy(block = visible))
                            }
                        }
                        is StructuredBlock.CompactionEvent, is StructuredBlock.ModelSwitchEvent -> {
                            if (!item.isFoldableStep() || sb.status.isActive || sb.status == ExecutionState.FAILED || policy.showToolCalls) add(item)
                        }
                        else -> add(item)
                    }
                }
                else -> add(item)
            }
        }
    }
    val mergedRaw = mergeTurnFileDiffsInFeed(
        items = filtered,
        emitCompletedTurnSummary = policy.mode != ChatDisplayMode.DETAILED,
        turnSummaries = turnSummaries,
    )
    val mergedDiffs = if (policy.showToolResults) mergedRaw else mergedRaw.map { item ->
        val assistant = item as? ChatFeedItem.AssistantBlock
        val b = assistant?.block as? MarkdownBlock.AgentTool
        val t = b?.toolCall
        if (assistant != null && t != null && t.toolType == ToolType.EDIT_FILE && t.isRoutineProcess() && t.output.isNotEmpty()) {
            assistant.copy(block = b.copy(toolCall = t.copy(output = "")))
        } else item
    }
    if (policy.mode == ChatDisplayMode.DETAILED) return mergedDiffs
    // The display mode owns whether records fold. Legacy zero/unset thresholds
    // must not silently disable STANDARD; DETAILED is the explicit opt-out.
    return foldCompletedTools(
        items = mergedDiffs,
        expandedKeys = expandedKeys,
        minimum = if (concise) 1 else foldMinimum.coerceAtLeast(1),
        omitPureThinking = concise,
        turnSummaries = turnSummaries,
        useRustSummary = policy.showToolCalls && policy.showThinking,
    )
}

/** Provider message IDs are fragments, not turns. Anchor each assistant turn's
 * execution disclosure deterministically at the top of the turn (immediately after
 * the turn boundary) so narration, approvals, questions, inline media, and errors
 * stay in order without teleporting or splitting/merging the capsule mid-turn. */
private inline fun forEachFoldRun(
    items: List<ChatFeedItem>,
    minimum: Int,
    omitPureThinking: Boolean = false,
    onPlain: (List<ChatFeedItem>) -> Unit,
    onGroup: (String, List<ChatFeedItem>) -> Unit
) {
    var start = 0
    while (start < items.size) {
        if (items[start].isTurnBoundary()) {
            onPlain(items.subList(start, start + 1))
            start++
            continue
        }
        val anchor = (items.getOrNull(start - 1) as? ChatFeedItem.User)
            ?.takeUnless { it.message.isSupplement }
            ?.key
        var end = start
        var firstStep = -1
        val records = mutableListOf<ChatFeedItem>()
        while (end < items.size && !items[end].isTurnBoundary()) {
            val item = items[end]
            if (item.isExecutionStep()) {
                if (firstStep < 0) firstStep = end
                records.add(item)
            }
            end++
        }
        val isCurrentTurn = (end until items.size).none { idx ->
            val candidate = items[idx]
            candidate is ChatFeedItem.User && !candidate.message.isSupplement
        }
        val pureThinking = records.isNotEmpty() && records.all { it.isThinkingStep() }
        val singleThought = records.singleOrNull() as? ChatFeedItem.AssistantThinking
        if (!omitPureThinking && singleThought != null) {
            // The same turn anchor follows this disclosure into a mixed execution group
            // if a tool arrives, without swapping past prose or restarting the live entrance.
            onPlain(listOf(singleThought.copy(turnAnchorKey = anchor ?: singleThought.key)))
            emitNonExecutionItems(items, start, end, onPlain)
        } else if (pureThinking && records.none { it.isLiveProcess() } && (omitPureThinking || records.size < 2)) {
            if (omitPureThinking) {
                emitNonExecutionItems(items, start, end, onPlain)
            } else {
                onPlain(items.subList(start, end))
            }
        } else if (records.isNotEmpty() && (records.size >= minimum || records.any { it.isLiveProcess() || it.isSystemNotice() })) {
            val absorbed = mutableListOf<ChatFeedItem>()
            for (index in start until end) {
                val item = items[index]
                if (item.isExecutionStep() || item.isFoldableTurnArtifact(isCurrentTurn)) {
                    absorbed.add(item)
                }
            }
            onGroup(anchor ?: items[firstStep].key, absorbed)
            emitNonExecutionItems(items, start, end, onPlain, includeTurnArtifacts = true, isCurrentTurn = isCurrentTurn)
        } else {
            onPlain(items.subList(start, end))
        }
        start = end
    }
}

private fun ChatFeedItem.isExecutionError(): Boolean = when (this) {
    is ChatFeedItem.AssistantBlock -> block is MarkdownBlock.AgentError
    is ChatFeedItem.Structured -> block is StructuredBlock.ErrorDetail
    else -> false
}

private fun ChatFeedItem.isFoldableTurnArtifact(isCurrentTurn: Boolean): Boolean =
    isExecutionError() ||
        (!isCurrentTurn && this is ChatFeedItem.Structured && block is StructuredBlock.PlanProgress)

private inline fun emitNonExecutionItems(
    items: List<ChatFeedItem>,
    start: Int,
    end: Int,
    onPlain: (List<ChatFeedItem>) -> Unit,
    includeTurnArtifacts: Boolean = false,
    isCurrentTurn: Boolean = false,
) {
    var plainStart = start
    for (index in start until end) {
        val item = items[index]
        val folded = item.isExecutionStep() || (includeTurnArtifacts && item.isFoldableTurnArtifact(isCurrentTurn))
        if (!folded) continue
        if (plainStart < index) onPlain(items.subList(plainStart, index))
        plainStart = index + 1
    }
    if (plainStart < end) onPlain(items.subList(plainStart, end))
}

/** Turn-level boundaries that separate distinct assistant turns. Mid-turn approvals,
 * questions, inline media tools, and errors stay in-place in the turn body without
 * splitting the turn's single execution capsule. */
internal fun ChatFeedItem.isTurnBoundary(): Boolean = when (this) {
    is ChatFeedItem.User -> !message.isSupplement
    is ChatFeedItem.Summary, is ChatFeedItem.Divider -> true
    else -> false
}

/** Retain the original event records in the disclosure, including while collapsed. */
private fun ChatFeedItem.sourceMessageIdOrNull(): String? = when (this) {
    is ChatFeedItem.User -> message.id
    is ChatFeedItem.AssistantBlock -> messageId
    is ChatFeedItem.AssistantThinking -> messageId
    is ChatFeedItem.Structured -> messageId
    is ChatFeedItem.AssistantFooter -> message.id
    is ChatFeedItem.StreamingMessage -> message.id
    else -> null
}

private fun resolveTurnSummary(
    items: List<ChatFeedItem>,
    start: Int,
    end: Int,
    turnSummaries: Map<String, CanonicalTurnFeedSummary?>,
): CanonicalTurnFeedSummary? {
    if (turnSummaries.isEmpty()) return null
    val first = items.getOrNull(start)
    if (first is ChatFeedItem.User && !first.message.isSupplement) {
        turnSummaries[first.key]?.let { return it }
    }
    val prev = items.getOrNull(start - 1)
    if (prev is ChatFeedItem.User && !prev.message.isSupplement) {
        turnSummaries[prev.key]?.let { return it }
    }
    for (i in start until end) {
        val mid = items[i].sourceMessageIdOrNull() ?: continue
        turnSummaries[mid]?.let { return it }
    }
    return null
}

/** A null value is a current Rust wire receipt for a row without an execution turn.
 * Absence from the index alone denotes an older remote or non-Rust transcript. */
private fun hasAuthoritativeTurnDiffProjection(
    items: List<ChatFeedItem>,
    start: Int,
    end: Int,
    turnSummaries: Map<String, CanonicalTurnFeedSummary?>,
): Boolean {
    fun marker(key: String): Boolean = key in turnSummaries &&
        (turnSummaries[key]?.diffProjectionComplete != false)
    val previous = items.getOrNull(start - 1) as? ChatFeedItem.User
    if (previous != null && !previous.message.isSupplement && marker(previous.key)) return true
    for (i in start until end) {
        val item = items[i]
        if (item is ChatFeedItem.User && !item.message.isSupplement && marker(item.key)) return true
        if (item.sourceMessageIdOrNull()?.let(::marker) == true) return true
    }
    return false
}

private fun resolveTurnSummaryForSlice(
    firstKey: String,
    slice: List<ChatFeedItem>,
    turnSummaries: Map<String, CanonicalTurnFeedSummary?>,
): CanonicalTurnFeedSummary? {
    if (turnSummaries.isEmpty()) return null
    turnSummaries[firstKey]?.let { return it }
    for (item in slice) {
        val mid = item.sourceMessageIdOrNull() ?: continue
        turnSummaries[mid]?.let { return it }
    }
    return null
}

internal fun foldCompletedTools(
    items: List<ChatFeedItem>,
    expandedKeys: Set<String>,
    minimum: Int,
    omitPureThinking: Boolean = false,
    turnSummaries: Map<String, CanonicalTurnFeedSummary?> = emptyMap(),
    useRustSummary: Boolean = false,
): List<ChatFeedItem> = buildList {
    forEachFoldRun(items, minimum, omitPureThinking = omitPureThinking, onPlain = { addAll(it) }) { firstKey, slice ->
        val completed = slice.filterNot { it.isLiveProcess() }
        val rustSummary = if (useRustSummary) resolveTurnSummaryForSlice(firstKey, slice, turnSummaries) else null
        val rustCategories = rustSummary?.categoryCounts?.mapNotNull(CanonicalOperationCount::toOperationSummaryCount)
        // A present canonical category list, including empty, describes native operations.
        // Custom visibility is handled from the already typed visible records instead.
        val useRustCategories = rustSummary != null
        val group = ChatFeedItem.CompletedTools(
            firstBlockKey = firstKey,
            count = completed.size,
            expanded = firstKey in expandedKeys,
            categoryCounts = if (useRustCategories) rustCategories.orEmpty() else summarizeCategories(completed),
            isRunning = slice.any { it.isLiveProcess() },
            thinkingCount = rustSummary?.thinkingCount ?: completed.count { it.isThinkingStep() },
            noticeCount = rustSummary?.noticeCount ?: completed.count { it.isSystemNotice() },
            failureCount = if (rustSummary != null) {
                maxOf(rustSummary.failureCount, completed.count { it.isExecutionError() })
            } else {
                completed.count { it.isFailedExecutionRecord() }
            },
            records = slice.toList()
        )
        add(group)
    }
}

internal fun ChatFeedItem.isExecutionStep(): Boolean = when (this) {
    is ChatFeedItem.AssistantThinking -> true
    is ChatFeedItem.AssistantBlock -> block is MarkdownBlock.AgentThought ||
        (block as? MarkdownBlock.AgentTool)?.toolCall?.isGroupableProcess() == true
    is ChatFeedItem.Structured -> isFoldableStep()
    else -> false
}

private fun summarizeCategories(items: List<ChatFeedItem>): List<OperationSummaryCount> {
    val hasEditTool = items.any { item ->
        when (item) {
            is ChatFeedItem.AssistantBlock ->
                (item.block as? MarkdownBlock.AgentTool)?.toolCall?.toolType == ToolType.EDIT_FILE
            is ChatFeedItem.Structured ->
                (item.block as? StructuredBlock.ToolExecution)?.category == ToolSemanticCategory.EDIT_FILE
            else -> false
        }
    }
    val counts = LinkedHashMap<ToolSemanticCategory, Int>()
    for (item in items) {
        if (item.isThinkingStep() || item.isSystemNotice()) continue
        val cat = when (item) {
            is ChatFeedItem.AssistantBlock -> {
                val tool = (item.block as? MarkdownBlock.AgentTool)?.toolCall ?: continue
                tool.toolType.toSemanticCategory(tool.name, tool.command)
            }
            is ChatFeedItem.Structured -> when (val block = item.block) {
                is StructuredBlock.ToolExecution -> block.category
                is StructuredBlock.FileDiff -> {
                    if (block.id.startsWith("tool_diff_") || hasEditTool) continue
                    ToolSemanticCategory.EDIT_FILE
                }
                is StructuredBlock.SubagentActivity -> ToolSemanticCategory.SUBAGENT
                else -> continue
            }
            else -> continue
        }
        counts[cat] = (counts[cat] ?: 0) + 1
    }
    return counts.entries.map { OperationSummaryCount(it.key, it.value) }
}

private fun ToolCall.hasInlineMediaOrPrompt(): Boolean {
    if (questionnaire != null || toolType == ToolType.ASK_CHOICE || toolType == ToolType.GENERATE_IMAGE) return true
    val start = output.indexOfFirst { !it.isWhitespace() }
    return start >= 0 && (output.startsWith("data:image/", start, ignoreCase = true) ||
        output.startsWith("file://", start, ignoreCase = true))
}

private fun ToolCall.isRoutineProcess(): Boolean {
    val state = ExecutionState.fromLegacyStatus(status)
    return (state == ExecutionState.SUCCESS || state == ExecutionState.RUNNING || state == ExecutionState.QUEUED ||
        state == ExecutionState.UNKNOWN) &&
        (exitCode == null || exitCode == 0) &&
        !hasInlineMediaOrPrompt()
}

/** Failed tool operations remain visible through the group even when routine tools are hidden. */
private fun ToolCall.isFailedOperation(): Boolean {
    val state = ExecutionState.fromLegacyStatus(status)
    return state == ExecutionState.FAILED ||
        ((state == ExecutionState.SUCCESS || state == ExecutionState.UNKNOWN) && exitCode != null && exitCode != 0)
}

/**
 * Every non-interactive, non-media tool call folds into the turn's execution capsule —
 * including canceled, terminated, rejected, failed, and unmapped/unknown legacy statuses —
 * so interrupted or non-standard runs never fall back to flat unfolded cards.
 */
private fun ToolCall.isGroupableProcess(): Boolean {
    if (hasInlineMediaOrPrompt()) return false
    val state = ExecutionState.fromLegacyStatus(status)
    if (state == ExecutionState.WAITING_APPROVAL || state == ExecutionState.WAITING_INPUT) return false
    if (toolType == ToolType.SYSTEM_NOTIFICATION || name == "system_notice") {
        return state != ExecutionState.UNKNOWN && isRoutineProcess()
    }
    if (isRoutineProcess()) return true
    return isFailedOperation() ||
        state == ExecutionState.CANCELED ||
        state == ExecutionState.TERMINATED ||
        state == ExecutionState.REJECTED
}

private fun ChatFeedItem.isThinkingStep(): Boolean =
    this is ChatFeedItem.AssistantThinking || (this is ChatFeedItem.AssistantBlock && block is MarkdownBlock.AgentThought)

internal fun ChatFeedItem.isSystemNotice(): Boolean {
    val tool = ((this as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.AgentTool)?.toolCall ?: return false
    return tool.toolType == ToolType.SYSTEM_NOTIFICATION || tool.name == "system_notice"
}

internal fun ChatFeedItem.isLiveProcess(): Boolean = when (this) {
    is ChatFeedItem.AssistantThinking -> isStreaming
    is ChatFeedItem.AssistantBlock -> when (val b = block) {
        is MarkdownBlock.AgentThought -> b.isStreaming
        is MarkdownBlock.AgentTool -> ExecutionState.fromLegacyStatus(b.toolCall.status).isActive
        else -> false
    }
    is ChatFeedItem.Structured -> block !is StructuredBlock.PlanProgress && block.status.isActive
    else -> false
}

private fun ChatFeedItem.Structured.isFoldableStep(): Boolean = when (block) {
    is StructuredBlock.FileDiff,
    is StructuredBlock.CompactionEvent,
    is StructuredBlock.ModelSwitchEvent,
    is StructuredBlock.RawEventFallback,
    is StructuredBlock.SubagentActivity ->
        block.status != ExecutionState.WAITING_APPROVAL && block.status != ExecutionState.WAITING_INPUT
    else -> false
}

/** Merges [StructuredBlock.FileDiff] blocks (and edit-file tool calls when no native diff covers them)
 * within the same user turn. Keeps a merged record at the turn's execution position, and when
 * [emitCompletedTurnSummary] is true and the turn
 * has finished with an [ChatFeedItem.AssistantFooter], also emits a [ChatFeedItem.TurnDiffSummary] right
 * before the trailing footer as the final turn total. */
internal fun mergeTurnFileDiffsInFeed(
    items: List<ChatFeedItem>,
    emitCompletedTurnSummary: Boolean = false,
    turnSummaries: Map<String, CanonicalTurnFeedSummary?> = emptyMap(),
): List<ChatFeedItem> {
    val hasAnyDiffOrEdit = items.any { item ->
        (item is ChatFeedItem.Structured && item.block is StructuredBlock.FileDiff) ||
            (item is ChatFeedItem.AssistantBlock && (item.block as? MarkdownBlock.AgentTool)?.toolCall?.toolType == ToolType.EDIT_FILE)
    }
    if (!hasAnyDiffOrEdit) return items
    val out = ArrayList<ChatFeedItem>(items.size)
    var index = 0
    while (index < items.size) {
        var end = index
        val diffIndices = mutableListOf<Int>()
        val editToolItems = mutableListOf<Pair<ChatFeedItem.AssistantBlock, ToolCall>>()
        while (end < items.size) {
            val item = items[end]
            if (end > index && item.isTurnBoundary()) break
            if (item is ChatFeedItem.Structured && item.block is StructuredBlock.FileDiff) {
                diffIndices.add(end)
            } else if (item is ChatFeedItem.AssistantBlock) {
                val tool = (item.block as? MarkdownBlock.AgentTool)?.toolCall
                if (tool != null && tool.toolType == ToolType.EDIT_FILE) {
                    editToolItems.add(item to tool)
                }
            }
            end++
        }
        val rustSummary = resolveTurnSummary(items, index, end, turnSummaries)
        val rustMergedDiffs = rustSummary?.mergedFileDiffs?.takeIf { it.isNotEmpty() }
        val authoritative = rustSummary?.diffProjectionComplete == true ||
            (rustSummary == null && hasAuthoritativeTurnDiffProjection(items, index, end, turnSummaries))
        val summaryItem: ChatFeedItem? = if (rustMergedDiffs != null && (diffIndices.isNotEmpty() || editToolItems.isNotEmpty())) {
            val mergedEntries = rustMergedDiffs.map(CanonicalFileDiffEntry::toFileDiffEntry)
            val rustStatus = rustSummary.diffStatus?.let(ExecutionState::fromLegacyStatus) ?: ExecutionState.SUCCESS
            if (diffIndices.isNotEmpty()) {
                val firstItem = items[diffIndices.first()] as ChatFeedItem.Structured
                val firstBlock = firstItem.block as StructuredBlock.FileDiff
                val lastBlock = (items[diffIndices.last()] as ChatFeedItem.Structured).block as StructuredBlock.FileDiff
                if (diffIndices.size == 1 && editToolItems.isEmpty() && firstBlock.entries == mergedEntries &&
                    firstBlock.status == rustStatus) {
                    firstItem
                } else {
                    firstItem.copy(
                        block = StructuredBlock.FileDiff(
                            id = "merged_diff_${firstBlock.id}",
                            sequence = firstBlock.sequence,
                            timestampMs = lastBlock.timestampMs,
                            status = rustStatus,
                            entries = mergedEntries,
                            summary = "代码改动 · ${mergedEntries.size} 个文件"
                        )
                    )
                }
            } else {
                val (firstToolItem, firstTool) = editToolItems.first()
                ChatFeedItem.Structured(
                    messageId = firstToolItem.messageId,
                    block = StructuredBlock.FileDiff(
                        id = "tool_diff_${firstToolItem.messageId}_${firstTool.id}",
                        sequence = firstToolItem.blockIndex,
                        status = rustStatus,
                        entries = mergedEntries,
                        summary = "代码改动 · ${mergedEntries.size} 个文件"
                    )
                )
            }
        } else if (authoritative) {
            // The embedded Rust protocol owns the entire turn diff, including empty.
            // A missing summary is not a licence to re-interpret provider tool JSON.
            null
        } else {
            // Only historical/non-Rust or an explicitly older remote protocol lacks
            // the current Rust receipt. It still needs its original display semantics.
            val toolDiffEntries = editToolItems.flatMap { (item, tool) ->
                editToolDiffEntries(tool).map { entry -> Triple(item, tool, entry) }
            }
            if (diffIndices.isEmpty() && toolDiffEntries.isEmpty()) {
                null
            } else if (diffIndices.size == 1 && toolDiffEntries.isEmpty()) {
                items[diffIndices.single()]
            } else {
                val diffPairs = diffIndices.map { i ->
                    val structured = items[i] as ChatFeedItem.Structured
                    structured to (structured.block as StructuredBlock.FileDiff)
                }
                val grouped = LinkedHashMap<String, MutableList<com.agclio.domain.model.FileDiffEntry>>()
                val nativePaths = HashSet<String>()
                diffPairs.forEach { (_, diff) ->
                    diff.entries.forEach { entry ->
                        val key = entry.path.trim().ifBlank { "未命名文件" }
                        nativePaths.add(key)
                        grouped.getOrPut(key) { mutableListOf() }.add(entry)
                    }
                }
                toolDiffEntries.forEach { (_, _, entry) ->
                    val key = entry.path.trim().ifBlank { "未命名文件" }
                    if (key !in nativePaths) {
                        grouped.getOrPut(key) { mutableListOf() }.add(entry)
                    }
                }
                val mergedEntries = mergeGroupedFileDiffEntries(grouped)
                if (diffPairs.isNotEmpty()) {
                    val firstItem = diffPairs.first().first
                    val firstBlock = diffPairs.first().second
                    val lastBlock = diffPairs.last().second
                    val mergedStatus = when {
                        diffPairs.any { it.second.status.isActive } ||
                            toolDiffEntries.any { ExecutionState.fromLegacyStatus(it.second.status).isActive } -> ExecutionState.RUNNING
                        diffPairs.any { it.second.status == ExecutionState.FAILED } ||
                            toolDiffEntries.any { ExecutionState.fromLegacyStatus(it.second.status) == ExecutionState.FAILED } -> ExecutionState.FAILED
                        else -> lastBlock.status
                    }
                    firstItem.copy(
                        block = StructuredBlock.FileDiff(
                            id = "merged_diff_${firstBlock.id}",
                            sequence = firstBlock.sequence,
                            timestampMs = lastBlock.timestampMs,
                            status = mergedStatus,
                            entries = mergedEntries,
                            summary = "代码改动 · ${mergedEntries.size} 个文件"
                        )
                    )
                } else {
                    val firstToolItem = toolDiffEntries.first().first
                    val mergedStatus = when {
                        toolDiffEntries.any { ExecutionState.fromLegacyStatus(it.second.status).isActive } -> ExecutionState.RUNNING
                        toolDiffEntries.any { ExecutionState.fromLegacyStatus(it.second.status) == ExecutionState.FAILED } -> ExecutionState.FAILED
                        else -> ExecutionState.SUCCESS
                    }
                    ChatFeedItem.Structured(
                        messageId = firstToolItem.messageId,
                        block = StructuredBlock.FileDiff(
                            id = "tool_diff_${firstToolItem.messageId}_${toolDiffEntries.first().second.id}",
                            sequence = firstToolItem.blockIndex,
                            status = mergedStatus,
                            entries = mergedEntries,
                            summary = "代码改动 · ${mergedEntries.size} 个文件"
                        )
                    )
                }
            }
        }
        if (summaryItem == null) {
            for (i in index until end) {
                if (!authoritative || i !in diffIndices) out.add(items[i])
            }
        } else {
            val diffIndexSet = diffIndices.toHashSet()
            val firstEditIdx = (index until end).firstOrNull { i ->
                val it = items[i]
                it is ChatFeedItem.AssistantBlock &&
                    (it.block as? MarkdownBlock.AgentTool)?.toolCall?.toolType == ToolType.EDIT_FILE
            }
            var footerStart = end
            while (footerStart > index && items[footerStart - 1] is ChatFeedItem.AssistantFooter) footerStart--
            val hasTrailingFooter = footerStart < end
            val summaryStructured = summaryItem as? ChatFeedItem.Structured
            val summaryBlock = summaryStructured?.block as? StructuredBlock.FileDiff
            val turnIsActive = (index until end).any { i ->
                val it = items[i]
                it.isLiveProcess() ||
                    it is ChatFeedItem.StreamingMessage ||
                    it is ChatFeedItem.AssistantTyping ||
                    (it is ChatFeedItem.Structured && (
                        it.block.status == ExecutionState.WAITING_APPROVAL ||
                            it.block.status == ExecutionState.WAITING_INPUT
                        ))
            }
            val shouldEmitBottomSummary = emitCompletedTurnSummary &&
                !turnIsActive &&
                hasTrailingFooter &&
                summaryBlock != null &&
                summaryBlock.entries.isNotEmpty() &&
                summaryBlock.status != ExecutionState.WAITING_APPROVAL &&
                summaryBlock.status != ExecutionState.WAITING_INPUT
            val insertPos = diffIndices.firstOrNull() ?: firstEditIdx ?: footerStart
            for (i in index until insertPos) {
                if (i !in diffIndexSet) out.add(items[i])
            }
            out.add(summaryItem)
            for (i in insertPos until end) {
                if (shouldEmitBottomSummary && i == footerStart && summaryStructured != null && summaryBlock != null) {
                    out.add(ChatFeedItem.TurnDiffSummary(summaryStructured.messageId, summaryBlock))
                }
                if (i !in diffIndexSet) out.add(items[i])
            }
        }
        index = end
    }
    return out
}

internal fun ChatFeedItem.isFailedExecutionRecord(): Boolean = when (this) {
    is ChatFeedItem.AssistantBlock -> block is MarkdownBlock.AgentError ||
        (block as? MarkdownBlock.AgentTool)?.toolCall?.isFailedOperation() == true
    is ChatFeedItem.Structured -> block is StructuredBlock.ErrorDetail || block.status == ExecutionState.FAILED
    else -> false
}

/**
 * Session-scoped plan projection for the composer capsule:
 * prefers the current turn's plan (including explicit empty-plan clears), and otherwise
 * retains the latest unfinished plan across follow-up turns until all tasks complete.
 */
internal fun legacyActiveSessionPlan(messages: List<ChatMessage>): StructuredBlock.PlanProgress? {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (start >= 0) {
        val currentTurnLatest = messages.subList(start + 1, messages.size).asReversed().firstNotNullOfOrNull { message ->
            message.structuredBlocks.lastOrNull { it is StructuredBlock.PlanProgress } as? StructuredBlock.PlanProgress
        }
        if (currentTurnLatest != null) {
            return currentTurnLatest.takeIf { it.steps.isNotEmpty() || it.markdownSummary.isNotBlank() }
        }
    }
    // The tail was already checked above. Include the boundary message in the historical fallback.
    val history = if (start < 0) messages else messages.subList(0, start + 1)
    val sessionLatest = history.asReversed().firstNotNullOfOrNull { message ->
        message.structuredBlocks.lastOrNull { it is StructuredBlock.PlanProgress } as? StructuredBlock.PlanProgress
    } ?: return null
    if (sessionLatest.steps.isEmpty()) return null
    return sessionLatest.takeIf { plan ->
        plan.steps.any { it.executionState != ExecutionState.SUCCESS }
    }
}

/**
 * Current-turn deduplicated subagent projection for the top Dynamic Island and composer status card.
 * Only inspects the active user turn so completed subagents from earlier turns never haunt the header.
 */
internal fun legacyActiveSessionSubagents(messages: List<ChatMessage>): List<StructuredBlock.SubagentActivity> {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (start < 0) return emptyList()
    val ordered = ArrayList<StructuredBlock.SubagentActivity>()
    val indexByKey = HashMap<String, Int>()
    for (message in messages.subList(start + 1, messages.size)) {
        for (entry in message.structuredBlocks) {
            val block = entry as? StructuredBlock.SubagentActivity ?: continue
            val childKey = block.childConversationId?.trim()?.takeIf { it.isNotEmpty() }?.let { "child:$it" }
            val nativeKey = block.nativeEventId?.trim()?.takeIf { it.isNotEmpty() }?.let { "event:$it" }
            val parentKey = block.parentTaskId?.trim()?.takeIf { it.isNotEmpty() }?.let { "parent:$it" }
            val candidateKeys = listOfNotNull(childKey, nativeKey, parentKey, "id:${block.id}")
            val idx = candidateKeys.firstNotNullOfOrNull { indexByKey[it] }
            if (idx == null) {
                val newIdx = ordered.size
                candidateKeys.forEach { indexByKey[it] = newIdx }
                ordered.add(block)
            } else {
                candidateKeys.forEach { indexByKey.putIfAbsent(it, idx) }
                val prev = ordered[idx]
                val mergedRole = when {
                    prev.role.isNotBlank() && prev.role != "子智能体" -> prev.role
                    block.role.isNotBlank() && block.role != "子智能体" -> block.role
                    else -> prev.role.ifBlank { block.role }
                }
                val mergedStatus = when {
                    block.status == ExecutionState.UNKNOWN || block.timestampMs < prev.timestampMs -> prev.status
                    else -> block.status
                }
                ordered[idx] = prev.copy(
                    timestampMs = maxOf(prev.timestampMs, block.timestampMs),
                    status = mergedStatus,
                    parentTaskId = prev.parentTaskId?.takeIf { it.isNotBlank() } ?: block.parentTaskId,
                    childConversationId = prev.childConversationId?.takeIf { it.isNotBlank() } ?: block.childConversationId,
                    role = mergedRole,
                    agentType = prev.agentType.takeIf { it.isNotBlank() && it != "codex" } ?: block.agentType.ifBlank { prev.agentType },
                    taskPrompt = prev.taskPrompt.ifBlank { block.taskPrompt },
                    resultSummary = block.resultSummary.ifBlank { prev.resultSummary },
                    durationMs = listOfNotNull(prev.durationMs, block.durationMs).maxOrNull()
                )
            }
        }
    }
    return ordered.ifEmpty { emptyList() }
}

private fun StructuredBlock.SubagentActivity.isHostedLiveInComposer(): Boolean =
    status.isActive ||
        status == ExecutionState.WAITING_APPROVAL ||
        status == ExecutionState.WAITING_INPUT

private fun ChatFeedItem.isCurrentTurnPlanOrLiveSubagent(): Boolean =
    this is ChatFeedItem.Structured && (
        block is StructuredBlock.PlanProgress ||
            (block is StructuredBlock.SubagentActivity && block.isHostedLiveInComposer())
        )

private fun ChatFeedItem.CompletedTools.withoutLiveSubagents(): ChatFeedItem.CompletedTools? {
    if (records.none { it.isCurrentTurnPlanOrLiveSubagent() }) return this
    val remaining = records.filterNot { it.isCurrentTurnPlanOrLiveSubagent() }
    if (remaining.isEmpty()) return null
    val completed = remaining.filterNot { it.isLiveProcess() }
    return copy(
        count = completed.size,
        categoryCounts = summarizeCategories(completed),
        isRunning = remaining.any { it.isLiveProcess() },
        thinkingCount = completed.count { it.isThinkingStep() },
        noticeCount = completed.count { it.isSystemNotice() },
        failureCount = completed.count { it.isFailedExecutionRecord() },
        records = remaining
    )
}

/** The composer owns the current plan and live subagents; older snapshots and settled subagents stay in the feed. */
internal fun withoutCurrentTurnPlans(items: List<ChatFeedItem>): List<ChatFeedItem> {
    val start = items.indexOfLast { it is ChatFeedItem.User && !it.message.isSupplement }
    if (start < 0) return items
    val tail = items.listIterator(start + 1)
    while (tail.hasNext()) {
        val item = tail.next()
        val hitsPlanOrLiveSub = item.isCurrentTurnPlanOrLiveSubagent() ||
            (item is ChatFeedItem.CompletedTools && item.records.any { it.isCurrentTurnPlanOrLiveSubagent() })
        if (!hitsPlanOrLiveSub) continue
        return buildList(items.size) {
            addAll(items.subList(0, tail.previousIndex()))
            if (item is ChatFeedItem.CompletedTools) {
                item.withoutLiveSubagents()?.let(::add)
            }
            while (tail.hasNext()) {
                val next = tail.next()
                when {
                    next.isCurrentTurnPlanOrLiveSubagent() -> Unit
                    next is ChatFeedItem.CompletedTools -> next.withoutLiveSubagents()?.let(::add)
                    else -> add(next)
                }
            }
        }
    }
    return items
}

internal fun mergeGroupedFileDiffEntries(
    grouped: Map<String, List<com.agclio.domain.model.FileDiffEntry>>,
): List<com.agclio.domain.model.FileDiffEntry> = grouped.map { (path, list) ->
    val first = list.first()
    val last = list.last()
    val changeType = when {
        last.changeType == "delete" -> "delete"
        first.changeType == "add" -> "add"
        list.any { it.changeType == "rename" } -> "rename"
        else -> last.changeType.ifBlank { first.changeType }
    }
    val allAdded = list.all { it.addedLines != null }
    val allRemoved = list.all { it.removedLines != null }
    com.agclio.domain.model.FileDiffEntry(
        path = path,
        changeType = changeType,
        addedLines = if (allAdded) list.sumOf { it.addedLines ?: 0 } else null,
        removedLines = if (allRemoved) list.sumOf { it.removedLines ?: 0 } else null,
        oldPath = list.firstNotNullOfOrNull { it.oldPath },
        diffPreview = buildString {
            for (entry in list) {
                val preview = entry.diffPreview
                if (preview.isBlank()) continue
                if (isNotEmpty() && last() != '\n') append('\n')
                append(preview)
            }
        },
    )
}
