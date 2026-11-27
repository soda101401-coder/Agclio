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
import ai.antigem.ui.components.parseMarkdownBlocks
import ai.antigem.ui.components.CodeBlockCache
import ai.antigem.ui.components.MarkdownTextCache

@Immutable
sealed class ChatFeedItem(val key: String, val contentType: String) {
    @Immutable
    data class Summary(val message: ChatMessage) : ChatFeedItem("summary_${message.id}", "SUMMARY")
    @Immutable
    data class User(val message: ChatMessage) : ChatFeedItem("user_${message.id}", "USER")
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
        val isRunning: Boolean = false
    ) : ChatFeedItem("completed_tools_$firstBlockKey", "COMPLETED_TOOLS")
    @Immutable
    data class AssistantTyping(val messageId: String, val modelId: String) : ChatFeedItem("active_assistant_typing", "TYPING")
    @Immutable
    data class AssistantFooter(val message: ChatMessage) : ChatFeedItem("footer_${message.id}", "FOOTER")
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
    streamingReplies: Set<String>,
    policy: ChatDisplayPolicy,
    expandedKeys: Set<String>,
    foldMinimum: Int = 2
): List<ChatFeedItem> {
    // Pass 1: independent visibility filters (never filter active streaming replies or critical items)
    val filtered = buildList(items.size) {
        for (item in items) {
            val isStreamingItem = when (item) {
                is ChatFeedItem.AssistantThinking -> item.isStreaming || item.messageId in streamingReplies
                is ChatFeedItem.AssistantBlock -> item.messageId in streamingReplies
                is ChatFeedItem.Structured -> item.messageId in streamingReplies || item.block.status.isActive
                else -> false
            }
            if (isStreamingItem) {
                add(item)
                continue
            }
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
                            val isCritical = t.status == "PENDING_APPROVAL" || t.status == "AWAITING_CHOICE" ||
                                t.status == "FAILED" || t.toolType == ToolType.ASK_CHOICE ||
                                t.toolType == ToolType.GENERATE_IMAGE || t.toolType == ToolType.SYSTEM_NOTIFICATION
                            if (isCritical || policy.showToolCalls) {
                                val adjusted = if (!policy.showToolResults && !isCritical && t.output.isNotEmpty()) {
                                    item.copy(block = b.copy(toolCall = t.copy(output = "")))
                                } else item
                                add(adjusted)
                            }
                        }
                        else -> {
                            if (!item.isIntermediate || policy.showIntermediateText) {
                                add(item)
                            }
                        }
                    }
                }
                is ChatFeedItem.Structured -> {
                    when (val sb = item.block) {
                        is StructuredBlock.RawEventFallback -> {
                            if (policy.mode == ChatDisplayMode.DETAILED) add(item)
                        }
                        is StructuredBlock.FileDiff -> {
                            if (policy.showToolCalls || policy.mode == ChatDisplayMode.CONCISE) add(item)
                        }
                        is StructuredBlock.SubagentActivity, is StructuredBlock.PlanProgress -> {
                            if (policy.showToolCalls || sb.status.isActive) add(item)
                        }
                        // Always keep deliverables, compaction, model switches, interactions, errors
                        else -> add(item)
                    }
                }
                else -> add(item)
            }
        }
    }

    // Pass 2: Detailed mode shows everything un-folded; Standard/Concise fold completed process runs
    if (policy.mode == ChatDisplayMode.DETAILED) return filtered
    val effectiveMin = if (policy.mode == ChatDisplayMode.CONCISE) 1 else foldMinimum.coerceAtLeast(2)
    return foldCompletedTools(filtered, streamingReplies, expandedKeys, effectiveMin)
}

/** Collects all foldable group keys so "Expand All" / "Collapse All" can toggle every group cleanly. */
internal fun collectFoldableGroupKeys(items: List<ChatFeedItem>, streamingReplies: Set<String>, minimum: Int = 1): Set<String> {
    val keys = LinkedHashSet<String>()
    var index = 0
    while (index < items.size) {
        val msgId = foldableMessageId(items[index], streamingReplies)
        if (msgId == null) {
            index++
            continue
        }
        var end = index + 1
        while (end < items.size && foldableMessageId(items[end], streamingReplies) == msgId) {
            end++
        }
        if (end - index >= minimum) {
            keys.add(items[index].key)
        }
        index = end
    }
    return keys
}

