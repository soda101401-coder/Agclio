package com.agclio.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.Image
import androidx.compose.ui.text.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.coroutines.flow.map

internal val THOUGHT_START_REGEX = Regex("<(?:!--\\s*)?thought(?:[:\\s]+(streaming))?(?:[:\\s]+(?:duration=)?[\"']?([0-9]+)[\"']?)?(?:\\s*--)?>", RegexOption.IGNORE_CASE)
private val THOUGHT_END_REGEX = Regex("<(?:!--\\s*)?/thought(?:\\s*--)?>", RegexOption.IGNORE_CASE)
internal val ERROR_START_REGEX = Regex("<(?:!--\\s*)?error(?:[:\\s]+([a-zA-Z0-9_-]+))?(?:\\s*--)?>", RegexOption.IGNORE_CASE)
private val ERROR_END_REGEX = Regex("<(?:!--\\s*)?/error(?:\\s*--)?>", RegexOption.IGNORE_CASE)
internal val TOOL_MARKER_REGEX = Regex("<!--\\s*tool_call:([a-zA-Z0-9_-]+)\\s*-->")
internal val UNIFIED_TOOL_REGEX = Regex("<tool_call\\s+name=[\"']?([a-zA-Z0-9_-]+)[\"']?\\s*>([\\s\\S]*?)</tool_call>", RegexOption.IGNORE_CASE)
internal val CHOICE_REGEX = Regex("<(ask_choices|user_choice)>([\\s\\S]*?)</(ask_choices|user_choice)>")
internal val EXEC_CMD_REGEX = Regex("<execute_command>([\\s\\S]*?)</execute_command>")
internal val WEB_SEARCH_REGEX = Regex("<web_search>([\\s\\S]*?)</web_search>")
internal val READ_URL_REGEX = Regex("<read_url>([\\s\\S]*?)</read_url>")
private val THOUGHT_BLOCK_REGEX = Regex(THOUGHT_START_REGEX.pattern + "[\\s\\S]*?" + THOUGHT_END_REGEX.pattern, RegexOption.IGNORE_CASE)
private val ERROR_BLOCK_REGEX = Regex(ERROR_START_REGEX.pattern + "[\\s\\S]*?" + ERROR_END_REGEX.pattern, RegexOption.IGNORE_CASE)
private val THOUGHT_DURATION_REGEX = Regex("""(?:duration=|:)([0-9]+)""", RegexOption.IGNORE_CASE)
private val SUMMARY_TAG_REGEX = Regex("</?summary>", RegexOption.IGNORE_CASE)
/** Response actions use the answer projection, never the complete execution transcript.
 * Unknown prose remains visible for providers without reliable phase metadata. */
fun responseTextForActions(message: com.agclio.domain.model.ChatMessage): String {
    if (message.structuredBlocks.isNotEmpty()) {
        return MemoryBlocks.strip(message.structuredBlocks.sortedBy { it.sequence }
            .filterIsInstance<com.agclio.domain.model.StructuredBlock.Text>()
            .filter { !it.isIntermediate || it.isFinal }
            .map { it.markdown }
            .joinToString("\n\n")).trim()
    }
    // The same legacy markers recognized by the Markdown parser, preserving the original prose.
    var content = message.content
    fun removeMarkers(regex: Regex) {
        val firstMatch = regex.find(content) ?: return
        // Use the parser's fence rules: literal examples inside code are not execution events.
        val codeRanges = mutableListOf<IntRange>()
        var offset = 0
        var openAt = 0
        var marker: String? = null
        var native = false
        for (line in content.split('\n')) {
            val current = marker
            if (current != null) {
                if (closesMarkdownFence(line, current, native)) {
                    codeRanges += openAt until (offset + line.length)
                    marker = null
                }
            } else {
                val candidateLine = if (MARKDOWN_FENCE.containsMatchIn(line)) line else line.trimStart()
                val fence = MARKDOWN_FENCE.find(candidateLine)
                val lang = fence?.let { candidateLine.substring(it.range.last + 1).trim() }.orEmpty()
                val nativeFence = isNativeFenceLanguage(lang)
                if (fence != null && (candidateLine == line || nativeFence) &&
                    (fence.groupValues[1].first() == '~' || '`' !in lang)) {
                    openAt = offset
                    marker = fence.groupValues[1]
                    native = nativeFence
                }
            }
            offset += line.length + 1
        }
        if (marker != null) codeRanges += openAt until content.length
        val matches = generateSequence(firstMatch, MatchResult::next).filter { match ->
            codeRanges.none { match.range.first in it || match.range.last in it }
        }.toList()
        for (match in matches.asReversed()) content = content.removeRange(match.range)
    }
    removeMarkers(THOUGHT_BLOCK_REGEX)
    removeMarkers(ERROR_BLOCK_REGEX)
    for (marker in listOf(TOOL_MARKER_REGEX, UNIFIED_TOOL_REGEX, CHOICE_REGEX,
        EXEC_CMD_REGEX, WEB_SEARCH_REGEX, READ_URL_REGEX)) removeMarkers(marker)
    return MemoryBlocks.strip(content).trim()
}

