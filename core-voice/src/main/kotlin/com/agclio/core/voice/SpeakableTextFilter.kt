package com.agclio.core.voice

/**
 * Converts Markdown/code-rich agent responses into clean, natural text suitable for TTS,
 * and splits text into incremental sentences or streaming clauses for low-latency playback.
 */
object SpeakableTextFilter {
    private val fencedCodeRegex = Regex("```[\\s\\S]*?```|~~~[\\s\\S]*?~~~")
    private val unclosedFenceRegex = Regex("(```|~~~)[\\s\\S]*$")
    private val imageRegex = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val linkRegex = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val urlRegex = Regex("https?://\\S+")
    private val inlineCodeRegex = Regex("`([^`]+)`")
    private val headingRegex = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
    private val blockquoteRegex = Regex("(?m)^\\s*>+\\s?")
    private val horizontalRuleRegex = Regex("(?m)^\\s*([-*_]\\s*){3,}$")
    private val tableSeparatorRegex = Regex("(?m)^\\s*\\|?(?:\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?\\s*$")
    private val tablePipeRegex = Regex("\\s*\\|\\s*")
    private val unorderedListRegex = Regex("(?m)^\\s*[-*+]\\s+")
    private val orderedListRegex = Regex("(?m)^\\s*\\d+[.)]\\s+")
    private val htmlTagRegex = Regex("<[^>]+>")
    private val emphasisRegex = Regex("(\\*\\*|__|~~|\\*|_)([^\\n*_~]+?)\\1")
    private val multiBlankLinesRegex = Regex("\\n{2,}")
    private val multiSpaceRegex = Regex("[ \\t]{2,}")

    private val commonAbbreviations = setOf(
        "mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.", "vs.", "etc.", "e.g.", "i.e.", "st."
    )

    private const val FIRST_CLAUSE_MIN_CJK_CHARS = 6
    private const val FIRST_CLAUSE_MIN_NON_WS_CHARS = 16

    fun toSpeakableText(raw: String, skipCodeBlocks: Boolean = true): String {
        if (raw.isBlank()) return ""
        var text = raw.replace("\r\n", "\n").replace('\r', '\n')

        if (skipCodeBlocks) {
            text = fencedCodeRegex.replace(text, "\n")
            text = unclosedFenceRegex.replace(text, "\n")
        } else {
            text = text.replace(Regex("(?m)^\\s*(```|~~~)[^\\n]*$"), "")
        }

        text = imageRegex.replace(text) { match ->
            match.groupValues[1].trim()
        }
        text = linkRegex.replace(text) { match ->
            match.groupValues[1].trim()
        }
        text = urlRegex.replace(text, "")
        text = inlineCodeRegex.replace(text) { match ->
            val inner = match.groupValues[1].trim()
            if (skipCodeBlocks && (inner.length > 48 || inner.contains('/') && inner.count { it == '/' } >= 3)) {
                ""
            } else {
                inner
            }
        }

        text = horizontalRuleRegex.replace(text, "\n")
        text = tableSeparatorRegex.replace(text, "\n")
        text = tablePipeRegex.replace(text, ", ")
        text = headingRegex.replace(text, "")
        text = blockquoteRegex.replace(text, "")
        text = unorderedListRegex.replace(text, "")
        text = orderedListRegex.replace(text, "")
        text = htmlTagRegex.replace(text, " ")

        // Run emphasis stripping twice to handle nested markers like ***word***.
        repeat(2) {
            text = emphasisRegex.replace(text) { it.groupValues[2] }
        }

        text = text.lines()
            .map { line -> multiSpaceRegex.replace(line.trim(), " ").trimStart(',', ' ') }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

        return multiBlankLinesRegex.replace(text, "\n").trim()
    }

    fun splitSentences(text: String): List<String> =
        splitStreamingChunks(text, aggressiveFirstClause = false)

    /** A sealed native item has a real boundary even when the model's turn continues. */
    internal fun readyStreamingChunks(text: String, isStreaming: Boolean, confirmedTail: Boolean): List<String> {
        val chunks = splitStreamingChunks(text, aggressiveFirstClause = true)
        return if (isStreaming && !confirmedTail) chunks.dropLast(1) else chunks
    }