/** Keep the original tool/step cards and their keys when a group is expanded. */
internal fun foldCompletedTools(
    items: List<ChatFeedItem>,
    streamingReplies: Set<String>,
    expandedKeys: Set<String>,
    minimum: Int
): List<ChatFeedItem> = buildList {
    var index = 0
    while (index < items.size) {
        val msgId = foldableMessageId(items[index], streamingReplies)
        if (msgId == null) {
            add(items[index++])
            continue
        }
        var end = index + 1
        while (end < items.size && foldableMessageId(items[end], streamingReplies) == msgId) {
            end++
        }
        val count = end - index
        if (count < minimum) {
            addAll(items.subList(index, end))
        } else {
            val slice = items.subList(index, end)
            val categoryCounts = summarizeCategories(slice)
            val group = ChatFeedItem.CompletedTools(
                firstBlockKey = items[index].key,
                count = count,
                expanded = items[index].key in expandedKeys,
                categoryCounts = categoryCounts,
                isRunning = false
            )
            add(group)
            if (group.expanded) addAll(slice)
        }
        index = end
    }
}

private fun foldableMessageId(item: ChatFeedItem, streamingReplies: Set<String>): String? = when (item) {
    is ChatFeedItem.AssistantBlock -> {
        if (item.messageId !in streamingReplies && item.isCompletedTool()) item.messageId else null
    }
    is ChatFeedItem.Structured -> {
        if (item.messageId !in streamingReplies && item.isFoldableStep()) item.messageId else null
    }
    else -> null
}

private fun summarizeCategories(items: List<ChatFeedItem>): List<OperationSummaryCount> {
    val counts = LinkedHashMap<ToolSemanticCategory, Int>()
    for (item in items) {
        val cat = when (item) {
            is ChatFeedItem.AssistantBlock -> {
                val tool = (item.block as? MarkdownBlock.AgentTool)?.toolCall
                tool?.toolType?.toSemanticCategory(tool.name, tool.command) ?: ToolSemanticCategory.OTHER
            }
            is ChatFeedItem.Structured -> when (item.block) {
                is StructuredBlock.ToolExecution -> item.block.category
                is StructuredBlock.FileDiff -> ToolSemanticCategory.EDIT_FILE
                is StructuredBlock.SubagentActivity -> ToolSemanticCategory.SUBAGENT
                is StructuredBlock.PlanProgress -> ToolSemanticCategory.PLAN
                else -> ToolSemanticCategory.OTHER
            }
            else -> ToolSemanticCategory.OTHER
        }
        counts[cat] = (counts[cat] ?: 0) + 1
    }
    return counts.entries.map { OperationSummaryCount(it.key, it.value) }
}

private fun ChatFeedItem.AssistantBlock.isCompletedTool(): Boolean {
    val tool = (block as? MarkdownBlock.AgentTool)?.toolCall ?: return false
    return tool.status == "SUCCESS" && tool.questionnaire == null &&
        tool.toolType != ToolType.ASK_CHOICE && tool.toolType != ToolType.GENERATE_IMAGE &&
        tool.toolType != ToolType.SYSTEM_NOTIFICATION && tool.name != "system_notice" &&
        !tool.output.startsWith("data:image/", ignoreCase = true) &&
        !tool.output.startsWith("file://", ignoreCase = true)
}

private fun ChatFeedItem.Structured.isFoldableStep(): Boolean = when (val b = block) {
    is StructuredBlock.FileDiff -> b.status == ExecutionState.SUCCESS
    is StructuredBlock.SubagentActivity -> b.status == ExecutionState.SUCCESS
    is StructuredBlock.PlanProgress -> b.status == ExecutionState.SUCCESS
    else -> false
}

object ChatFeedCache {
    private const val MAX_CACHE_ENTRIES = 240

    private val lock = Any()
    private val lruCache = object : LinkedHashMap<String, List<ChatFeedItem>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ChatFeedItem>>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val keysByConversation = HashMap<String, MutableSet<String>>()

    fun getOrParse(msg: ChatMessage): List<ChatFeedItem> {
        val cacheKey = buildCacheKey(msg)
        synchronized(lock) {
            lruCache[cacheKey]?.let { return it }
        }

        val msgItems = parseMessageItems(msg, isStreaming = false)

        synchronized(lock) {
            lruCache[cacheKey] = msgItems
            if (msg.conversationId.isNotBlank()) {
                keysByConversation.getOrPut(msg.conversationId) { HashSet() }.add(cacheKey)
            }
        }
        return msgItems
    }

