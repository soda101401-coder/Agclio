package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.domain.model.ChatDisplayPolicy
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.toSemanticCategory
import ai.antigem.ui.components.MarkdownBlock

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
    foldMinimum: Int = 1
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
                        is StructuredBlock.RawEventFallback -> {
                            if (policy.mode == ChatDisplayMode.DETAILED ||
                                sb.status == ExecutionState.FAILED ||
                                sb.status == ExecutionState.WAITING_APPROVAL ||
                                sb.status == ExecutionState.WAITING_INPUT) add(item)
                        }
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
                            if (!item.isFoldableStep() || sb.status.isActive || policy.showToolCalls) add(item)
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
        emitCompletedTurnSummary = policy.mode != ChatDisplayMode.DETAILED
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
        omitPureThinking = concise
    )
}

/** Provider message IDs are fragments, not turns. Keep narration in order and
 * put a single disclosure at the first step. Never move steps across a prompt,
 * an approval, a question or an error that needs attention. */
private inline fun forEachFoldRun(
    items: List<ChatFeedItem>,
    minimum: Int,
    omitPureThinking: Boolean = false,
    onPlain: (List<ChatFeedItem>) -> Unit,
    onGroup: (String, List<ChatFeedItem>) -> Unit
) {
    var start = 0
    while (start < items.size) {
        val anchor = (items.getOrNull(start - 1) as? ChatFeedItem.User)?.key
        var end = start
        var firstStep = -1
        val records = mutableListOf<ChatFeedItem>()
        while (end < items.size) {
            val item = items[end]
            if (item.isExecutionStep()) {
                if (firstStep < 0) firstStep = end
                records.add(item)
            } else if (item.isExecutionBoundary()) break
            end++
        }
        // In Standard, thought-only runs use the same timeline rows while streaming
        // and after completion. Concise still keeps active runs and omits pure history.
        val pureThinking = records.isNotEmpty() && records.all { it.isThinkingStep() }
        if (pureThinking && (!omitPureThinking || records.none { it.isLiveProcess() })) {
            if (omitPureThinking) {
                var plainStart = start
                for (index in start until end) {
                    if (!items[index].isExecutionStep()) continue
                    if (plainStart < index) onPlain(items.subList(plainStart, index))
                    plainStart = index + 1
                }
                start = plainStart
            }
        } else if (records.isNotEmpty() && (records.size >= minimum || records.any { it.isLiveProcess() || it.isSystemNotice() })) {
            var plainStart = start
            for (index in start until end) {
                val item = items[index]
                if (!item.isExecutionStep()) continue
                if (plainStart < index) onPlain(items.subList(plainStart, index))
                if (index == firstStep) onGroup(anchor ?: item.key, records)
                plainStart = index + 1
            }
            start = plainStart
        }
        if (end < items.size) end++
        if (start < end) onPlain(items.subList(start, end))
        start = end
    }
}

private fun ChatFeedItem.isExecutionBoundary(): Boolean = when (this) {
    is ChatFeedItem.User -> !message.isSupplement
    is ChatFeedItem.Summary, is ChatFeedItem.Divider -> true
    is ChatFeedItem.AssistantBlock -> block is MarkdownBlock.AgentTool || block is MarkdownBlock.AgentError
    is ChatFeedItem.Structured -> block.status == ExecutionState.WAITING_APPROVAL ||
        block.status == ExecutionState.WAITING_INPUT || block.status == ExecutionState.FAILED
    else -> false
}

/** Collects all foldable group keys so "Expand All" / "Collapse All" can toggle every group cleanly. */
internal fun collectFoldableGroupKeys(items: List<ChatFeedItem>, minimum: Int = 1): Set<String> =
    buildSet {
        forEachFoldRun(items, minimum, onPlain = {}, onGroup = { key, _ -> add(key) })
    }

