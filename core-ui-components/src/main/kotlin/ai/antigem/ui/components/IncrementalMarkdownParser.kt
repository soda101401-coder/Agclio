package ai.antigem.ui.components

private val LIST_ITEM_START_REGEX = Regex("""^ {0,3}(?:[-+*]|\d{1,9}[.)])(?:[ \t]|$)""")
private val INDENTED_LINE_REGEX = Regex("""^(?: {4}|\t)""")
private val CHAT_TITLE_OPEN_REGEX = Regex("""<\s*chat_title""", RegexOption.IGNORE_CASE)
private val CHAT_TITLE_CLOSE_REGEX = Regex("""</chat_title>""", RegexOption.IGNORE_CASE)
private val HTML_BLOCK_TYPE1_OPEN_REGEX = Regex("""^ {0,3}<(pre|script|style|textarea)(?:[\s>]|$)""", RegexOption.IGNORE_CASE)
private val HTML_BLOCK_TYPE4_OPEN_REGEX = Regex("""^ {0,3}<![A-Za-z]""")

private fun isDefinitiveListTerminator(line: String, hasLineBreak: Boolean): Boolean {
    if (line.isEmpty()) return false
    val first = line[0]
    if (first == ' ' || first == '\t') return false
    if (hasLineBreak) {
        return !LIST_ITEM_START_REGEX.containsMatchIn(line)
    }
    // Line is still streaming without a newline: reject any leading char that could grow into a list marker.
    return first != '-' && first != '*' && first != '+' && first !in '0'..'9'
}

/**
 * Finds the largest top-level blank-line split offset in [text] (assumed to start in a clean
 * top-level parser state) such that freezing `text.substring(0, splitIndex)` and parsing
 * `text.substring(splitIndex) + anyFutureSuffix` produces the exact same blocks as parsing
 * `text + anyFutureSuffix` from scratch.
 *
 * Returns `0` when no 100% safe boundary exists.
 */