    /**
     * Splits speakable text into chunks for streaming TTS playback.
     * When [aggressiveFirstClause] is enabled, the first chunk can flush early at soft clause
     * punctuation once a safe minimum character floor is reached (keeping trailing punctuation
     * for natural Kokoro/OpenAI prosody), then switches to hard sentence boundaries for later chunks.
     */
    fun splitStreamingChunks(text: String, aggressiveFirstClause: Boolean = true): List<String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyList()

        val result = mutableListOf<String>()
        val current = StringBuilder()

        var i = 0
        while (i < cleaned.length) {
            val ch = cleaned[i]
            if (ch == '\n') {
                flushSentence(current, result)
                i++
                continue
            }

            current.append(ch)
            val isAsciiEnd = ch == '.' || ch == '!' || ch == '?'
            val isCjkEnd = ch == '。' || ch == '！' || ch == '？'

            if (isCjkEnd) {
                i = absorbClosingPunctuation(cleaned, i, current)
                flushSentence(current, result)
            } else if (isAsciiEnd) {
                val next = cleaned.getOrNull(i + 1)
                val prev = cleaned.getOrNull(i - 1)
                val isDecimalOrVersion = ch == '.' && prev?.isDigit() == true && next?.isDigit() == true
                val isEllipsis = ch == '.' && (next == '.' || prev == '.')
                val isBoundary = next == null || next.isWhitespace() || isClosingPunctuation(next)
                if (!isDecimalOrVersion && !isEllipsis && isBoundary && !endsWithAbbreviation(current)) {
                    i = absorbClosingPunctuation(cleaned, i, current)
                    flushSentence(current, result)
                }
            } else if (aggressiveFirstClause && result.isEmpty() && isFirstClauseSoftBoundary(ch, cleaned, i, current)) {
                if (ch == '—' && cleaned.getOrNull(i + 1) == '—') {
                    current.append('—')
                    i++
                }
                i = absorbClosingPunctuation(cleaned, i, current)
                flushSentence(current, result)
            }
            i++
        }

        flushSentence(current, result)
        return result
    }

    private fun isFirstClauseSoftBoundary(ch: Char, cleaned: String, index: Int, buffer: StringBuilder): Boolean {
        val next = cleaned.getOrNull(index + 1) ?: return false
        val prev = cleaned.getOrNull(index - 1)
        val isSoftPunct = when (ch) {
            '，', '；', '：', '、' -> true
            '—' -> next != '—' || cleaned.getOrNull(index + 2) != null
            ',' -> !(prev?.isDigit() == true && next.isDigit()) && next.isWhitespace()
            ';' -> next.isWhitespace()
            ':' -> !(prev?.isDigit() == true && next.isDigit()) &&
                next != '/' &&
                (next.isWhitespace() || isCjkChar(next))
            else -> false
        }
        if (!isSoftPunct) return false

        var cjkCount = 0
        var nonWsCount = 0
        for (idx in 0 until buffer.length) {
            val c = buffer[idx]
            if (!c.isWhitespace()) {
                nonWsCount++
                if (isCjkChar(c)) cjkCount++
            }
        }
        return cjkCount >= FIRST_CLAUSE_MIN_CJK_CHARS || nonWsCount >= FIRST_CLAUSE_MIN_NON_WS_CHARS
    }

    private fun isCjkChar(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF'

    private fun isClosingPunctuation(ch: Char): Boolean =
        ch == '"' || ch == '\'' || ch == ')' || ch == '”' || ch == '’' || ch == '）' || ch == '」' || ch == '』'

    private fun absorbClosingPunctuation(cleaned: String, index: Int, buffer: StringBuilder): Int {
        var cursor = index
        val next = cleaned.getOrNull(cursor + 1)
        if (next != null && isClosingPunctuation(next)) {
            buffer.append(next)
            cursor++
        }
        return cursor
    }

    private fun endsWithAbbreviation(buffer: StringBuilder): Boolean {
        val token = buffer.toString().trimEnd().substringAfterLast(' ').lowercase()
        return token in commonAbbreviations
    }

    private fun flushSentence(buffer: StringBuilder, out: MutableList<String>) {
        val candidate = buffer.toString().trim()
        buffer.setLength(0)
        if (candidate.isNotEmpty()) {
            out.add(candidate)
        }
    }
}