/** Retain the original event records in the disclosure, including while collapsed. */
internal fun foldCompletedTools(
    items: List<ChatFeedItem>,
    expandedKeys: Set<String>,
    minimum: Int,
    omitPureThinking: Boolean = false
): List<ChatFeedItem> = buildList {
    forEachFoldRun(items, minimum, omitPureThinking = omitPureThinking, onPlain = { addAll(it) }) { firstKey, slice ->
        val group = ChatFeedItem.CompletedTools(
            firstBlockKey = firstKey,
            count = slice.size,
            expanded = firstKey in expandedKeys,
            categoryCounts = summarizeCategories(slice),
            isRunning = slice.any { it.isLiveProcess() },
            thinkingCount = slice.count { it.isThinkingStep() },
            noticeCount = slice.count { it.isSystemNotice() },
            failureCount = slice.count { it.isFailedExecutionRecord() },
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
    val counts = LinkedHashMap<ToolSemanticCategory, Int>()
    for (item in items) {
        if (item.isThinkingStep() || item.isSystemNotice()) continue
        if (item is ChatFeedItem.Structured && item.block is StructuredBlock.FileDiff &&
            item.block.id.startsWith("tool_diff_")) continue
        val cat = when (item) {
            is ChatFeedItem.AssistantBlock -> {
                val tool = (item.block as? MarkdownBlock.AgentTool)?.toolCall
                tool?.toolType?.toSemanticCategory(tool.name, tool.command) ?: ToolSemanticCategory.OTHER
            }
            is ChatFeedItem.Structured -> when (item.block) {
                is StructuredBlock.ToolExecution -> item.block.category
                is StructuredBlock.FileDiff -> ToolSemanticCategory.EDIT_FILE
                is StructuredBlock.SubagentActivity -> ToolSemanticCategory.SUBAGENT
                else -> ToolSemanticCategory.OTHER
            }
            else -> ToolSemanticCategory.OTHER
        }
        counts[cat] = (counts[cat] ?: 0) + 1
    }
    return counts.entries.map { OperationSummaryCount(it.key, it.value) }
}

private fun ToolCall.hasInlineMediaOrPrompt(): Boolean {
    val result = output.trimStart()
    return questionnaire != null ||
        toolType == ToolType.ASK_CHOICE ||
        toolType == ToolType.GENERATE_IMAGE ||
        result.startsWith("data:image/", ignoreCase = true) ||
        result.startsWith("file://", ignoreCase = true)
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

private fun ChatFeedItem.isSystemNotice(): Boolean {
    val tool = ((this as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.AgentTool)?.toolCall ?: return false
    return tool.toolType == ToolType.SYSTEM_NOTIFICATION || tool.name == "system_notice"
}

internal data class LiveToolSummary(val groupKey: String, val runningCount: Int)

/** Only an active provider tool can take the current turn's regular working label. */
internal fun liveToolSummary(items: List<ChatFeedItem>, phase: AgentRunPhase?): LiveToolSummary? {
    when (phase) {
        AgentRunPhase.READING, AgentRunPhase.SEARCHING, AgentRunPhase.EDITING,
        AgentRunPhase.RUNNING_COMMAND, AgentRunPhase.CALLING_MCP, AgentRunPhase.TESTING_BUILDING -> Unit
        else -> return null
    }
    for (item in items.asReversed()) {
        if (item is ChatFeedItem.User && !item.message.isSupplement) break
        if (item !is ChatFeedItem.CompletedTools || !item.isRunning) continue
        val activeTools = item.records.mapNotNull { record ->
            val row = record as? ChatFeedItem.AssistantBlock ?: return@mapNotNull null
            val tool = (row.block as? MarkdownBlock.AgentTool)?.toolCall ?: return@mapNotNull null
            if (row.nativeToolKey != null && ExecutionState.fromLegacyStatus(tool.status) == ExecutionState.RUNNING) tool else null
        }
        if (activeTools.any { AgentRunPhase.fromToolCategory(it.toolType.toSemanticCategory(it.name, it.command)) == phase }) {
            return LiveToolSummary(item.key, activeTools.size)
        }
    }
    return null
}

/** Ignore previous turns: only visible active records in the current turn own its running indicator. */
internal fun hasLiveExecutionDisclosure(items: List<ChatFeedItem>): Boolean =
    items.asReversed().asSequence()
        .takeWhile { it !is ChatFeedItem.User || it.message.isSupplement }
        .any { it is ChatFeedItem.CompletedTools && it.isRunning || it.isLiveProcess() }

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
    is StructuredBlock.FileDiff ->
        block.status != ExecutionState.WAITING_APPROVAL && block.status != ExecutionState.WAITING_INPUT
    is StructuredBlock.CompactionEvent,
    is StructuredBlock.ModelSwitchEvent,
    is StructuredBlock.SubagentActivity ->
        block.status != ExecutionState.WAITING_APPROVAL && block.status != ExecutionState.WAITING_INPUT &&
            block.status != ExecutionState.FAILED
    else -> false
}

private val EDIT_LINE_RANGE_SUFFIX = Regex("""\s*\((?:lines\s+\d+(?:-\d+)?|multi-replace)\)\s*$""", RegexOption.IGNORE_CASE)
private val INLINE_DIFF_SUMMARY_REGEX = Regex("""\(\+(\d+)/-(\d+)\s+lines?\)""", RegexOption.IGNORE_CASE)

private fun toolEditDiffEntry(tool: ToolCall): ai.antigem.domain.model.FileDiffEntry? {
    if (tool.toolType != ToolType.EDIT_FILE) return null
    val state = ExecutionState.fromLegacyStatus(tool.status)
    if (state == ExecutionState.REJECTED || state == ExecutionState.CANCELED) return null
    val rawPath = tool.filePaths.firstOrNull { it.isNotBlank() }?.trim()
        ?: tool.command.replace(EDIT_LINE_RANGE_SUFFIX, "").trim().takeIf {
            it.isNotBlank() &&
                !it.equals(tool.name, ignoreCase = true) &&
                !it.contains('\n') &&
                (it.contains('/') || it.contains('.'))
        }
        ?: return null
    val changeType = when (tool.name.lowercase()) {
        "write_file", "write_to_file", "create_file" -> "add"
        else -> "modify"
    }
    val preview = tool.output.trimEnd()
    var added = 0
    var removed = 0
    var hasUnified = false
    if (preview.isNotBlank()) {
        preview.lineSequence().forEach { line ->
            when {
                line.startsWith("+++") || line.startsWith("---") -> Unit
                line.startsWith("+") -> { added++; hasUnified = true }
                line.startsWith("-") -> { removed++; hasUnified = true }
            }
        }
    }
    val inlineSummary = if (!hasUnified && preview.isNotBlank()) INLINE_DIFF_SUMMARY_REGEX.find(preview) else null
    val resolvedAdded = when {
        hasUnified -> added
        inlineSummary != null -> inlineSummary.groupValues[1].toIntOrNull()
        else -> null
    }
    val resolvedRemoved = when {
        hasUnified -> removed
        inlineSummary != null -> inlineSummary.groupValues[2].toIntOrNull()
        else -> null
    }
    return ai.antigem.domain.model.FileDiffEntry(
        path = rawPath,
        changeType = changeType,
        addedLines = resolvedAdded,
        removedLines = resolvedRemoved,
        diffPreview = if (hasUnified) preview else ""
    )
}

/** Merges [StructuredBlock.FileDiff] blocks (and edit-file tool calls when no native diff covers them)
 * within the same user turn. Keeps a merged record at the turn's execution position (for the capsule's
 * DIFF tab, both during and after execution), and when [emitCompletedTurnSummary] is true and the turn
 * has finished with an [ChatFeedItem.AssistantFooter], also emits a [ChatFeedItem.TurnDiffSummary] right
 * before the trailing footer as the final turn total. */
internal fun mergeTurnFileDiffsInFeed(
    items: List<ChatFeedItem>,
    emitCompletedTurnSummary: Boolean = false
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
            if (end > index && ((item is ChatFeedItem.User && !item.message.isSupplement) ||
                    item is ChatFeedItem.Summary || item is ChatFeedItem.Divider)) break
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
        val toolDiffEntries = editToolItems.mapNotNull { (item, tool) ->
            toolEditDiffEntry(tool)?.let { entry -> Triple(item, tool, entry) }
        }
        if (diffIndices.isEmpty() && toolDiffEntries.isEmpty()) {
            for (i in index until end) out.add(items[i])
        } else {
            val summaryItem: ChatFeedItem = if (diffIndices.size == 1 && toolDiffEntries.isEmpty()) {
                items[diffIndices.single()]
            } else {
                val diffPairs = diffIndices.map { i ->
                    val structured = items[i] as ChatFeedItem.Structured
                    structured to (structured.block as StructuredBlock.FileDiff)
                }
                val grouped = LinkedHashMap<String, MutableList<ai.antigem.domain.model.FileDiffEntry>>()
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
                val mergedEntries = grouped.map { (path, list) ->
                    val first = list.first()
                    val last = list.last()
                    val changeType = when {
                        last.changeType == "delete" -> "delete"
                        first.changeType == "add" -> "add"
                        else -> last.changeType.ifBlank { first.changeType }
                    }
                    val anyAdded = list.any { it.addedLines != null }
                    val anyRemoved = list.any { it.removedLines != null }
                    val previews = list.map { it.diffPreview.trimEnd() }.filter { it.isNotBlank() }
                    ai.antigem.domain.model.FileDiffEntry(
                        path = path,
                        changeType = changeType,
                        addedLines = if (anyAdded) list.sumOf { it.addedLines ?: 0 } else null,
                        removedLines = if (anyRemoved) list.sumOf { it.removedLines ?: 0 } else null,
                        diffPreview = previews.joinToString("\n")
                    )
                }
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
    is ChatFeedItem.AssistantBlock -> (block as? MarkdownBlock.AgentTool)?.toolCall?.isFailedOperation() == true
    is ChatFeedItem.Structured -> block.status == ExecutionState.FAILED
    else -> false
}

/** Use the latest plan of this turn, including explicit empty-plan updates. */
internal fun currentTurnPlan(messages: List<ChatMessage>): StructuredBlock.PlanProgress? {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (start < 0) return null
    return messages.subList(start + 1, messages.size).asReversed().firstNotNullOfOrNull { message ->
        message.structuredBlocks.lastOrNull { it is StructuredBlock.PlanProgress } as? StructuredBlock.PlanProgress
    }?.takeIf { it.steps.isNotEmpty() || it.markdownSummary.isNotBlank() }
}

/**
 * Session-scoped plan projection for the composer capsule:
 * prefers the current turn's plan (including explicit empty-plan clears), and otherwise
 * retains the latest unfinished plan across follow-up turns until all tasks complete.
 */
internal fun activeSessionPlan(messages: List<ChatMessage>): StructuredBlock.PlanProgress? {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (start >= 0) {
        val currentTurnLatest = messages.subList(start + 1, messages.size).asReversed().firstNotNullOfOrNull { message ->
            message.structuredBlocks.lastOrNull { it is StructuredBlock.PlanProgress } as? StructuredBlock.PlanProgress
        }
        if (currentTurnLatest != null) {
            return currentTurnLatest.takeIf { it.steps.isNotEmpty() || it.markdownSummary.isNotBlank() }
        }
    }
    val sessionLatest = messages.asReversed().firstNotNullOfOrNull { message ->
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
internal fun activeSessionSubagents(messages: List<ChatMessage>): List<StructuredBlock.SubagentActivity> {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (start < 0) return emptyList()
    val raw = messages.subList(start + 1, messages.size).flatMap { msg ->
        msg.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>()
    }
    if (raw.isEmpty()) return emptyList()
    val ordered = ArrayList<StructuredBlock.SubagentActivity>(raw.size)
    val indexByKey = LinkedHashMap<String, Int>()
    for (block in raw) {
        val childKey = block.childConversationId?.trim()?.takeIf { it.isNotEmpty() }?.let { "child:$it" }
        val nativeKey = block.nativeEventId?.trim()?.takeIf { it.isNotEmpty() }?.let { "event:$it" }
        val key = childKey ?: nativeKey ?: "id:${block.id}"
        val idx = indexByKey[key]
        if (idx == null) {
            indexByKey[key] = ordered.size
            ordered.add(block)
        } else {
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
                childConversationId = prev.childConversationId?.takeIf { it.isNotBlank() } ?: block.childConversationId,
                role = mergedRole,
                agentType = prev.agentType.takeIf { it.isNotBlank() && it != "codex" } ?: block.agentType.ifBlank { prev.agentType },
                taskPrompt = prev.taskPrompt.ifBlank { block.taskPrompt },
                resultSummary = block.resultSummary.ifBlank { prev.resultSummary },
                durationMs = listOfNotNull(prev.durationMs, block.durationMs).maxOrNull()
            )
        }
    }
    return ordered
}

/** The composer owns the current plan; older plans are independent historical snapshots. */
internal fun withoutCurrentTurnPlans(items: List<ChatFeedItem>): List<ChatFeedItem> {
    val start = items.indexOfLast { it is ChatFeedItem.User && !it.message.isSupplement }
    if (start < 0) return items
    return items.filterIndexed { index, item ->
        index <= start || item !is ChatFeedItem.Structured || item.block !is StructuredBlock.PlanProgress
    }
}

/** Project the current turn from the same display feed; never include an older user turn. */
internal fun currentExecutionRecords(items: List<ChatFeedItem>): List<ChatFeedItem> {
    val start = items.indexOfLast { it is ChatFeedItem.User && !it.message.isSupplement }
    if (start < 0) return emptyList()
    return items.subList(start + 1, items.size).flatMap { item ->
        when {
            item is ChatFeedItem.Structured && item.block is StructuredBlock.PlanProgress -> emptyList()
            item is ChatFeedItem.CompletedTools -> item.records
            item.isExecutionStep() || item.isFailedExecutionRecord() ||
                (item is ChatFeedItem.AssistantBlock && item.block is MarkdownBlock.AgentError) -> listOf(item)
            else -> emptyList()
        }
    }
}

internal fun ChatFeedItem.isTechnicalLogOnly(): Boolean =
    this is ChatFeedItem.Structured && (block is StructuredBlock.RawEventFallback ||
        (block is StructuredBlock.FileDiff && block.id.startsWith("tool_diff_")))

internal enum class ExecutionDetailTab { STEPS, DIFF, LOGS, AGENTS, PLAN }

internal fun ChatFeedItem.executionDetailTabs(): Set<ExecutionDetailTab> = when (this) {
    is ChatFeedItem.Structured -> when (block) {
        is StructuredBlock.FileDiff -> setOf(ExecutionDetailTab.DIFF)
        is StructuredBlock.SubagentActivity -> setOf(ExecutionDetailTab.AGENTS)
        is StructuredBlock.RawEventFallback -> setOf(ExecutionDetailTab.LOGS)
        else -> emptySet()
    }
    is ChatFeedItem.AssistantBlock -> {
        val tool = (block as? MarkdownBlock.AgentTool)?.toolCall
        if (block is MarkdownBlock.AgentError ||
            (tool != null && tool.toolType != ToolType.SYSTEM_NOTIFICATION &&
                tool.name != "system_notice" && tool.toolType != ToolType.ASK_CHOICE &&
                (tool.output.isNotBlank() || tool.isFailedOperation() || tool.exitCode != null))) setOf(ExecutionDetailTab.LOGS)
        else emptySet()
    }
    else -> emptySet()
}