internal fun findSafeMarkdownSplitIndex(text: String): Int {
    if (text.isEmpty()) return 0

    var inError = false
    var inThought = false
    var inDollarMath = false
    var inBracketMath = false
    var fenceMarker: String? = null
    var fenceNative = false
    var inDetails = false
    var mediaCloseTag: String? = null
    var mediaLinesRemaining = 0
    var htmlCloseToken: String? = null
    var htmlCloseIgnoreCase = false
    var inChatTitle = false
    var awaitingPostChatTitleContent = false

    var inListOrIndented = false
    var sawBlankLine = false
    var lastSafeSplit = 0

    var pos = 0
    val len = text.length
    while (pos < len) {
        val lineStart = pos
        var lineEnd = pos
        while (lineEnd < len && text[lineEnd] != '\n' && text[lineEnd] != '\r') {
            lineEnd++
        }
        val hasLineBreak: Boolean
        val nextPos: Int
        if (lineEnd < len) {
            if (text[lineEnd] == '\r') {
                if (lineEnd + 1 < len && text[lineEnd + 1] == '\n') {
                    hasLineBreak = true
                    nextPos = lineEnd + 2
                } else if (lineEnd + 1 == len) {
                    // Trailing '\r' at EOF may be the first half of '\r\n' on the next append.
                    hasLineBreak = false
                    nextPos = len
                } else {
                    hasLineBreak = true
                    nextPos = lineEnd + 1
                }
            } else {
                hasLineBreak = true
                nextPos = lineEnd + 1
            }
        } else {
            hasLineBreak = false
            nextPos = len
        }

        var line = text.substring(lineStart, lineEnd)

        // Track <chat_title> ... </chat_title> stripping (which also consumes trailing whitespace).
        if (fenceMarker == null) {
            if (inChatTitle) {
                val closeMatch = CHAT_TITLE_CLOSE_REGEX.find(line)
                if (closeMatch != null) {
                    inChatTitle = false
                    val afterClose = line.substring(closeMatch.range.last + 1)
                    if (afterClose.isBlank()) {
                        awaitingPostChatTitleContent = true
                        sawBlankLine = false
                        pos = nextPos
                        continue
                    } else {
                        awaitingPostChatTitleContent = false
                        line = afterClose.trimStart()
                    }
                } else {
                    sawBlankLine = false
                    pos = nextPos
                    continue
                }
            } else if (line.contains('<') && CHAT_TITLE_OPEN_REGEX.containsMatchIn(line)) {
                val openMatch = CHAT_TITLE_OPEN_REGEX.find(line)!!
                val closeMatch = CHAT_TITLE_CLOSE_REGEX.find(line, openMatch.range.last + 1)
                if (closeMatch == null) {
                    inChatTitle = true
                    sawBlankLine = false
                    pos = nextPos
                    continue
                } else {
                    val afterClose = line.substring(closeMatch.range.last + 1)
                    if (afterClose.isBlank()) {
                        awaitingPostChatTitleContent = true
                        sawBlankLine = false
                        pos = nextPos
                        continue
                    } else {
                        awaitingPostChatTitleContent = false
                        line = line.replace(CHAT_TITLE_REGEX, "")
                    }
                }
            } else if (awaitingPostChatTitleContent && line.isNotBlank()) {
                awaitingPostChatTitleContent = false
            }
        }

        // Advance any open <video>/<audio> 20-line lookahead suppression window.
        val activeMediaClose = mediaCloseTag
        if (activeMediaClose != null) {
            mediaLinesRemaining--
            if (line.contains(activeMediaClose, ignoreCase = true) || mediaLinesRemaining <= 0) {
                mediaCloseTag = null
                mediaLinesRemaining = 0
                inListOrIndented = false
            }
        }

        // 1. Inside an open multi-line special block?
        if (inError) {
            if (line.contains("</error>", ignoreCase = true) || line.contains("<!-- /error -->", ignoreCase = true)) {
                inError = false
                inListOrIndented = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }
        if (inThought) {
            if (line.contains("</thought>", ignoreCase = true) || line.contains("<!-- /thought -->", ignoreCase = true)) {
                inThought = false
                inListOrIndented = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }
        if (inDollarMath) {
            if (line.contains("$$")) {
                inDollarMath = false
                inListOrIndented = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }
        if (inBracketMath) {
            if (line.contains("\\]")) {
                inBracketMath = false
                inListOrIndented = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }
        val activeFence = fenceMarker
        if (activeFence != null) {
            if (closesMarkdownFence(line, activeFence, fenceNative)) {
                fenceMarker = null
                fenceNative = false
                inListOrIndented = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }
        if (inDetails) {
            if (line.trimStart().startsWith("</details>", ignoreCase = true)) {
                inDetails = false
                inListOrIndented = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }
        val activeHtmlClose = htmlCloseToken
        if (activeHtmlClose != null) {
            if (line.contains(activeHtmlClose, ignoreCase = htmlCloseIgnoreCase)) {
                htmlCloseToken = null
                htmlCloseIgnoreCase = false
            }
            sawBlankLine = false
            pos = nextPos
            continue
        }

        // 2. Ground state: blank line?
        if (line.isBlank()) {
            if (hasLineBreak && !awaitingPostChatTitleContent && mediaCloseTag == null) {
                sawBlankLine = true
            }
            pos = nextPos
            continue
        }

        // 3. Ground state: non-blank line. Record lineStart if it immediately follows a safe blank-line boundary.
        if (sawBlankLine && lineStart > 0 && !awaitingPostChatTitleContent && mediaCloseTag == null) {
            val safeAgainstList = !inListOrIndented || isDefinitiveListTerminator(line, hasLineBreak)
            if (safeAgainstList) {
                lastSafeSplit = lineStart
                inListOrIndented = false
            }
        }
        sawBlankLine = false

        // 4. Inspect this non-blank line in the exact precedence order of parseMarkdownBlocksBody.
        val trimmed = line.trimStart()
        if (trimmed.startsWith('<')) {
            if (ERROR_START_REGEX.containsMatchIn(line)) {
                if (!line.contains("</error>", ignoreCase = true) && !line.contains("<!-- /error -->", ignoreCase = true)) {
                    inError = true
                }
                inListOrIndented = false
                pos = nextPos
                continue
            }
            if (THOUGHT_START_REGEX.containsMatchIn(line)) {
                if (!line.contains("</thought>", ignoreCase = true) && !line.contains("<!-- /thought -->", ignoreCase = true)) {
                    inThought = true
                }
                inListOrIndented = false
                pos = nextPos
                continue
            }
            if (TOOL_MARKER_REGEX.containsMatchIn(line) ||
                UNIFIED_TOOL_REGEX.containsMatchIn(line) ||
                CHOICE_REGEX.containsMatchIn(line) ||
                EXEC_CMD_REGEX.containsMatchIn(line) ||
                WEB_SEARCH_REGEX.containsMatchIn(line) ||
                READ_URL_REGEX.containsMatchIn(line)
            ) {
                inListOrIndented = false
                pos = nextPos
                continue
            }
        }

        if (trimmed.startsWith("$$")) {
            val firstLineContent = trimmed.removePrefix("$$")
            if (!(firstLineContent.endsWith("$$") && firstLineContent.length >= 2)) {
                inDollarMath = true
            }
            inListOrIndented = false
            pos = nextPos
            continue
        }

        if (trimmed.startsWith("\\[")) {
            val firstLineContent = trimmed.removePrefix("\\[")
            if (!firstLineContent.contains("\\]")) {
                inBracketMath = true
            }
            inListOrIndented = false
            pos = nextPos
            continue
        }

        val fenceLine = if (MARKDOWN_FENCE.containsMatchIn(line)) line else trimmed
        val fence = MARKDOWN_FENCE.find(fenceLine)
        val lang = fence?.let { fenceLine.substring(it.range.last + 1).trim() }.orEmpty()
        val nativeFence = isNativeFenceLanguage(lang)
        if (fence != null && (fenceLine == line || nativeFence) &&
            (fence.groupValues[1].first() == '~' || '`' !in lang)
        ) {
            fenceMarker = fence.groupValues[1]
            fenceNative = nativeFence
            inListOrIndented = false
            pos = nextPos
            continue
        }

        if (trimmed.startsWith("<details", ignoreCase = true)) {
            inDetails = true
            inListOrIndented = false
            pos = nextPos
            continue
        }

        if (trimmed.startsWith("<video", ignoreCase = true)) {
            if (!line.contains("</video>", ignoreCase = true)) {
                mediaCloseTag = "</video>"
                mediaLinesRemaining = 19
            }
            inListOrIndented = false
            pos = nextPos
            continue
        }

        if (trimmed.startsWith("<audio", ignoreCase = true)) {
            if (!line.contains("</audio>", ignoreCase = true)) {
                mediaCloseTag = "</audio>"
                mediaLinesRemaining = 19
            }
            inListOrIndented = false
            pos = nextPos
            continue
        }

        // CommonMark HTML blocks (Types 1-5) can span blank lines.
        if (trimmed.startsWith('<') && line.length - trimmed.length <= 3) {
            val type1 = HTML_BLOCK_TYPE1_OPEN_REGEX.find(line)
            if (type1 != null) {
                val closeTag = "</${type1.groupValues[1]}>"
                if (!line.contains(closeTag, ignoreCase = true)) {
                    htmlCloseToken = closeTag
                    htmlCloseIgnoreCase = true
                }
                pos = nextPos
                continue
            }
            when {
                trimmed.startsWith("<!--") -> {
                    if (!trimmed.substring(4).contains("-->")) {
                        htmlCloseToken = "-->"
                        htmlCloseIgnoreCase = false
                    }
                    pos = nextPos
                    continue
                }
                trimmed.startsWith("<?") -> {
                    if (!trimmed.substring(2).contains("?>")) {
                        htmlCloseToken = "?>"
                        htmlCloseIgnoreCase = false
                    }
                    pos = nextPos
                    continue
                }
                trimmed.startsWith("<![CDATA[") -> {
                    if (!trimmed.substring(9).contains("]]>")) {
                        htmlCloseToken = "]]>"
                        htmlCloseIgnoreCase = false
                    }
                    pos = nextPos
                    continue
                }
                HTML_BLOCK_TYPE4_OPEN_REGEX.containsMatchIn(line) -> {
                    if (!trimmed.substring(2).contains('>')) {
                        htmlCloseToken = ">"
                        htmlCloseIgnoreCase = false
                    }
                    pos = nextPos
                    continue
                }
            }
        }

        // Track loose-list and indented-code-block continuation risk across blank lines.
        if (LIST_ITEM_START_REGEX.containsMatchIn(line) || INDENTED_LINE_REGEX.containsMatchIn(line)) {
            inListOrIndented = true
        }

        pos = nextPos
    }

    return lastSafeSplit
}

/**
 * Stateful incremental prefix-caching parser for streaming Markdown replies.
 *
 * When [content] grows strictly by appending (`content.startsWith(previousContent)`) and
 * [toolCalls] is unchanged, previously finalized top-level blocks up to the last guaranteed-safe
 * blank-line boundary are reused and only the growing tail is parsed. Any non-append edit or
 * [toolCalls] update seamlessly resets and falls back to full [parseMarkdownBlocks].
 */
class IncrementalMarkdownParser {
    private var hasCachedCall: Boolean = false
    private var lastContent: String = ""
    private var lastToolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList()
    private var lastResult: List<MarkdownBlock> = emptyList()

    private var stableSplitIndex: Int = 0
    private val stableBlocks: MutableList<MarkdownBlock> = mutableListOf()
    private val stableHandledToolIds: MutableSet<String> = mutableSetOf()

    internal val cachedPrefixLength: Int
        get() = stableSplitIndex

    internal val cachedPrefixBlockCount: Int
        get() = stableBlocks.size

    fun reset() {
        hasCachedCall = false
        lastContent = ""
        lastToolCalls = emptyList()
        lastResult = emptyList()
        stableSplitIndex = 0
        stableBlocks.clear()
        stableHandledToolIds.clear()
    }

    fun parse(
        content: String,
        toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList()
    ): List<MarkdownBlock> {
        if (hasCachedCall && content == lastContent && toolCalls == lastToolCalls) {
            return lastResult
        }

        val isCleanAppend = hasCachedCall &&
            content.length >= lastContent.length &&
            content.startsWith(lastContent)

        if (!isCleanAppend) {
            stableSplitIndex = 0
            stableBlocks.clear()
            stableHandledToolIds.clear()

            val full = parseMarkdownBlocks(content, toolCalls)
            hasCachedCall = true
            lastContent = content
            lastToolCalls = toolCalls
            lastResult = full
            return full
        }

        val toolCallsChanged = toolCalls != lastToolCalls
        val toolsById = if (toolCallsChanged && toolCalls.isNotEmpty()) {
            toolCalls.associateBy { it.id }
        } else {
            null
        }
        if (toolsById != null) {
            for (i in stableBlocks.indices) {
                val block = stableBlocks[i]
                if (block is MarkdownBlock.AgentTool) {
                    val updated = toolsById[block.toolCall.id]
                    if (updated != null && updated != block.toolCall) {
                        stableBlocks[i] = MarkdownBlock.AgentTool(updated)
                    }
                }
            }
        }

        // If only toolCalls changed and content is identical, avoid re-parsing markdown prose.
        if (content == lastContent && toolCallsChanged) {
            val baseWithoutOrphans = lastResult.filterNot {
                it is MarkdownBlock.AgentTool && it.toolCall.id !in stableHandledToolIds &&
                    stableBlocks.none { s -> s is MarkdownBlock.AgentTool && s.toolCall.id == it.toolCall.id }
            }
            val patched = ArrayList<MarkdownBlock>(baseWithoutOrphans.size + toolCalls.size)
            for (block in baseWithoutOrphans) {
                if (block is MarkdownBlock.AgentTool && toolsById != null) {
                    val updated = toolsById[block.toolCall.id]
                    patched.add(if (updated != null) MarkdownBlock.AgentTool(updated) else block)
                } else {
                    patched.add(block)
                }
            }
            if (toolCalls.isNotEmpty()) {
                val existingIds = patched.mapNotNull { (it as? MarkdownBlock.AgentTool)?.toolCall?.id }.toSet()
                for (tc in toolCalls) {
                    if (tc.id !in existingIds) {
                        patched.add(MarkdownBlock.AgentTool(tc))
                    }
                }
            }
            lastToolCalls = toolCalls
            lastResult = patched
            return patched
        }

        // Incremental streaming path: only scan and parse the tail starting at stableSplitIndex.
        val tail = content.substring(stableSplitIndex)
        val delta = findSafeMarkdownSplitIndex(tail)
        val tailBlocks = if (delta > 0) {
            val newlyStableText = tail.substring(0, delta)
            val newlyStableBlocks = parseMarkdownBlocksBody(newlyStableText, toolCalls, stableHandledToolIds)
            stableBlocks.addAll(newlyStableBlocks)
            newlyStableBlocks.forEach { block ->
                if (block is MarkdownBlock.AgentTool) {
                    stableHandledToolIds.add(block.toolCall.id)
                }
            }
            stableSplitIndex += delta

            val remainingTail = tail.substring(delta)
            parseMarkdownBlocksBody(remainingTail, toolCalls, stableHandledToolIds)
        } else {
            parseMarkdownBlocksBody(tail, toolCalls, stableHandledToolIds)
        }

        val combined = if (stableBlocks.isEmpty() && toolCalls.isEmpty()) {
            tailBlocks
        } else {
            val merged = ArrayList<MarkdownBlock>(stableBlocks.size + tailBlocks.size + toolCalls.size)
            merged.addAll(stableBlocks)
            merged.addAll(tailBlocks)
            if (toolCalls.isNotEmpty()) {
                appendOrphanToolCalls(merged, toolCalls)
            }
            merged
        }

        hasCachedCall = true
        lastContent = content
        lastToolCalls = toolCalls
        lastResult = combined
        return combined
    }
}
