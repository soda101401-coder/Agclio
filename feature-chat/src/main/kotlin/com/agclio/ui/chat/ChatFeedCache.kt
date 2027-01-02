package com.agclio.ui.chat

import com.agclio.ui.components.isVisibleInChat
import androidx.compose.runtime.Immutable
import com.agclio.domain.model.ChatDisplayPolicy
import com.agclio.data.session.exactTranscriptChangedIndex
import com.agclio.domain.model.CanonicalTurnFeedSummary
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.OperationSummaryCount
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import com.agclio.ui.components.IncrementalMarkdownParser
import com.agclio.ui.components.MarkdownBlock
import com.agclio.ui.components.diagnosticText
import com.agclio.ui.components.diagnosticOnlyFooterText
import com.agclio.ui.components.parseMarkdownBlocks
import com.agclio.ui.components.toUiMarkdownBlock

internal fun turnExecutionFeedKey(anchor: String) = "completed_tools_$anchor"

@Immutable
sealed class ChatFeedItem(val key: String, val contentType: String) {
    @Immutable
    data class Summary(val message: ChatMessage) : ChatFeedItem("summary_${message.id}", "SUMMARY")
    @Immutable
    data class User(val message: ChatMessage, val stableClientKey: String? = null) : ChatFeedItem(
        stableClientKey?.let { "user-client_$it" } ?: "user_${message.id}",
        if (message.isSupplement) "SUPPLEMENT" else "USER",
    )
    @Immutable
    data class AssistantThinking(
        val messageId: String,
        val thoughtText: String,
        val durationMs: Long?,
        val isStreaming: Boolean,
        val blockId: String = "thought",
        val turnAnchorKey: String? = null
    ) : ChatFeedItem(turnAnchorKey?.let(::turnExecutionFeedKey) ?: "thought_${messageId}_$blockId", "THOUGHT")
    @Immutable
    data class AssistantBlock(
        val messageId: String,
        val blockIndex: Int,
        val block: MarkdownBlock,
        val isFirst: Boolean,
        val isLast: Boolean,
        val isIntermediate: Boolean = false,
        val nativeToolKey: String? = null,
    ) : ChatFeedItem(
        nativeToolKey?.let { "native_tool_$it" } ?: "block_${messageId}_$blockIndex",
        block.javaClass.simpleName,
    )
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
    ) : ChatFeedItem(turnExecutionFeedKey(firstBlockKey), "COMPLETED_TOOLS")
    @Immutable
    data class AssistantTyping(val messageId: String, val modelId: String) : ChatFeedItem("active_assistant_typing", "TYPING")
    @Immutable
    data class AssistantFooter(val message: ChatMessage, val diagnosticText: String? = null) : ChatFeedItem("footer_${message.id}", "FOOTER") {
        // The feed parser runs off the UI thread and caches completed rows.
        internal val previewPaths = if (message.isReplyFragment) emptyList() else modifiedPreviewPaths(message)
    }
    @Immutable
    data class TurnDiffSummary(val messageId: String, val block: StructuredBlock.FileDiff) : ChatFeedItem("turn_diff_summary_${messageId}_${block.id}", "TURN_DIFF_SUMMARY")
    @Immutable
    data class StreamingMessage(val message: ChatMessage) : ChatFeedItem("streaming_${message.id}", "STREAMING")
    /** A wavy-line divider with a label: a new day, or a model switch. */
    @Immutable
    data class Divider(val id: String, val label: String) : ChatFeedItem("divider_$id", "DIVIDER")
}

object ChatFeedCache {
    private const val MAX_CACHE_ENTRIES = 240