private val VIDEO_OPEN_TAG_REGEX = Regex("<video\\b[^>]*>", RegexOption.IGNORE_CASE)
private val AUDIO_OPEN_TAG_REGEX = Regex("<audio\\b[^>]*>", RegexOption.IGNORE_CASE)
private val SOURCE_TAG_REGEX = Regex("<source\\b[^>]*>", RegexOption.IGNORE_CASE)
private val HTML_SRC_ATTR_REGEX = Regex("""\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val HTML_TITLE_ATTR_REGEX = Regex("""\b(title|aria-label)\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
private val MARKDOWN_LINKED_IMAGE_REGEX = Regex("""^\s*\[!\[(.*?)\]\((.*?)\)\]\((.*?)\)\s*$""", RegexOption.IGNORE_CASE)
private val MARKDOWN_VIDEO_REGEX = Regex("^\\s*!\\[(.*?)\\]\\(([^\\s)]+\\.(?:mp4|webm|mov|m4v|3gp|mkv|m3u8)(?:\\?[^\\s)]*)?)\\)\\s*$", RegexOption.IGNORE_CASE)
private val MARKDOWN_AUDIO_REGEX = Regex(
    "^\\s*!\\[(.*?)\\]\\(((?:[^\\s)]+\\.(?:mp3|wav|m4a|ogg|oga|opus|flac|aac)(?:\\?[^\\s)]*)?|data:audio/[^\\s)]+))\\)\\s*$",
    RegexOption.IGNORE_CASE
)
private val MARKDOWN_IMAGE_URL_REGEX = Regex("""^\s*!\[(.*?)\]\(((?:https?://|file://|content://|data:image/)[^\s)]+)\)\s*$""", RegexOption.IGNORE_CASE)
private val MARKDOWN_IMAGE_PATH_REGEX = Regex("^\\s*!\\[(.*?)\\]\\(([^\\s)]+\\.(?:png|jpe?g|webp|gif|svg)(?:\\?[^\\s)]*)?)\\)\\s*$", RegexOption.IGNORE_CASE)
internal val CHAT_TITLE_REGEX = Regex("<chat_title>[\\s\\S]*?</chat_title>\\s*", RegexOption.IGNORE_CASE)
private val INFLIGHT_CHAT_TITLE_REGEX = Regex("<\\s*chat_title[\\s\\S]*", RegexOption.IGNORE_CASE)

private fun parseErrorPayloadToBlock(raw: String): MarkdownBlock.AgentError {
    try {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            val json = Json.parseToJsonElement(trimmed).jsonObject
            val title = json["title"]?.jsonPrimitive?.content ?: "智能体执行出错"
            val userMessage = json["userMessage"]?.jsonPrimitive?.content ?: ""
            val shortError = json["shortError"]?.jsonPrimitive?.content ?: ""
            val fullError = json["fullError"]?.jsonPrimitive?.content ?: ""
            val errorCode = json["errorCode"]?.jsonPrimitive?.intOrNull
            val errorId = json["errorId"]?.jsonPrimitive?.content ?: ""
            val rawJson = json["rawJson"]?.jsonPrimitive?.content ?: ""
            val action = json["action"]?.jsonPrimitive?.content
            return MarkdownBlock.AgentError(
                action = action,
                title = title,
                userMessage = userMessage,
                shortError = shortError,
                fullError = fullError,
                errorCode = errorCode,
                errorId = errorId,
                rawJson = rawJson
            )
        }
    } catch (_: Exception) {}

    val clean = raw.removePrefix("\u26A0\uFE0F").trim()
    val lines = clean.lines()
    val firstLine = lines.firstOrNull() ?: "智能体执行出错"
    val rest = if (lines.size > 1) lines.drop(1).joinToString("\n").trim() else ""
    val isStackOrTrace = rest.contains("stack trace", ignoreCase = true) || rest.contains("Wraps:", ignoreCase = true)
    return MarkdownBlock.AgentError(
        title = if (firstLine.length < 50 && !firstLine.contains('\n')) firstLine else "Execution Notice",
        userMessage = if (firstLine.length >= 50) firstLine else (if (rest.isNotBlank() && !isStackOrTrace) rest else firstLine),
        shortError = if (rest.isNotBlank() && !isStackOrTrace) rest else (if (firstLine.length >= 50) firstLine else ""),
        fullError = if (isStackOrTrace) rest else (if (clean.contains("stack trace", ignoreCase = true)) clean else "")
    )
}

