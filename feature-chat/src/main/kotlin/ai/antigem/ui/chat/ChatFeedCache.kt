package ai.antigem.ui.chat

import androidx.compose.runtime.Immutable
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
import ai.antigem.ui.components.diagnosticText
import ai.antigem.ui.components.diagnosticOnlyFooterText
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.CodeBlockCache
import ai.antigem.ui.components.MarkdownTextCache

@Immutable
sealed class ChatFeedItem(val key: String, val contentType: String) {
    @Immutable
    data class Summary(val message: ChatMessage) : ChatFeedItem("summary_${message.id}", "SUMMARY")
    @Immutable
    data class User(val message: ChatMessage) : ChatFeedItem("user_${message.id}", if (message.isSupplement) "SUPPLEMENT" else "USER")
    @Immutable
    data class AssistantThinking(
        val messageId: String,
        val thoughtText: String,
        val durationMs: Long?,
        val isStreaming: Boolean,
        val blockId: String = "thought"
    ) : ChatFeedItem("thought_${messageId}_$blockId", "THOUGHT")
    @Immutable
    data class AssistantBlock(
        val messageId: String,
        val blockIndex: Int,
        val block: MarkdownBlock,
        val isFirst: Boolean,
        val isLast: Boolean,
        val isIntermediate: Boolean = false
    ) : ChatFeedItem("block_${messageId}_$blockIndex", block.javaClass.simpleName)
    @Immutable
    data class Structured(
        val messageId: String,
        val block: StructuredBlock
    ) : ChatFeedItem("struct_${messageId}_${block.id}", "STRUCT_${block.javaClass.simpleName}")
    @Immutable
    data class CompletedTools(
        val firstBlockKey: String,
        val count: Int,
        val expanded: Boolean,
        val categoryCounts: List<OperationSummaryCount> = emptyList(),
        val isRunning: Boolean = false,
        val thinkingCount: Int = 0,
        val noticeCount: Int = 0,
        val failureCount: Int = 0,
        val records: List<ChatFeedItem> = emptyList()
    ) : ChatFeedItem("completed_tools_$firstBlockKey", "COMPLETED_TOOLS")
    @Immutable
    data class AssistantTyping(val messageId: String, val modelId: String) : ChatFeedItem("active_assistant_typing", "TYPING")
    @Immutable
    data class AssistantFooter(val message: ChatMessage, val diagnosticText: String? = null) : ChatFeedItem("footer_${message.id}", "FOOTER")
    @Immutable
    data class StreamingMessage(val message: ChatMessage) : ChatFeedItem("streaming_${message.id}", "STREAMING")
    /** A wavy-line divider with a label: a new day, or a model switch. */
    @Immutable
    data class Divider(val id: String, val label: String) : ChatFeedItem("divider_$id", "DIVIDER")
}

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
                                    t.name != "system_notice") {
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
                                    is StructuredBlock.FileDiff -> sb.copy(entries = sb.entries.map { it.copy(diffPreview = "") })
                                    is StructuredBlock.SubagentActivity -> sb.copy(resultSummary = "")
                                    else -> sb
                                }
                                add(item.copy(block = visible))
                            }
                        }
                        is StructuredBlock.CompactionEvent, is StructuredBlock.ModelSwitchEvent -> {
                            if (!item.isFoldableStep() || policy.showToolCalls) add(item)
                        }
                        else -> add(item)
                    }
                }
                else -> add(item)
            }
        }
    }
    val mergedDiffs = mergeTurnFileDiffsInFeed(filtered)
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
        val pureCompletedThinking = records.isNotEmpty() &&
            records.all { it.isThinkingStep() && !it.isLiveProcess() }
        if (pureCompletedThinking) {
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

private fun ChatFeedItem.isExecutionStep(): Boolean = when (this) {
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

private fun ToolCall.isRoutineProcess(): Boolean {
    val state = ExecutionState.fromLegacyStatus(status)
    return (state == ExecutionState.SUCCESS || state == ExecutionState.RUNNING || state == ExecutionState.QUEUED) &&
        (exitCode == null || exitCode == 0) && questionnaire == null &&
        toolType != ToolType.ASK_CHOICE && toolType != ToolType.GENERATE_IMAGE &&
        !output.startsWith("data:image/", ignoreCase = true) &&
        !output.startsWith("file://", ignoreCase = true)
}

/** Failed tool operations remain visible through the group even when routine tools are hidden. */
private fun ToolCall.isFailedOperation(): Boolean {
    val state = ExecutionState.fromLegacyStatus(status)
    return state == ExecutionState.FAILED ||
        ((state == ExecutionState.SUCCESS || state == ExecutionState.UNKNOWN) && exitCode != null && exitCode != 0)
}

private fun ToolCall.isGroupableProcess(): Boolean = isRoutineProcess() ||
    (isFailedOperation() && toolType != ToolType.SYSTEM_NOTIFICATION && name != "system_notice" &&
        questionnaire == null && toolType != ToolType.ASK_CHOICE && toolType != ToolType.GENERATE_IMAGE &&
        !output.startsWith("data:image/", ignoreCase = true) && !output.startsWith("file://", ignoreCase = true))

private fun ChatFeedItem.isThinkingStep(): Boolean =
    this is ChatFeedItem.AssistantThinking || (this is ChatFeedItem.AssistantBlock && block is MarkdownBlock.AgentThought)

private fun ChatFeedItem.isSystemNotice(): Boolean {
    val tool = ((this as? ChatFeedItem.AssistantBlock)?.block as? MarkdownBlock.AgentTool)?.toolCall ?: return false
    return tool.toolType == ToolType.SYSTEM_NOTIFICATION || tool.name == "system_notice"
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
    is StructuredBlock.SubagentActivity ->
        block.status in setOf(ExecutionState.SUCCESS, ExecutionState.RUNNING, ExecutionState.QUEUED, ExecutionState.FAILED)
    is StructuredBlock.CompactionEvent, is StructuredBlock.ModelSwitchEvent -> block.status == ExecutionState.SUCCESS
    else -> false
}

/** Merges multiple [StructuredBlock.FileDiff] blocks within the same user turn into one unified A2UI diff card. */
internal fun mergeTurnFileDiffsInFeed(items: List<ChatFeedItem>): List<ChatFeedItem> {
    if (items.count { it is ChatFeedItem.Structured && it.block is StructuredBlock.FileDiff } <= 1) return items
    val out = ArrayList<ChatFeedItem>(items.size)
    var index = 0
    while (index < items.size) {
        var end = index
        val diffIndices = mutableListOf<Int>()
        while (end < items.size) {
            val item = items[end]
            if (end > index && ((item is ChatFeedItem.User && !item.message.isSupplement) ||
                    item is ChatFeedItem.Summary || item is ChatFeedItem.Divider)) break
            if (item is ChatFeedItem.Structured && item.block is StructuredBlock.FileDiff) {
                diffIndices.add(end)
            }
            end++
        }
        if (diffIndices.size <= 1) {
            for (i in index until end) out.add(items[i])
        } else {
            val diffPairs = diffIndices.map { i ->
                val structured = items[i] as ChatFeedItem.Structured
                structured to (structured.block as StructuredBlock.FileDiff)
            }
            val grouped = LinkedHashMap<String, MutableList<ai.antigem.domain.model.FileDiffEntry>>()
            diffPairs.forEach { (_, diff) ->
                diff.entries.forEach { entry ->
                    val key = entry.path.trim().ifBlank { "未命名文件" }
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
                    diffPreview = previews.joinToString("
")
                )
            }
            val firstItem = diffPairs.first().first
            val firstBlock = diffPairs.first().second
            val lastBlock = diffPairs.last().second
            val mergedStatus = when {
                diffPairs.any { it.second.status.isActive } -> ExecutionState.RUNNING
                diffPairs.any { it.second.status == ExecutionState.FAILED } -> ExecutionState.FAILED
                else -> lastBlock.status
            }
            val mergedItem = firstItem.copy(
                block = StructuredBlock.FileDiff(
                    id = "merged_diff_${firstBlock.id}",
                    sequence = firstBlock.sequence,
                    timestampMs = lastBlock.timestampMs,
                    status = mergedStatus,
                    entries = mergedEntries,
                    summary = "代码改动 · ${mergedEntries.size} 个文件"
                )
            )
            val firstDiffPos = diffIndices.first()
            val diffIndexSet = diffIndices.toHashSet()
            for (i in index until end) {
                if (i == firstDiffPos) out.add(mergedItem)
                else if (i !in diffIndexSet) out.add(items[i])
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
        message.structuredBlocks.asReversed().filterIsInstance<StructuredBlock.PlanProgress>().firstOrNull()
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
            message.structuredBlocks.asReversed().filterIsInstance<StructuredBlock.PlanProgress>().firstOrNull()
        }
        if (currentTurnLatest != null) {
            return currentTurnLatest.takeIf { it.steps.isNotEmpty() || it.markdownSummary.isNotBlank() }
        }
    }
    val sessionLatest = messages.asReversed().firstNotNullOfOrNull { message ->
        message.structuredBlocks.asReversed().filterIsInstance<StructuredBlock.PlanProgress>().firstOrNull()
    } ?: return null
    if (sessionLatest.steps.isEmpty()) return null
    return sessionLatest.takeIf { plan ->
        plan.steps.any { it.executionState != ExecutionState.SUCCESS }
    }
}

/** Current-turn child activities retain native identities and do not absorb old completed tasks. */
internal fun planSubagents(
    messages: List<ChatMessage>,
    liveChildren: List<StructuredBlock.SubagentActivity>
): List<StructuredBlock.SubagentActivity> {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    val current = if (start < 0) emptyList() else messages.subList(start + 1, messages.size)
        .flatMap { it.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>() }
    val byIdentity = linkedMapOf<String, StructuredBlock.SubagentActivity>()
    for (child in current) {
        val identity = child.childConversationId?.takeIf(String::isNotBlank)?.let { "child:$it" }
            ?: "event:" + (child.nativeEventId ?: child.id)
        val previous = byIdentity[identity]
        byIdentity[identity] = child.copy(
            taskPrompt = child.taskPrompt.ifBlank { previous?.taskPrompt.orEmpty() },
            role = child.role.ifBlank { previous?.role.orEmpty() },
            agentType = child.agentType.ifBlank { previous?.agentType.orEmpty() }
        )
    }
    val unmatchedLive = liveChildren.any { it.status.isActive && !it.childConversationId.isNullOrBlank() &&
        "child:${it.childConversationId}" !in byIdentity }
    // The status panel favors registered live children; unlinked invocation records remain in history.
    if (unmatchedLive) byIdentity.entries.removeAll { it.value.childConversationId.isNullOrBlank() }
    for (live in liveChildren) {
        val id = live.childConversationId?.takeIf(String::isNotBlank) ?: continue
        val identity = "child:$id"
        val previous = byIdentity[identity]
        if (previous == null) {
            if (live.status.isActive) byIdentity[identity] = live
        } else {
            byIdentity[identity] = previous.copy(
                status = if (live.status == ExecutionState.UNKNOWN && previous.status.isTerminal) previous.status else live.status,
                role = live.role.ifBlank { previous.role },
                agentType = previous.agentType.ifBlank { live.agentType },
                resultSummary = live.resultSummary.ifBlank { previous.resultSummary }
            )
        }
    }
    return byIdentity.values.toList()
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
    this is ChatFeedItem.Structured && block is StructuredBlock.RawEventFallback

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

object ChatFeedCache {
    private const val MAX_CACHE_ENTRIES = 240

    private val lock = Any()
    private data class MessageKey(val conversationId: String, val id: String)
    private data class CachedMessage(val message: ChatMessage, val items: List<ChatFeedItem>)
    private fun keyOf(msg: ChatMessage) = MessageKey(msg.conversationId, msg.id)
    private val lruCache = object : LinkedHashMap<MessageKey, CachedMessage>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MessageKey, CachedMessage>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    /** Current feed owns its parsed immutable messages for one conversation.
     * A long history must not thrash the bounded cross-chat LRU on every delta.
     */
    class SessionParser {
        private val items = HashMap<MessageKey, CachedMessage>()
        internal data class Prefix(
            val messages: List<ChatMessage>,
            val feed: List<ChatFeedItem>,
            val day: String?,
            val promptAt: Long,
            val model: String?,
            val selectedModelId: String,
            val dividers: Boolean,
            val formatDay: (Long) -> String,
            val modelName: (String) -> String,
        )
        internal var prefix: Prefix? = null
        private data class DisplayPrefix(
            val raw: Prefix,
            val policy: ChatDisplayPolicy,
            val expanded: Set<String>,
            val minimum: Int,
            val items: List<ChatFeedItem>,
        )
        private var displayedPrefix: DisplayPrefix? = null

        internal fun applyDisplayPolicy(
            items: List<ChatFeedItem>, policy: ChatDisplayPolicy,
            expandedKeys: Set<String>, foldMinimum: Int
        ): List<ChatFeedItem> {
            val raw = prefix
            val split = raw?.feed?.size ?: 0
            // The next ordinary prompt or divider is always visible and breaks tool groups.
            // Never split a group across the cached boundary.
            val next = items.getOrNull(split)
            if (raw == null || split == 0 ||
                (next !is ChatFeedItem.User && next !is ChatFeedItem.Divider) ||
                !raw.feed.indices.all { i -> raw.feed[i] === items[i] || raw.feed[i] == items[i] }) {
                displayedPrefix = null
                return applyDisplayPolicyAndFolding(items, policy, expandedKeys, foldMinimum)
            }
            val cached = displayedPrefix?.takeIf {
                it.raw === raw && it.policy == policy && it.expanded == expandedKeys &&
                    it.minimum == foldMinimum
            }
            val stable = cached?.items ?: applyDisplayPolicyAndFolding(
                raw.feed, policy, expandedKeys, foldMinimum
            ).also { displayedPrefix = DisplayPrefix(raw, policy, expandedKeys, foldMinimum, it) }
            val tail = applyDisplayPolicyAndFolding(
                items.subList(split, items.size), policy, expandedKeys, foldMinimum
            )
            return stable + tail
        }

        internal fun retain(messages: List<ChatMessage>) {
            val keys = messages.mapTo(HashSet(), ::keyOf)
            items.keys.retainAll(keys)
        }

        internal fun getOrParse(msg: ChatMessage): List<ChatFeedItem> {
            val key = keyOf(msg)
            items[key]?.takeIf { it.message === msg || it.message == msg }?.let { return it.items }
            val parsed = if (msg.isStreaming) parseMessageItems(msg, isStreaming = true)
                else ChatFeedCache.getOrParse(msg)
            return parsed.also { items[key] = CachedMessage(msg, it) }
        }
    }
    private val proseCache = object : LinkedHashMap<String, List<MarkdownBlock>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MarkdownBlock>>?): Boolean =
            size > 120
    }

    private fun parseProse(markdown: String, retain: Boolean): List<MarkdownBlock> {
        synchronized(lock) { proseCache[markdown]?.let { return it } }
        val parsed = parseMarkdownBlocks(markdown, emptyList())
        // Avoid retaining several large revisions of one growing stream.
        if (retain && markdown.length <= 32_768) synchronized(lock) { proseCache[markdown] = parsed }
        return parsed
    }

    fun getOrParse(msg: ChatMessage): List<ChatFeedItem> {
        val cacheKey = keyOf(msg)
        synchronized(lock) {
            lruCache[cacheKey]?.takeIf { it.message === msg || it.message == msg }?.let { return it.items }
        }
        val msgItems = parseMessageItems(msg, isStreaming = false)
        synchronized(lock) { lruCache[cacheKey] = CachedMessage(msg, msgItems) }
        return msgItems
    }

    private fun parseMessageItems(msg: ChatMessage, isStreaming: Boolean): List<ChatFeedItem> {
        val msgItems = mutableListOf<ChatFeedItem>()
        when (msg.role) {
            MessageRole.SYSTEM -> {
                // Only explicitly projected errors are user-facing. Never expose system prompts.
                val errors = msg.structuredBlocks.filterIsInstance<StructuredBlock.ErrorDetail>()
                if (errors.isNotEmpty()) emitStructuredBlocks(msg.copy(structuredBlocks = errors), false, msgItems)
            }
            MessageRole.SUMMARY -> {
                msgItems.add(ChatFeedItem.Summary(msg))
            }
            MessageRole.USER -> {
                // Show the slash command the user typed, not the instructions it expanded to
                val shown = ai.antigem.data.remote.PromptExpansion.collapse(msg.content)
                // (the full text stays along for "View full prompt")
                msgItems.add(ChatFeedItem.User(if (shown === msg.content) msg else msg.copy(content = shown, sentContent = msg.content)))
            }
            MessageRole.ASSISTANT -> {
                if (msg.structuredBlocks.isNotEmpty()) {
                    emitStructuredBlocks(msg, isStreaming, msgItems)
                } else {
                    emitLegacyMarkdownBlocks(msg, isStreaming, msgItems)
                }
                if (!isStreaming && msgItems.any { !it.isExecutionStep() } &&
                    (msg.content.isNotEmpty() || msg.structuredBlocks.isNotEmpty())) {
                    val diagnostic = msgItems.mapNotNull { item ->
                        when (item) {
                            is ChatFeedItem.AssistantBlock -> (item.block as? MarkdownBlock.AgentError)?.diagnosticText()
                            is ChatFeedItem.Structured -> (item.block as? StructuredBlock.RawEventFallback)?.diagnosticText()
                            else -> null
                        }
                    }.singleOrNull()
                    msgItems.add(ChatFeedItem.AssistantFooter(msg, diagnosticOnlyFooterText(msg, diagnostic)))
                }
            }
            else -> {}
        }
        return msgItems
    }

    /**
     * Primary path: renders directly from native [StructuredBlock]s without round-tripping
     * through HTML comments (`<!-- thought -->`, `<!-- tool_call:... -->`, `<!-- error -->`).
     * Only prose text blocks invoke [parseMarkdownBlocks].
     */
    private fun emitStructuredBlocks(
        msg: ChatMessage,
        isStreaming: Boolean,
        out: MutableList<ChatFeedItem>
    ) {
        var blockIdx = 0
        val sorted = msg.structuredBlocks.sortedBy { it.sequence }
        for (sb in sorted) {
            when (sb) {
                is StructuredBlock.Thinking -> {
                    val thought = sb.text.trim()
                    if (thought.isNotBlank()) {
                        out.add(
                            ChatFeedItem.AssistantThinking(
                                messageId = msg.id,
                                thoughtText = thought,
                                durationMs = sb.durationMs,
                                isStreaming = sb.isStreaming && isStreaming,
                                blockId = sb.id
                            )
                        )
                    }
                }
                is StructuredBlock.Text -> {
                    val md = sb.markdown
                    if (md.isNotBlank()) {
                        val parsed = parseProse(md, retain = !isStreaming || sb !== sorted.lastOrNull())
                        for (i in parsed.indices) {
                            out.add(
                                ChatFeedItem.AssistantBlock(
                                    messageId = msg.id,
                                    blockIndex = blockIdx++,
                                    block = parsed[i],
                                    isFirst = blockIdx == 1,
                                    isLast = false,
                                    isIntermediate = sb.isIntermediate && !sb.isFinal
                                )
                            )
                        }
                    }
                }
                is StructuredBlock.ToolExecution -> {
                    out.add(
                        ChatFeedItem.AssistantBlock(
                            messageId = msg.id,
                            blockIndex = blockIdx++,
                            block = MarkdownBlock.AgentTool(sb.toolCall.copy(
                                inputRaw = sb.toolCall.inputRaw ?: sb.argumentsRaw
                            )),
                            isFirst = blockIdx == 1,
                            isLast = false
                        )
                    )
                }
                is StructuredBlock.InteractionRequest -> {
                    val tool = sb.toolCall ?: ToolCall(
                        id = sb.id,
                        name = sb.kind,
                        toolType = if (sb.kind == "question") ToolType.ASK_CHOICE else ToolType.BASH,
                        command = sb.title.ifBlank { sb.description.ifBlank { "等待确认" } },
                        status = if (sb.kind == "question") "AWAITING_CHOICE" else "PENDING_APPROVAL",
                        output = sb.description
                    )
                    out.add(
                        ChatFeedItem.AssistantBlock(
                            messageId = msg.id,
                            blockIndex = blockIdx++,
                            block = MarkdownBlock.AgentTool(tool),
                            isFirst = blockIdx == 1,
                            isLast = false
                        )
                    )
                }
                is StructuredBlock.SystemNotice -> {
                    if (sb.content.isNotBlank()) {
                        val noticeTool = ToolCall(
                            id = sb.id,
                            name = "system_notice",
                            toolType = ToolType.SYSTEM_NOTIFICATION,
                            command = sb.title.ifBlank { "系统通知" },
                            status = when (sb.status) {
                                ExecutionState.WAITING_APPROVAL -> "PENDING_APPROVAL"
                                ExecutionState.WAITING_INPUT -> "AWAITING_CHOICE"
                                else -> sb.status.name
                            },
                            output = sb.content,
                            exitCode = if (sb.status == ExecutionState.SUCCESS) 0 else null
                        )
                        out.add(
                            ChatFeedItem.AssistantBlock(
                                messageId = msg.id,
                                blockIndex = blockIdx++,
                                block = MarkdownBlock.AgentTool(noticeTool),
                                isFirst = blockIdx == 1,
                                isLast = false
                            )
                        )
                    }
                }
                is StructuredBlock.ErrorDetail -> {
                    out.add(
                        ChatFeedItem.AssistantBlock(
                            messageId = msg.id,
                            blockIndex = blockIdx++,
                            block = MarkdownBlock.AgentError(
                                title = sb.title,
                                userMessage = sb.userMessage,
                                shortError = sb.shortError,
                                fullError = sb.fullError,
                                errorCode = sb.errorCode,
                                errorId = sb.errorId,
                                rawJson = sb.rawJson,
                                action = sb.actionHint
                            ),
                            isFirst = blockIdx == 1,
                            isLast = false
                        )
                    )
                }
                is StructuredBlock.PlanProgress,
                is StructuredBlock.SubagentActivity,
                is StructuredBlock.FileDiff,
                is StructuredBlock.ArtifactDelivery,
                is StructuredBlock.CompactionEvent,
                is StructuredBlock.ModelSwitchEvent,
                is StructuredBlock.RawEventFallback -> {
                    out.add(ChatFeedItem.Structured(messageId = msg.id, block = sb))
                }
            }
        }
    }

    /** Fallback path for legacy messages (e.g., Claude/Paseo or older saved transcripts) without [ChatMessage.structuredBlocks]. */
    private fun emitLegacyMarkdownBlocks(
        msg: ChatMessage,
        isStreaming: Boolean,
        out: MutableList<ChatFeedItem>
    ) {
        val durMs = msg.thoughtDurationMs
        val durTag = if (durMs != null && durMs > 0) ":$durMs" else ""
        val contentToParse = if (!msg.thoughtText.isNullOrEmpty() && !msg.content.contains("<!-- thought") && !msg.content.contains("<thought")) {
            if (isStreaming && msg.content.isBlank()) {
                "<!-- thought:streaming$durTag -->\n${msg.thoughtText}"
            } else if (isStreaming) {
                "<!-- thought:streaming$durTag -->\n${msg.thoughtText}\n<!-- /thought -->\n${msg.content}"
            } else {
                "<!-- thought$durTag -->\n${msg.thoughtText}\n<!-- /thought -->\n${msg.content}"
            }
        } else {
            msg.content
        }
        if (contentToParse.isNotEmpty() || msg.toolCalls.isNotEmpty()) {
            val blocks = parseMarkdownBlocks(contentToParse, msg.toolCalls)
            val lastToolIndex = blocks.indexOfLast { it is MarkdownBlock.AgentTool }
            for (i in blocks.indices) {
                val block = blocks[i]
                val isIntermediate = lastToolIndex >= 0 && i < lastToolIndex &&
                    block !is MarkdownBlock.AgentThought &&
                    block !is MarkdownBlock.AgentTool &&
                    block !is MarkdownBlock.AgentError
                out.add(
                    ChatFeedItem.AssistantBlock(
                        messageId = msg.id,
                        blockIndex = i,
                        block = block,
                        isFirst = i == 0,
                        isLast = i == blocks.lastIndex,
                        isIntermediate = isIntermediate
                    )
                )
            }
        }
    }

    /** Recent completed rows only; stream deltas are rendered by the session parser. */
    internal fun prewarmWindow(messages: List<ChatMessage>, windowSize: Int = 12): List<ChatMessage> =
        messages.takeLast(windowSize).filterNot { it.isStreaming }

    /** Prewarm completed markdown on the display layer's background dispatcher. */
    fun prewarm(messages: List<ChatMessage>, windowSize: Int = 12, isDark: Boolean = true) {
        for (msg in prewarmWindow(messages, windowSize)) {
            val items = getOrParse(msg)
            for (item in items) {
                if (item is ChatFeedItem.AssistantBlock) {
                    when (val block = item.block) {
                        is MarkdownBlock.Code -> CodeBlockCache.prewarm(block.code, block.language)
                        is MarkdownBlock.Paragraph -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Header -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Bullet -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Numbered -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Blockquote -> MarkdownTextCache.prewarm(block.text, isDark)
                        is MarkdownBlock.Task -> MarkdownTextCache.prewarm(block.text, isDark)
                        else -> {}
                    }
                }
            }
        }
    }

    /**
     * The chat as list items. With [dividers], a divider goes before the first prompt of each new day ("Sat, Oct 10")
     * and before the prompt of a reply whose model differs from the previous reply's ("Switched to Sonnet 5.5";
     * [modelName] turns a model id into its display name).
     */
    fun buildFeedItems(
        messages: List<ChatMessage>,
        selectedModelId: String,
        dividers: Boolean = false,
        modelName: (String) -> String = { it }
    ): List<ChatFeedItem> = buildFeedItems(messages, selectedModelId, dividers, ::dayLabel, modelName)

    fun buildFeedItems(
        messages: List<ChatMessage>, selectedModelId: String, dividers: Boolean,
        modelName: (String) -> String, parser: SessionParser
    ): List<ChatFeedItem> = buildFeedItems(messages, selectedModelId, dividers, ::dayLabel, modelName, parser)

    internal fun buildFeedItems(
        messages: List<ChatMessage>, selectedModelId: String, dividers: Boolean,
        formatDay: (Long) -> String, modelName: (String) -> String
    ): List<ChatFeedItem> = buildFeedItems(messages, selectedModelId, dividers, formatDay, modelName, null)

    private fun buildFeedItems(
        messages: List<ChatMessage>, selectedModelId: String, dividers: Boolean,
        formatDay: (Long) -> String, modelName: (String) -> String,
        parser: SessionParser?
    ): List<ChatFeedItem> {
        parser?.retain(messages)
        if (messages.isEmpty()) parser?.prefix = null
        val result = ArrayList<ChatFeedItem>(messages.size * 3)
        val seenKeys = HashSet<String>()
        val boundary = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
        val prefix = parser?.prefix?.takeIf { saved ->
            saved.selectedModelId == selectedModelId && saved.dividers == dividers &&
                saved.formatDay == formatDay && saved.modelName === modelName &&
                saved.messages.size <= boundary &&
                messages.getOrNull(saved.messages.size)?.let { it.role == MessageRole.USER && !it.isSupplement } == true &&
                saved.messages.indices.all { i ->
                    saved.messages[i] === messages[i] || saved.messages[i] == messages[i]
                }
        }
        if (prefix == null) parser?.prefix = null
        if (prefix != null) {
            result.addAll(prefix.feed)
            prefix.feed.forEach { seenKeys.add(it.key) }
        }

        fun addItem(item: ChatFeedItem) {
            if (seenKeys.add(item.key)) {
                result.add(item)
            }
        }

        var lastDay = prefix?.day
        var lastPromptAt = prefix?.promptAt ?: 0L
        var lastModel = prefix?.model
        // The boundary is an ordinary prompt, which resets insertion position.
        var promptStart = -1
        for (index in (prefix?.messages?.size ?: 0) until messages.size) {
            val msg = messages[index]
            if (parser != null && index == boundary && index > 0 && prefix?.messages?.size != boundary) {
                parser.prefix = SessionParser.Prefix(messages.subList(0, index).toList(), result.toList(),
                    lastDay, lastPromptAt, lastModel, selectedModelId, dividers, formatDay, modelName)
            }
            if (dividers && msg.role == MessageRole.USER && !msg.isSupplement) {
                val day = dayKey(msg.createdAt)
                if (day != lastDay) {
                    addItem(ChatFeedItem.Divider("day_$day", formatDay(msg.createdAt)))
                    lastDay = day
                } else if (lastPromptAt > 0 && msg.createdAt - lastPromptAt >= GAP_DIVIDER_MS) {
                    addItem(ChatFeedItem.Divider("gap_${msg.id}", formatDay(msg.createdAt)))
                }
                lastPromptAt = msg.createdAt
                promptStart = result.size
            }
            val msgModelId = msg.modelId
            if (dividers && msg.role == MessageRole.ASSISTANT && msgModelId != null) {
                val previous = lastModel
                if (previous != null && msgModelId != previous) {
                    val divider = ChatFeedItem.Divider("model_${msg.id}", "已切换到 ${modelName(msgModelId)}")
                    if (seenKeys.add(divider.key)) result.add(if (promptStart >= 0) promptStart else result.size, divider)
                }
                lastModel = msgModelId
            }
            // only the first reply after a prompt may put a divider before that prompt
            if (msg.role == MessageRole.ASSISTANT) promptStart = -1
            if (!msg.isStreaming) {
                val parsed = parser?.getOrParse(msg) ?: getOrParse(msg)
                // A reply segment before an injected instruction is not a separate completed answer.
                val nextIsSupplement = messages.getOrNull(index + 1)?.let { it.role == MessageRole.USER && it.isSupplement } == true
                val continuesWithAssistant = msg.toolCalls.isNotEmpty() && msg.replyDurationMs == null &&
                    messages.getOrNull(index + 1)?.role == MessageRole.ASSISTANT
                for (item in parsed) {
                    if (item is ChatFeedItem.AssistantFooter &&
                        (nextIsSupplement || (continuesWithAssistant && item.diagnosticText == null))) continue
                    addItem(item)
                }
            } else {
                val hasActiveRunningTool = msg.toolCalls.any {
                    it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE"
                }
                val liveItems = parser?.getOrParse(msg) ?: parseMessageItems(msg, isStreaming = true)
                if (liveItems.isNotEmpty()) {
                    for (item in liveItems) addItem(item)
                } else if (!hasActiveRunningTool) {
                    addItem(ChatFeedItem.AssistantTyping(msg.id, selectedModelId))
                }
            }
        }
        return result
    }

    /** Evicts cached feed items belonging to a specific conversation to bound memory across sessions. */
    fun evictConversation(conversationId: String) {
        if (conversationId.isBlank()) return
        synchronized(lock) {
            lruCache.keys.removeAll { it.conversationId == conversationId }
        }
    }

    fun clear() {
        synchronized(lock) {
            lruCache.clear()
            proseCache.clear()
        }
    }

    private fun dayKey(millis: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = millis }
        return "${c.get(java.util.Calendar.YEAR)}-${c.get(java.util.Calendar.DAY_OF_YEAR)}"
    }

    /** A prompt sent this long after the previous one on the same day gets a divider with the time. */
    private const val GAP_DIVIDER_MS = 60 * 60 * 1000L

    /** "Sat, Oct 10, 15:45" (24-hour time) in the phone's language; the year is added when it is not this year. */
    private fun dayLabel(millis: Long): String {
        val locale = java.util.Locale.getDefault()
        val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val year = java.util.Calendar.getInstance().apply { timeInMillis = millis }.get(java.util.Calendar.YEAR)
        val skeleton = (if (year == thisYear) "EEEMMMd" else "EEEMMMdyyyy") + "Hmm"
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
            ?.takeIf { it.isNotBlank() }
            ?: if (year == thisYear) "EEE, MMM d, HH:mm" else "EEE, MMM d, yyyy, HH:mm"
        return java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(millis))
    }
}

@Immutable
data class ConversationScrollPosition(
    val index: Int,
    val offset: Int,
    val isNearBottom: Boolean
)

object ConversationScrollCache {
    private val scrollPositions = java.util.concurrent.ConcurrentHashMap<String, ConversationScrollPosition>()

    fun save(convId: String, index: Int, offset: Int, isNearBottom: Boolean) {
        if (convId.isBlank() || convId == "empty") return
        scrollPositions[convId] = ConversationScrollPosition(index, offset, isNearBottom)
    }

    fun get(convId: String?): ConversationScrollPosition? {
        if (convId.isNullOrBlank() || convId == "empty") return null
        return scrollPositions[convId]
    }

    fun clear(convId: String) {
        scrollPositions.remove(convId)
    }

    fun clearAll() {
        scrollPositions.clear()
    }
}