    private val lock = Any()
    private data class MessageKey(val conversationId: String, val id: String)
    private data class StreamKey(val message: MessageKey, val blockId: String?)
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
        private var retainedMessages: List<ChatMessage>? = null
        private var nextPrefixVersion = 0L
        private var lastVerifiedRawFeed: List<ChatFeedItem>? = null
        private var lastVerifiedPrefixInput: java.lang.ref.WeakReference<List<ChatMessage>>? = null
        private var lastVerifiedPrefixVersion = -1L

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
            val version: Long = 0L,
        ) {
            val feedKeys: Set<String> = feed.mapTo(HashSet()) { it.key }
        }
        internal var prefix: Prefix? = null
            set(value) {
                field = value
                lastVerifiedRawFeed = null
                lastVerifiedPrefixInput = null
                lastVerifiedPrefixVersion = -1L
            }
        private var displayedPrefix: DisplayPrefix? = null

        internal fun nextVersion(): Long = ++nextPrefixVersion

        internal fun prefixMessagesMatch(raw: Prefix, messages: List<ChatMessage>): Boolean {
            val previous = lastVerifiedPrefixInput?.get()
            if (prefix === raw && previous != null) {
                if (previous === messages) return true
                val changed = exactTranscriptChangedIndex(messages, previous)
                if (changed != null && changed >= raw.messages.size) return true
            }
            return raw.messages === messages ||
                raw.messages.indices.all { i ->
                    raw.messages[i] === messages[i] || raw.messages[i] == messages[i]
                }
        }

        // Only the builder calls this after copying the exact prefix and appending its tail.
        // All inserts (including model dividers) are at or after the ordinary prompt boundary.
        internal fun recordBuiltPrefix(messages: List<ChatMessage>, feed: List<ChatFeedItem>) {
            val raw = prefix ?: return
            lastVerifiedPrefixInput = java.lang.ref.WeakReference(messages)
            lastVerifiedRawFeed = feed
            lastVerifiedPrefixVersion = raw.version
        }

        private fun prefixFeedMatches(raw: Prefix, items: List<ChatFeedItem>): Boolean {
            if (lastVerifiedPrefixVersion == raw.version && lastVerifiedRawFeed === items) return true
            if (items.size < raw.feed.size) return false
            val matches = raw.feed === items ||
                raw.feed.indices.all { i -> raw.feed[i] === items[i] || raw.feed[i] == items[i] }
            if (matches) {
                lastVerifiedRawFeed = items
                lastVerifiedPrefixVersion = raw.version
            }
            return matches
        }

        private data class DisplayPrefix(
            val raw: Prefix,
            val policy: ChatDisplayPolicy,
            val expanded: Set<String>,
            val minimum: Int,
            val turnSummaries: Map<String, CanonicalTurnFeedSummary?>,
            val items: List<ChatFeedItem>,
        )

        private fun buildTurnSummaryIndex(): Map<String, CanonicalTurnFeedSummary?> {
            val msgs = retainedMessages ?: return emptyMap()
            var map: HashMap<String, CanonicalTurnFeedSummary?>? = null
            for (msg in msgs) {
                val summary = msg.turnFeedSummary
                if (summary == null && !msg.nativeTurnFeedProjection) continue
                val target = map ?: HashMap<String, CanonicalTurnFeedSummary?>().also { map = it }
                if (msg.nativeTurnFeedProjection) {
                    // Presence of a null value is a current-protocol receipt without
                    // a turn summary, not permission to parse the tool JSON again.
                    if (msg.id !in target) target[msg.id] = null
                    if (msg.role == MessageRole.USER && "user_${msg.id}" !in target) target["user_${msg.id}"] = null
                }
                if (summary != null) {
                    summary.turnAnchorMessageId?.takeIf(String::isNotBlank)?.let { target["user_$it"] = summary }
                    if (summary.firstAssistantMessageId.isNotBlank()) target[summary.firstAssistantMessageId] = summary
                    if (summary.lastAssistantMessageId.isNotBlank()) target[summary.lastAssistantMessageId] = summary
                }
            }
            return map ?: emptyMap()
        }

        internal fun applyDisplayPolicy(
            items: List<ChatFeedItem>, policy: ChatDisplayPolicy,
            expandedKeys: Set<String>, foldMinimum: Int
        ): List<ChatFeedItem> {
            val turnSummaries = buildTurnSummaryIndex()
            val raw = prefix
            val split = raw?.feed?.size ?: 0
            // The next ordinary prompt or divider is always visible and breaks tool groups.
            // Never split a group across the cached boundary.
            val next = items.getOrNull(split)
            if (raw == null || split == 0 ||
                (next !is ChatFeedItem.User && next !is ChatFeedItem.Divider) ||
                !prefixFeedMatches(raw, items)) {
                displayedPrefix = null
                return applyDisplayPolicyAndFolding(items, policy, expandedKeys, foldMinimum, turnSummaries)
            }
            val prev = displayedPrefix?.takeIf {
                it.policy == policy && it.expanded == expandedKeys && it.minimum == foldMinimum &&
                    it.turnSummaries == turnSummaries
            }
            val stable = when {
                prev != null && (prev.raw === raw || prev.raw.version == raw.version) -> prev.items
                prev != null &&
                    prev.raw.feed.size < raw.feed.size &&
                    raw.feed[prev.raw.feed.size].let { it is ChatFeedItem.User || it is ChatFeedItem.Divider } &&
                    prev.raw.feed.indices.all { i -> prev.raw.feed[i] === raw.feed[i] || prev.raw.feed[i] == raw.feed[i] } -> {
                    val delta = applyDisplayPolicyAndFolding(
                        raw.feed.subList(prev.raw.feed.size, raw.feed.size), policy, expandedKeys, foldMinimum, turnSummaries
                    )
                    (prev.items + delta).also {
                        displayedPrefix = DisplayPrefix(raw, policy, expandedKeys, foldMinimum, turnSummaries, it)
                    }
                }
                else -> applyDisplayPolicyAndFolding(
                    raw.feed, policy, expandedKeys, foldMinimum, turnSummaries
                ).also { displayedPrefix = DisplayPrefix(raw, policy, expandedKeys, foldMinimum, turnSummaries, it) }
            }
            val tail = applyDisplayPolicyAndFolding(
                items.subList(split, items.size), policy, expandedKeys, foldMinimum, turnSummaries
            )
            return stable + tail
        }

        internal fun retain(messages: List<ChatMessage>) {
            val previous = retainedMessages
            retainedMessages = messages
            if (previous != null && previous.size <= messages.size) {
                if (previous === messages) return
                val changed = exactTranscriptChangedIndex(messages, previous)
                if (changed != null &&
                    (changed == previous.size && messages.size == previous.size + 1 ||
                        changed in previous.indices && keyOf(previous[changed]) == keyOf(messages[changed]))) return
                // Unknown/remote lists still require an exact key check: content changes may
                // leave all previous message keys in the feed.
                // Content changes still go through getOrParse's full message comparison.
                val current = messages.iterator()
                if (previous.all { old ->
                        val next = current.next()
                        old === next || (old.id == next.id && old.conversationId == next.conversationId)
                    }) return
            }
            val keys = messages.mapTo(HashSet(), ::keyOf)
            items.keys.retainAll(keys)
            if (streamingParsers.isNotEmpty()) {
                streamingParsers.keys.removeAll { it.message !in keys }
            }
        }

        /** Snapshot immutable blocks on the parser's dispatcher; never parse again just to warm a cache. */
        internal fun completedCode(recent: List<ChatMessage>): List<MarkdownBlock.Code> = buildList {
            for (message in recent) {
                if (message.isStreaming) continue
                val cached = items[keyOf(message)] ?: continue
                if (cached.message != message) continue
                for (item in cached.items) {
                    val block = (item as? ChatFeedItem.AssistantBlock)?.block
                    if (block is MarkdownBlock.Code) add(block)
                }
            }
        }

        private val streamingParsers = HashMap<StreamKey, IncrementalMarkdownParser>()

        internal fun activeStreamingParserCount(): Int = streamingParsers.size

        internal fun parseStreamingMarkdown(
            message: ChatMessage,
            blockId: String?,
            content: String,
            toolCalls: List<ToolCall> = emptyList()
        ): List<MarkdownBlock> {
            val key = StreamKey(keyOf(message), blockId)
            val incremental = streamingParsers.getOrPut(key) { IncrementalMarkdownParser() }
            return incremental.parse(content, toolCalls)
        }

        private fun evictStreamingParsers(msgKey: MessageKey) {
            if (streamingParsers.isEmpty()) return
            streamingParsers.keys.removeAll { it.message == msgKey }
        }

        internal fun getOrParse(msg: ChatMessage): List<ChatFeedItem> {
            val key = keyOf(msg)
            items[key]?.takeIf { it.message === msg || it.message == msg }?.let { return it.items }
            val parsed = if (msg.isStreaming) {
                parseMessageItems(msg, isStreaming = true, sessionParser = this)
            } else {
                evictStreamingParsers(key)
                ChatFeedCache.getOrParse(msg)
            }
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

    private val legacyAttachedPathLine = Regex("(?m)^Attached file: (/[^\n]+)$")

    fun userRow(message: ChatMessage): ChatFeedItem.User {
        val collapsed = com.agclio.data.remote.PromptExpansion.collapse(message.content)
        val (withoutBlocks, extractedCards) = if (collapsed.contains("<attached-files>")) {
            com.agclio.data.files.AttachedFiles.extract(collapsed, message.id)
        } else {
            collapsed to emptyList()
        }
        val legacyPathCards = mutableListOf<com.agclio.domain.model.ChatAttachment>()
        val withoutLegacyPaths = if (withoutBlocks.contains("Attached file: /")) {
            legacyAttachedPathLine.replace(withoutBlocks) { match ->
                val rawPath = match.groupValues[1].trim()
                legacyPathCards.add(
                    com.agclio.data.files.AttachedFiles.toChatAttachment(
                        com.agclio.data.files.AttachedFiles.Ref(
                            path = rawPath,
                            mimeType = com.agclio.data.files.AttachedFiles.mimeOf(rawPath),
                            size = 0L,
                        ),
                        "${message.id}_legacy_${legacyPathCards.size}",
                    )
                )
                ""
            }.trim()
        } else {
            withoutBlocks
        }
        val shown = if (message.attachments.isNotEmpty() && withoutLegacyPaths.contains("Attached file: ")) {
            com.agclio.data.files.AttachedFiles.stripInlineText(withoutLegacyPaths, message.attachments).trim()
        } else {
            withoutLegacyPaths
        }
        val recovered = (extractedCards + legacyPathCards).filter { card ->
            message.attachments.none { existing ->
                (card.path.isNotBlank() && existing.path == card.path) ||
                    (card.name.isNotBlank() && existing.name == card.name)
            }
        }
        val mergedAttachments = if (recovered.isEmpty()) message.attachments else message.attachments + recovered
        return ChatFeedItem.User(
            if (shown == message.content && mergedAttachments === message.attachments) {
                message
            } else {
                message.copy(
                    content = shown,
                    sentContent = message.sentContent ?: message.content,
                    attachments = mergedAttachments,
                )
            }
        )
    }

    private fun parseMessageItems(
        msg: ChatMessage,
        isStreaming: Boolean,
        sessionParser: SessionParser? = null
    ): List<ChatFeedItem> {
        val msgItems = mutableListOf<ChatFeedItem>()
        when (msg.role) {
            MessageRole.SYSTEM -> {
                // Only explicitly projected receipts/errors are user-facing. Never expose system prompts.
                if (msg.structuredBlocks.singleOrNull() is StructuredBlock.CompactionEvent) {
                    msgItems.add(ChatFeedItem.Summary(msg))
                } else {
                    val errors = msg.structuredBlocks.filterIsInstance<StructuredBlock.ErrorDetail>()
                    if (errors.isNotEmpty()) emitStructuredBlocks(msg.copy(structuredBlocks = errors), false, msgItems)
                }
            }
            MessageRole.SUMMARY -> {
                msgItems.add(ChatFeedItem.Summary(msg))
            }
            MessageRole.USER -> msgItems.add(userRow(msg))
            MessageRole.ASSISTANT -> {
                if (msg.structuredBlocks.isNotEmpty()) {
                    emitStructuredBlocks(msg, isStreaming, msgItems, sessionParser)
                } else {
                    emitLegacyMarkdownBlocks(msg, isStreaming, msgItems, sessionParser)
                }
                if (!isStreaming) assistantResourceDeliveries(msg).forEach { delivery ->
                    msgItems.add(ChatFeedItem.Structured(messageId = msg.id, block = delivery))
                }
                val isolatedRawFailure = (msgItems.singleOrNull() as? ChatFeedItem.Structured)?.block.let {
                    it is StructuredBlock.RawEventFallback && it.status == ExecutionState.FAILED
                }
                if (!isStreaming && (msg.attachments.isNotEmpty() || !msg.isReplyFragment &&
                    (isolatedRawFailure || msgItems.any { !it.isExecutionStep() }) &&
                    (msg.content.isNotEmpty() || msg.structuredBlocks.isNotEmpty()))) {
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
        out: MutableList<ChatFeedItem>,
        sessionParser: SessionParser? = null
    ) {
        var blockIdx = 0
        val orderedBlocks = msg.structuredBlocks.inSequenceOrder()
        val lastBlock = orderedBlocks.lastOrNull()
        for (sb in orderedBlocks) {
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
                    if (sb.markdownBlocks.isNotEmpty() || md.isNotBlank()) {
                        val parsed = if (sb.canonicalMarkdownPresent || sb.markdownBlocks.isNotEmpty()) {
                            sb.markdownBlocks.map { it.toUiMarkdownBlock() }
                        } else if (isStreaming && sb === lastBlock && sessionParser != null) {
                            sessionParser.parseStreamingMarkdown(msg, sb.id, md)
                        } else {
                            parseProse(md, retain = !isStreaming || sb !== lastBlock)
                        }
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
                    val nativeToolKey = sb.nativeEventId?.takeIf(String::isNotBlank)?.let { eventId ->
                        val turnId = msg.nativeTurnId?.takeIf(String::isNotBlank) ?: msg.id
                        val trajectory = sb.toolCall.trajectoryId.orEmpty()
                        "${msg.conversationId.length}:${msg.conversationId}${turnId.length}:$turnId" +
                            "${trajectory.length}:$trajectory${eventId.length}:$eventId${sb.toolCallId}"
                    }
                    out.add(
                        ChatFeedItem.AssistantBlock(
                            messageId = msg.id,
                            blockIndex = blockIdx++,
                            block = MarkdownBlock.AgentTool(sb.toolCall.copy(
                                inputRaw = sb.toolCall.inputRaw ?: sb.argumentsRaw
                            )),
                            isFirst = blockIdx == 1,
                            isLast = false,
                            nativeToolKey = nativeToolKey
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
                is StructuredBlock.RawEventFallback -> {
                    if (sb.isVisibleInChat() && (sb.status == ExecutionState.FAILED ||
                            sb.status == ExecutionState.WAITING_APPROVAL || sb.status == ExecutionState.WAITING_INPUT)
                    ) {
                        out.add(ChatFeedItem.Structured(messageId = msg.id, block = sb))
                    }
                }
                is StructuredBlock.PlanProgress,
                is StructuredBlock.SubagentActivity,
                is StructuredBlock.FileDiff,
                is StructuredBlock.ArtifactDelivery,
                is StructuredBlock.CompactionEvent,
                is StructuredBlock.ModelSwitchEvent -> {
                    out.add(ChatFeedItem.Structured(messageId = msg.id, block = sb))
                }
            }
        }
    }

    // Native projections normally emit ascending sequences. Reuse their list on streaming updates.
    private fun List<StructuredBlock>.inSequenceOrder(): List<StructuredBlock> {
        if (size < 2) return this
        val blocks = iterator()
        var previous = blocks.next().sequence
        while (blocks.hasNext()) {
            val current = blocks.next().sequence
            if (current < previous) return sortedBy { it.sequence }
            previous = current
        }
        return this
    }

    /** Fallback path for legacy messages (e.g., Claude or older saved transcripts) without [ChatMessage.structuredBlocks]. */
    private fun emitLegacyMarkdownBlocks(
        msg: ChatMessage,
        isStreaming: Boolean,
        out: MutableList<ChatFeedItem>,
        sessionParser: SessionParser? = null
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
            val blocks = if (isStreaming && sessionParser != null) {
                sessionParser.parseStreamingMarkdown(msg, null, contentToParse, msg.toolCalls)
            } else {
                parseMarkdownBlocks(contentToParse, msg.toolCalls)
            }
            val lastToolIndex = blocks.indexOfLast { it is MarkdownBlock.AgentTool }
            for (i in blocks.indices) {
                val block = blocks[i]
                if (block is MarkdownBlock.AgentThought) {
                    out.add(ChatFeedItem.AssistantThinking(
                        messageId = msg.id,
                        thoughtText = block.thought,
                        durationMs = block.durationMs,
                        isStreaming = isStreaming && block.isStreaming,
                        blockId = "legacy_$i"
                    ))
                    continue
                }
                val isIntermediate = lastToolIndex >= 0 && i < lastToolIndex &&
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
                parser?.prefixMessagesMatch(saved, messages) == true
        }
        if (prefix == null) parser?.prefix = null
        if (prefix != null) result.addAll(prefix.feed)
        // A streaming update can reuse thousands of rows. Keep their deduplication
        // keys with the immutable prefix; only insert keys for the rebuilt tail.
        val prefixKeys = prefix?.feedKeys.orEmpty()

        fun addKey(key: String) = key !in prefixKeys && seenKeys.add(key)

        fun addItem(item: ChatFeedItem) {
            if (addKey(item.key)) {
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
                    lastDay, lastPromptAt, lastModel, selectedModelId, dividers, formatDay, modelName,
                    version = parser.nextVersion())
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
                    if (addKey(divider.key)) result.add(if (promptStart >= 0) promptStart else result.size, divider)
                }
                lastModel = msgModelId
            }
            // only the first reply after a prompt may put a divider before that prompt
            if (msg.role == MessageRole.ASSISTANT) promptStart = -1
            if (!msg.isStreaming) {
                val parsed = parser?.getOrParse(msg) ?: getOrParse(msg)
                // A reply segment before an injected instruction is not a separate completed answer.
                val nextIsSupplement = messages.getOrNull(index + 1)?.let { it.role == MessageRole.USER && it.isSupplement } == true
                val continuesWithAssistant = msg.role == MessageRole.ASSISTANT &&
                    hasContinuingAssistantInTurn(messages, index, parser)
                for (item in parsed) {
                    if (item is ChatFeedItem.AssistantFooter &&
                        item.message.attachments.isEmpty() &&
                        (nextIsSupplement || (continuesWithAssistant && item.diagnosticText == null))) continue
                    addItem(item)
                }
            } else {
                val liveItems = parser?.getOrParse(msg) ?: parseMessageItems(msg, isStreaming = true)
                if (liveItems.isNotEmpty()) {
                    for (item in liveItems) addItem(item)
                } else {
                    val hasActiveRunningTool = msg.toolCalls.any {
                        it.status == "RUNNING" || it.status == "PENDING_APPROVAL" || it.status == "AWAITING_CHOICE"
                    }
                    if (!hasActiveRunningTool) {
                        addItem(ChatFeedItem.AssistantTyping(msg.id, selectedModelId))
                    }
                }
            }
        }
        parser?.recordBuiltPrefix(messages, result)
        return result
    }

    /** True when a later assistant message in the same turn is still streaming or owns the turn's footer. */
    private fun hasContinuingAssistantInTurn(
        messages: List<ChatMessage>,
        index: Int,
        parser: SessionParser?,
    ): Boolean {
        for (nextIdx in (index + 1) until messages.size) {
            val candidate = messages[nextIdx]
            if ((candidate.role == MessageRole.USER && !candidate.isSupplement) ||
                candidate.role == MessageRole.SUMMARY
            ) {
                return false
            }
            if (candidate.role == MessageRole.ASSISTANT) {
                if (candidate.isStreaming) return true
                val nextParsed = parser?.getOrParse(candidate) ?: getOrParse(candidate)
                if (nextParsed.any { it is ChatFeedItem.AssistantFooter }) return true
            }
        }
        return false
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

    /**
     * Gemini-style compact timestamp for chat dividers:
     * - Today: "今天 · 23:43" / "Today · 23:43"
     * - Yesterday: "昨天 · 23:43" / "Yesterday · 23:43"
     * - Same year: "12月19日 · 23:29" / "Dec 19 · 23:29"
     * - Different year: "2025年12月19日 · 23:29" / "Dec 19, 2025 · 23:29"
     */
    internal fun formatGeminiDayLabel(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis(),
        locale: java.util.Locale = java.util.Locale.getDefault(),
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String {
        val target = java.util.Calendar.getInstance(timeZone, locale).apply { timeInMillis = millis }
        val now = java.util.Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMillis }
        val yesterday = (now.clone() as java.util.Calendar).apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }

        val timeStr = java.text.SimpleDateFormat("HH:mm", locale).apply {
            this.timeZone = timeZone
        }.format(java.util.Date(millis))

        val isZh = locale.language.equals("zh", ignoreCase = true)
        val sameDay = target.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
            target.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
        val isYesterday = target.get(java.util.Calendar.YEAR) == yesterday.get(java.util.Calendar.YEAR) &&
            target.get(java.util.Calendar.DAY_OF_YEAR) == yesterday.get(java.util.Calendar.DAY_OF_YEAR)

        val datePart = when {
            sameDay -> if (isZh) "今天" else "Today"
            isYesterday -> if (isZh) "昨天" else "Yesterday"
            target.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) -> {
                val pattern = if (isZh) "M月d日" else "MMM d"
                java.text.SimpleDateFormat(pattern, locale).apply {
                    this.timeZone = timeZone
                }.format(java.util.Date(millis))
            }
            else -> {
                val pattern = if (isZh) "yyyy年M月d日" else "MMM d, yyyy"
                java.text.SimpleDateFormat(pattern, locale).apply {
                    this.timeZone = timeZone
                }.format(java.util.Date(millis))
            }
        }
        return "$datePart · $timeStr"
    }

    private fun dayLabel(millis: Long): String = formatGeminiDayLabel(millis)
}

@Immutable
data class ConversationScrollPosition(
    val index: Int,
    val offset: Int,
    val isNearBottom: Boolean,
    val itemKey: String? = null,
)

object ConversationScrollCache {
    private val scrollPositions = java.util.concurrent.ConcurrentHashMap<String, ConversationScrollPosition>()

    fun save(convId: String, index: Int, offset: Int, isNearBottom: Boolean, itemKey: String? = null) {
        if (convId.isBlank() || convId == "empty") return
        scrollPositions[convId] = ConversationScrollPosition(index, offset, isNearBottom, itemKey)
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