internal val MARKDOWN_FENCE = Regex("^ {0,3}(`{3,}|~{3,})")

private val NATIVE_FENCE_LANGUAGES = setOf(
    "math", "latex", "katex", MemoryBlocks.LANG, "mermaid", "a2ui",
    "interactive_ui", "interactive_app", "html_app", "canvas_app", "widget", "ui", "mini_app"
)

internal fun isNativeFenceLanguage(language: String): Boolean =
    language.lowercase() in NATIVE_FENCE_LANGUAGES

internal fun closesMarkdownFence(line: String, marker: String, native: Boolean): Boolean {
    val candidateLine = if (native) line.trimStart() else line
    val fence = MARKDOWN_FENCE.find(candidateLine) ?: return false
    val candidate = fence.groupValues[1]
    return candidate.first() == marker.first() && candidate.length >= marker.length &&
        candidateLine.substring(fence.range.last + 1).isBlank()
}

fun parseMarkdownBlocks(
    rawText: String,
    toolCalls: List<com.agclio.domain.model.ToolCall> = emptyList()
): List<MarkdownBlock> {
    val result = parseMarkdownBlocksBody(rawText, toolCalls)
    if (toolCalls.isNotEmpty()) {
        appendOrphanToolCalls(result, toolCalls)
    }
    return result
}