    private fun buildCacheKey(msg: ChatMessage): String {
        val structHash = if (msg.structuredBlocks.isNotEmpty()) msg.structuredBlocks.hashCode() else 0
        val usageHash = msg.turnUsage?.hashCode() ?: msg.tokenUsage?.hashCode() ?: 0
        return "${msg.conversationId}|${msg.id}|${msg.content.length}:${msg.content.hashCode()}|${msg.toolCalls.size}:${msg.toolCalls.hashCode()}|${msg.thoughtText?.hashCode() ?: 0}|$structHash|$usageHash"
    }

    private fun parseMessageItems(msg: ChatMessage, isStreaming: Boolean): List<ChatFeedItem> {
        val msgItems = mutableListOf<ChatFeedItem>()
        when (msg.role) {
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
                if (!isStreaming && (msg.content.isNotEmpty() || msg.structuredBlocks.isNotEmpty())) {
                    msgItems.add(ChatFeedItem.AssistantFooter(msg))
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
                    val md = sb.markdown.trim()
                    if (md.isNotBlank()) {
                        val parsed = parseMarkdownBlocks(md, emptyList())
                        for (i in parsed.indices) {
                            out.add(
                                ChatFeedItem.AssistantBlock(
                                    messageId = msg.id,
                                    blockIndex = blockIdx++,
                                    block = parsed[i],
                                    isFirst = blockIdx == 1,
                                    isLast = false,
                                    isIntermediate = sb.isIntermediate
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
                                inputRaw = sb.toolCall.inputRaw ?: sb.argumentsRaw?.takeIf { sb.toolCall.interactionType == "opencode" }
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
                            status = "SUCCESS",
                            output = sb.content,
                            exitCode = 0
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
            for (i in blocks.indices) {
                out.add(
                    ChatFeedItem.AssistantBlock(
                        messageId = msg.id,
                        blockIndex = i,
                        block = blocks[i],
                        isFirst = i == 0,
                        isLast = i == blocks.lastIndex
                    )
                )
            }
        }
    }

    /**
     * Prewarm markdown blocks asynchronously on Dispatchers.Default for the most recent
     * window of messages (last 12 messages by default) so the UI thread has zero parsing work
     * during composition, without wasting memory/CPU on the entire chat history.
     */
    fun prewarm(messages: List<ChatMessage>, windowSize: Int = 12, isDark: Boolean = true) {
        if (messages.isEmpty()) return
        val targetMessages = if (messages.size > windowSize) messages.takeLast(windowSize) else messages
        for (msg in targetMessages) {
            if (!msg.isStreaming) {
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
    ): List<ChatFeedItem> {
        val result = ArrayList<ChatFeedItem>(messages.size * 3)
        val seenKeys = HashSet<String>()

        fun addItem(item: ChatFeedItem) {
            if (seenKeys.add(item.key)) {
                result.add(item)
            }
        }

        var lastDay: String? = null
        var lastPromptAt = 0L
        var lastModel: String? = null
        // where the latest prompt's items start: a model divider goes right before that prompt
        var promptStart = -1
        for (msg in messages) {
            if (dividers && msg.role == MessageRole.USER) {
                val day = dayKey(msg.createdAt)
                if (day != lastDay) {
                    addItem(ChatFeedItem.Divider("day_$day", dayLabel(msg.createdAt)))
                    lastDay = day
                } else if (lastPromptAt > 0 && msg.createdAt - lastPromptAt >= GAP_DIVIDER_MS) {
                    addItem(ChatFeedItem.Divider("gap_${msg.id}", dayLabel(msg.createdAt)))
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
                val parsed = getOrParse(msg)
                for (item in parsed) {
                    addItem(item)
                }
            } else {
                val hasActiveRunningTool = msg.toolCalls.any {
                    it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE"
                }
                val liveItems = parseMessageItems(msg, isStreaming = true)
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
            keysByConversation.remove(conversationId)?.forEach { lruCache.remove(it) }
        }
    }

    fun clear() {
        synchronized(lock) {
            lruCache.clear()
            keysByConversation.clear()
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