internal fun parseMarkdownBlocksBody(
    rawText: String,
    toolCalls: List<com.agclio.domain.model.ToolCall>,
    initialHandledToolIds: Set<String> = emptySet()
): MutableList<MarkdownBlock> {
    val result = mutableListOf<MarkdownBlock>()

    // Filter out <chat_title> so it never appears in UI
    val cleanedText = if (rawText.contains('<')) {
        rawText.replace(CHAT_TITLE_REGEX, "").replace(INFLIGHT_CHAT_TITLE_REGEX, "")
    } else rawText

    val lines = cleanedText.lines()
    val prose = mutableListOf<String>()
    fun flushProse() {
        if (prose.isEmpty()) return
        result.addAll(parseMarkdownProse(prose))
        prose.clear()
    }

    fun addSpecial(block: MarkdownBlock) {
        flushProse()
        result.add(block)
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        // Fast-path for tool tags, errors & thoughts
        if (line.trimStart().startsWith('<')) {
            // -0.5. Structured Agent Error Block <!-- error -->...<!-- /error -->
            val errorStartMatch = ERROR_START_REGEX.find(line)
            if (errorStartMatch != null) {
                val errorLines = mutableListOf<String>()
                if (line.contains("</error>", ignoreCase = true) || line.contains("<!-- /error -->", ignoreCase = true)) {
                    val raw = line.replace(ERROR_START_REGEX, "").replace(ERROR_END_REGEX, "").trim()
                    if (raw.isNotBlank()) {
                        addSpecial(parseErrorPayloadToBlock(raw))
                    }
                    i++
                    continue
                }

                val firstLine = line.replace(ERROR_START_REGEX, "").trim()
                if (firstLine.isNotBlank()) errorLines.add(firstLine)

                i++
                while (i < lines.size) {
                    val curr = lines[i]
                    if (curr.contains("</error>", ignoreCase = true) || curr.contains("<!-- /error -->", ignoreCase = true)) {
                        val endContent = curr.replace(ERROR_END_REGEX, "").trim()
                        if (endContent.isNotBlank()) errorLines.add(endContent)
                        i++
                        break
                    }
                    errorLines.add(curr)
                    i++
                }

                val finalErrorPayload = errorLines.joinToString("\n").trim()
                if (finalErrorPayload.isNotBlank()) {
                    addSpecial(parseErrorPayloadToBlock(finalErrorPayload))
                }
                continue
            }

            // -1. Sequential Agent Thought Block <!-- thought -->...<!-- /thought --> or <thought>
            val thoughtStartMatch = THOUGHT_START_REGEX.find(line)
            if (thoughtStartMatch != null) {
                val isExplicitStreaming = line.contains(":streaming", ignoreCase = true) || line.contains(" streaming", ignoreCase = true)
                val durationMs = THOUGHT_DURATION_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: thoughtStartMatch.groupValues.getOrNull(2)?.toLongOrNull()
                val thoughtLines = mutableListOf<String>()

                if (line.contains("</thought>", ignoreCase = true) || line.contains("<!-- /thought -->", ignoreCase = true)) {
                    val raw = line.replace(THOUGHT_START_REGEX, "").replace(THOUGHT_END_REGEX, "").trim()
                    if (raw.isNotBlank()) {
                        addSpecial(MarkdownBlock.AgentThought(raw, durationMs, isStreaming = isExplicitStreaming))
                    }
                    i++
                    continue
                }

                val firstLine = line.replace(THOUGHT_START_REGEX, "").trim()
                if (firstLine.isNotBlank()) thoughtLines.add(firstLine)

                i++
                var closed = false
                while (i < lines.size) {
                    val curr = lines[i]
                    if (curr.contains("</thought>", ignoreCase = true) || curr.contains("<!-- /thought -->", ignoreCase = true)) {
                        val endContent = curr.replace(THOUGHT_END_REGEX, "").trim()
                        if (endContent.isNotBlank()) thoughtLines.add(endContent)
                        closed = true
                        i++
                        break
                    }
                    thoughtLines.add(curr)
                    i++
                }

                val finalThought = thoughtLines.joinToString("\n").trim()
                val isStreamingThought = isExplicitStreaming || !closed
                if (finalThought.isNotBlank()) {
                    addSpecial(MarkdownBlock.AgentThought(finalThought, durationMs, isStreaming = isStreamingThought))
                } else if (!closed || isExplicitStreaming) {
                    addSpecial(MarkdownBlock.AgentThought("Thinking...", durationMs, isStreaming = true))
                }
                continue
            }

            // 0. Inline Agent Tool Call Marker <!-- tool_call:ID --> or <tool_call>
            val toolMarkerMatch = TOOL_MARKER_REGEX.find(line)
            if (toolMarkerMatch != null) {
                val toolId = toolMarkerMatch.groupValues[1]
                val handledIds = buildSet {
                    addAll(initialHandledToolIds)
                    result.forEach { if (it is MarkdownBlock.AgentTool) add(it.toolCall.id) }
                }
                val targetStep = toolId.substringAfterLast("_")
                val matchedTool = toolCalls.find { it.id == toolId }
                    ?: toolCalls.find { tc ->
                        tc.id !in handledIds && tc.id.substringAfterLast("_") == targetStep
                    }
                    ?: toolCalls.find { tc ->
                        tc.id !in handledIds && (
                            com.agclio.data.remote.AgyHubClient.normalizeToolName(tc.name) == com.agclio.data.remote.AgyHubClient.normalizeToolName(toolId.substringBefore("_").removePrefix("tool_"))
                        )
                    }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                }
                i++
                continue
            }

            val unifiedToolMatch = UNIFIED_TOOL_REGEX.find(line)
            if (unifiedToolMatch != null) {
                val name = unifiedToolMatch.groupValues[1].trim().lowercase()
                val payload = unifiedToolMatch.groupValues[2].trim()
                if (name == "interactive_ui" || name == "render_ui" || name == "create_interactive_app" || name == "interactive_app") {
                    addSpecial(MarkdownBlock.InteractiveUi(htmlCode = payload))
                    i++
                    continue
                }
                val matchedTool = toolCalls.find { it.command == payload }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val choiceMatch = CHOICE_REGEX.find(line)
            if (choiceMatch != null) {
                val json = choiceMatch.groupValues[2].trim()
                val matchedTool = toolCalls.find { it.command == json && (it.name == "ask_choices" || it.name == "user_choice") }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val execCmdMatch = EXEC_CMD_REGEX.find(line)
            if (execCmdMatch != null) {
                val cmd = execCmdMatch.groupValues[1].trim()
                val matchedTool = toolCalls.find { it.command == cmd }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val webSearchMatch = WEB_SEARCH_REGEX.find(line)
            if (webSearchMatch != null) {
                val query = webSearchMatch.groupValues[1].trim()
                val matchedTool = toolCalls.find { it.command == query && it.name == "web_search" }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val readUrlMatch = READ_URL_REGEX.find(line)
            if (readUrlMatch != null) {
                val url = readUrlMatch.groupValues[1].trim()
                val matchedTool = toolCalls.find { it.command == url && it.name == "read_url" }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }
        }

        // 1. Math block starting with $$
        if (line.trimStart().startsWith("$$")) {
            val firstLineContent = line.trimStart().removePrefix("$$")
            if (firstLineContent.endsWith("$$") && firstLineContent.length >= 2) {
                // Single line $$ ... $$
                val math = firstLineContent.removeSuffix("$$").trim()
                addSpecial(MarkdownBlock.Math(latex = math, isDisplay = true))
                i++
                continue
            } else {
                // Multi-line $$ ... $$
                val mathLines = mutableListOf<String>()
                if (firstLineContent.isNotBlank()) mathLines.add(firstLineContent)
                i++
                while (i < lines.size && !lines[i].contains("$$")) {
                    mathLines.add(lines[i])
                    i++
                }
                if (i < lines.size) {
                    val lastLineContent = lines[i].substringBefore("$$").trim()
                    if (lastLineContent.isNotBlank()) mathLines.add(lastLineContent)
                    addSpecial(MarkdownBlock.Math(latex = mathLines.joinToString("\n").trim(), isDisplay = true))
                } else {
                    addSpecial(MarkdownBlock.Code(language = "latex", code = mathLines.joinToString("\n")))
                }
                i++
                continue
            }
        }

        // 2. Math block starting with \[
        if (line.trimStart().startsWith("\\[")) {
            val firstLineContent = line.trimStart().removePrefix("\\[")
            if (firstLineContent.contains("\\]")) {
                val math = firstLineContent.substringBefore("\\]").trim()
                addSpecial(MarkdownBlock.Math(latex = math, isDisplay = true))
                i++
                continue
            } else {
                val mathLines = mutableListOf<String>()
                if (firstLineContent.isNotBlank()) mathLines.add(firstLineContent)
                i++
                while (i < lines.size && !lines[i].contains("\\]")) {
                    mathLines.add(lines[i])
                    i++
                }
                if (i < lines.size) {
                    val lastLineContent = lines[i].substringBefore("\\]").trim()
                    if (lastLineContent.isNotBlank()) mathLines.add(lastLineContent)
                    addSpecial(MarkdownBlock.Math(latex = mathLines.joinToString("\n").trim(), isDisplay = true))
                } else {
                    addSpecial(MarkdownBlock.Code(language = "latex", code = mathLines.joinToString("\n")))
                }
                i++
                continue
            }
        }

        // 3. Fenced Code block starts: ``` (checks if language is math/latex/katex)
        val trimmedLine = line.trimStart()
        val fenceLine = if (MARKDOWN_FENCE.containsMatchIn(line)) line else trimmedLine
        val fence = MARKDOWN_FENCE.find(fenceLine)
        val lang = fence?.let { fenceLine.substring(it.range.last + 1).trim() }.orEmpty()
        val nativeFence = isNativeFenceLanguage(lang)
        if (fence != null && (fenceLine == line || nativeFence) &&
            (fence.groupValues[1].first() == '~' || '`' !in lang)
        ) {
            val marker = fence.groupValues[1]
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !closesMarkdownFence(lines[i], marker, nativeFence)) {
                codeLines.add(lines[i])
                i++
            }
            if ((lang.equals("math", ignoreCase = true) || lang.equals("latex", ignoreCase = true) || lang.equals("katex", ignoreCase = true)) && i < lines.size) {
                addSpecial(MarkdownBlock.Math(latex = codeLines.joinToString("\n"), isDisplay = true))
            } else if (MemoryBlocks.isMemoryLang(lang)) {
                // Agent memory: the bridge saves it, the chat shows a chip
                addSpecial(MarkdownBlock.MemoryChip(body = codeLines.joinToString("\n"), complete = i < lines.size))
            } else if (lang.equals("a2ui", ignoreCase = true)) {
                addSpecial(MarkdownBlock.A2Ui(json = codeLines.joinToString("\n").trim(), complete = i < lines.size))
            } else if (lang.equals("mermaid", ignoreCase = true) && i < lines.size) {
                addSpecial(MarkdownBlock.Mermaid(code = codeLines.joinToString("\n").trim()))
            } else if (lang.substringBefore(' ').trim().lowercase() in setOf("mcp_card", "plugin_card")) {
                addSpecial(
                    MarkdownBlock.McpCard(
                        json = codeLines.joinToString("\n").trim(),
                        complete = i < lines.size,
                    )
                )
            } else if (lang.substringBefore(' ').trim().lowercase() in setOf("interactive_ui", "interactive_app", "html_app", "canvas_app", "live_preview", "html_preview", "widget", "ui", "mini_app")) {
                val fenceTitle = lang.substringAfter(' ', "").trim().takeIf { it.isNotEmpty() }
                addSpecial(
                    MarkdownBlock.InteractiveUi(
                        htmlCode = codeLines.joinToString("\n").trim(),
                        title = fenceTitle ?: "交互式应用",
                        complete = i < lines.size,
                    )
                )
            } else {
                val rawBody = codeLines.joinToString("\n")
                val langToken = lang.substringBefore(' ').trim().lowercase()
                val langTitle = lang.substringAfter(' ', "").trim().takeIf { it.isNotBlank() }
                val isExplicitCopy = langToken == "copy" || langToken == "draft" || langToken == "prose"
                if (isExplicitCopy && rawBody.isNotBlank()) {
                    addSpecial(MarkdownBlock.CopyCard(title = langTitle, text = rawBody.trim()))
                } else {
                    addSpecial(MarkdownBlock.Code(language = lang, code = rawBody))
                }
            }
            i++
            continue
        }

        // 4. <details> and <summary> Collapsible Sections
        if (line.trimStart().startsWith("<details", ignoreCase = true)) {
            val isOpen = line.contains("open", ignoreCase = true)
            var summary = "Details"
            val bodyLines = mutableListOf<String>()
            i++

            while (i < lines.size && !lines[i].trimStart().startsWith("</details>", ignoreCase = true)) {
                val currLine = lines[i]
                if (currLine.trimStart().startsWith("<summary>", ignoreCase = true)) {
                    summary = currLine.replace(SUMMARY_TAG_REGEX, "").trim()
                } else {
                    bodyLines.add(currLine)
                }
                i++
            }
            addSpecial(MarkdownBlock.Details(summary = summary, body = bodyLines.joinToString("\n").trim(), defaultOpen = isOpen))
            i++
            continue
        }

        // 4b. HTML video: <video src="..."></video>, or <video> with <source src="..."> lines up to </video>
        if (line.trimStart().startsWith("<video", ignoreCase = true)) {
            var end = i
            while (end < lines.size && end - i < 20 && !lines[end].contains("</video>", ignoreCase = true)) end++
            // No closing tag (yet, while streaming): only the opening line counts
            if (end >= lines.size || end - i >= 20) end = i
            val html = lines.subList(i, end + 1).joinToString("\n")
            val openTag = VIDEO_OPEN_TAG_REGEX.find(html)?.value.orEmpty()
            val src = HTML_SRC_ATTR_REGEX.find(openTag)?.groupValues?.get(1)
                ?: SOURCE_TAG_REGEX.findAll(html).firstNotNullOfOrNull { HTML_SRC_ATTR_REGEX.find(it.value)?.groupValues?.get(1) }
            if (!src.isNullOrBlank()) {
                val title = HTML_TITLE_ATTR_REGEX.find(openTag)?.groupValues?.get(2).orEmpty()
                addSpecial(MarkdownBlock.Video(alt = title, url = src.trim()))
                i = end + 1
                continue
            }
        }

        // 4c. HTML audio: <audio src="..."></audio>, or <audio> with <source src="..."> lines up to </audio>
        if (line.trimStart().startsWith("<audio", ignoreCase = true)) {
            var end = i
            while (end < lines.size && end - i < 20 && !lines[end].contains("</audio>", ignoreCase = true)) end++
            // No closing tag (yet, while streaming): only the opening line counts
            if (end >= lines.size || end - i >= 20) end = i
            val html = lines.subList(i, end + 1).joinToString("\n")
            val openTag = AUDIO_OPEN_TAG_REGEX.find(html)?.value.orEmpty()
            val src = HTML_SRC_ATTR_REGEX.find(openTag)?.groupValues?.get(1)
                ?: SOURCE_TAG_REGEX.findAll(html).firstNotNullOfOrNull { HTML_SRC_ATTR_REGEX.find(it.value)?.groupValues?.get(1) }
            if (!src.isNullOrBlank()) {
                val title = HTML_TITLE_ATTR_REGEX.find(openTag)?.groupValues?.get(2).orEmpty()
                addSpecial(MarkdownBlock.Audio(alt = title, url = src.trim()))
                i = end + 1
                continue
            }
        }

        // 5a. Linked Markdown Images: [![alt](imgUrl)](linkUrl)
        val linkedImageMatch = MARKDOWN_LINKED_IMAGE_REGEX.find(line)
        if (linkedImageMatch != null) {
            val alt = linkedImageMatch.groupValues[1]
            val imgUrl = linkedImageMatch.groupValues[2]
            val linkUrl = linkedImageMatch.groupValues[3]
            val ytId = extractYouTubeVideoId(linkUrl) ?: extractYouTubeVideoId(imgUrl)
            if (ytId != null) {
                addSpecial(
                    MarkdownBlock.YouTubeVideo(
                        videoId = ytId,
                        originalUrl = if (linkUrl.isNotBlank()) linkUrl else "https://www.youtube.com/watch?v=$ytId",
                        title = alt.takeIf { it.isNotBlank() },
                        customThumbnailUrl = imgUrl.takeIf { it.isNotBlank() }
                    )
                )
            } else {
                addSpecial(MarkdownBlock.Image(alt = alt, url = imgUrl))
            }
            i++
            continue
        }

        // 5a-2. Video files: ![alt](path.mp4) plays; a link [alt](path.mp4) stays a link (models often write both).
        // .m3u8 = an HLS stream (e.g. a ClipPolish preview that plays while it renders); Android's player streams it.
        val videoMatch = MARKDOWN_VIDEO_REGEX.find(line)
        if (videoMatch != null) {
            addSpecial(MarkdownBlock.Video(alt = videoMatch.groupValues[1], url = videoMatch.groupValues[2]))
            i++
            continue
        }

        // 5a-3. Audio files: ![alt](path.mp3) or ![alt](data:audio/...) plays inline (must precede imageMatch).
        val audioMatch = MARKDOWN_AUDIO_REGEX.find(line)
        if (audioMatch != null) {
            addSpecial(MarkdownBlock.Audio(alt = audioMatch.groupValues[1], url = audioMatch.groupValues[2]))
            i++
            continue
        }

        // 5b. Standalone Markdown Images: ![alt](url)
        val imageMatch = MARKDOWN_IMAGE_URL_REGEX.find(line)
        if (imageMatch != null) {
            val alt = imageMatch.groupValues[1]
            val url = imageMatch.groupValues[2]
            val ytId = extractYouTubeVideoId(url)
            if (ytId != null) {
                addSpecial(
                    MarkdownBlock.YouTubeVideo(
                        videoId = ytId,
                        originalUrl = if (url.contains("youtube.com/watch") || url.contains("youtu.be")) url else "https://www.youtube.com/watch?v=$ytId",
                        title = alt.takeIf { it.isNotBlank() },
                        customThumbnailUrl = if (url.contains("img.youtube.com")) url else null
                    )
                )
            } else {
                addSpecial(MarkdownBlock.Image(alt = alt, url = url))
            }
            i++
            continue
        }

        // 5b. Standalone image markdown with a plain path: ![alt](path.jpg). A link [alt](path.jpg) stays a link: models
        // often write the image and a link to the same file, which would show the picture twice
        val linkImgMatch = MARKDOWN_IMAGE_PATH_REGEX.find(line)
        if (linkImgMatch != null) {
            val alt = linkImgMatch.groupValues[1]
            val url = linkImgMatch.groupValues[2]
            addSpecial(MarkdownBlock.Image(alt = alt, url = url))
            i++
            continue
        }

        prose.add(line)
        i++
    }
    flushProse()

    return result
}

internal fun appendOrphanToolCalls(
    result: MutableList<MarkdownBlock>,
    toolCalls: List<com.agclio.domain.model.ToolCall>
) {
    // Append any tool calls that were not explicitly embedded in the text
    val handledTools = result.filterIsInstance<MarkdownBlock.AgentTool>().map { it.toolCall }
    val handledToolIds = handledTools.map { it.id }.toSet()
    toolCalls.filter { it.id !in handledToolIds }.forEach { orphanTool ->
        val orphanNorm = com.agclio.data.remote.AgyHubClient.normalizeToolName(orphanTool.name)
        val alreadyCovered = handledTools.any {
            com.agclio.data.remote.AgyHubClient.normalizeToolName(it.name) == orphanNorm &&
                (it.command == orphanTool.command || it.command.isBlank() || orphanTool.command.isBlank())
        }
        if (!alreadyCovered) {
            result.add(MarkdownBlock.AgentTool(orphanTool))
        }
    }
}
