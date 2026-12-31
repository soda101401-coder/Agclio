package com.agclio.data.agent.team

private val dotInternalOpen = Regex(
    """^[ \t]*(?:<!--[ \t]*(thought)(?::streaming)?(?::[0-9]+)?[ \t]*-->|<(thought|execute_command|tool_call)(?:[ \t]+name=["']?[\w-]+["']?)?>)""",
    RegexOption.IGNORE_CASE,
)
private val dotInternalClose = mapOf(
    "thought" to Regex("""</thought>|<!--[ \t]*/thought[ \t]*-->""", RegexOption.IGNORE_CASE),
    "execute_command" to Regex("</execute_command>", RegexOption.IGNORE_CASE),
    "tool_call" to Regex("</tool_call>", RegexOption.IGNORE_CASE),
)
private val dotToolMarker = Regex("""^[ \t]*<!--[ \t]*tool_call:[\w-]+[ \t]*-->""")
private val dotThoughtPartialSuffix = Regex("""(?::(?:(?:streaming:)?[0-9]*|streaming)?)?[ \t]*-{0,2}""")
private val dotReplyFence = Regex("^ {0,3}(`{3,}|~{3,})")

/** Removes internal thought and tool markup outside fenced examples. */
fun dotVisibleReply(raw: String, streaming: Boolean = false): String {
    // Only a streaming reply can hide an unfinished comment opener.
    if ('<' !in raw) return raw
    var internalClose: Regex? = null
    var fence: String? = null
    var offset = 0
    return buildString(raw.length) {
        while (offset < raw.length) {
            val newline = raw.indexOf('\n', offset)
            val end = if (newline < 0) raw.length else newline
            var line = raw.substring(offset, end)
            var removedMarkup = false
            offset = if (newline < 0) raw.length else newline + 1
            val openFence = fence
            if (openFence != null) {
                val marker = dotReplyFence.find(line)?.groupValues?.get(1)
                if (marker != null && marker.first() == openFence.first() &&
                    marker.length >= openFence.length && line.trimStart().drop(marker.length).isBlank()
                ) fence = null
            } else {
                while (true) {
                    val closing = internalClose
                    if (closing != null) {
                        val close = closing.find(line) ?: break
                        removedMarkup = true
                        line = line.substring(close.range.last + 1)
                        internalClose = null
                        if (line.isBlank()) break
                    }
                    val marker = dotReplyFence.find(line)
                    if (marker != null) {
                        val run = marker.groupValues[1]
                        if (run.first() == '~' || '`' !in line.substring(marker.range.last + 1)) fence = run
                        break
                    }
                    val toolMarker = dotToolMarker.find(line)
                    if (toolMarker != null) {
                        removedMarkup = true
                        line = line.substring(toolMarker.range.last + 1)
                        continue
                    }
                    val open = dotInternalOpen.find(line) ?: break
                    val kind = open.groupValues[1].ifEmpty { open.groupValues[2] }.lowercase()
                    internalClose = dotInternalClose.getValue(kind)
                    line = line.substring(open.range.last + 1)
                }
                if (internalClose != null || (removedMarkup && line.isBlank())) continue
                if (newline < 0 && fence == null && (isDotThoughtPrefix(line, streaming) ||
                    (streaming && isDotToolPrefix(line)))) continue
            }
            append(line)
            if (newline >= 0) append('\n')
        }
    }
}

private fun isDotThoughtPrefix(line: String, streaming: Boolean): Boolean {
    val prefix = line.trimStart().lowercase()
    if (prefix.isEmpty()) return false
    if ("<!--".startsWith(prefix)) return streaming
    if (!prefix.startsWith("<!--")) return false
    val body = prefix.substring(4).trimStart()
    if ("thought".startsWith(body)) return streaming || body == "thought"
    if (!body.startsWith("thought")) return false
    val suffix = body.substring(7)
    return ":streaming".startsWith(suffix) || dotThoughtPartialSuffix.matches(suffix)
}

/** Until an internal tag is complete, do not flash its fragmented bytes into the bubble. */
private fun isDotToolPrefix(line: String): Boolean {
    val prefix = line.trimStart().lowercase()
    if (prefix.isEmpty()) return false
    if (listOf("<thought", "<execute_command", "<tool_call").any {
            it.startsWith(prefix) || (prefix.startsWith("$it ") && '>' !in prefix)
        }) return true
    if (!prefix.startsWith("<!--")) return false
    val body = prefix.substring(4).trimStart()
    return "tool_call:".startsWith(body) || (body.startsWith("tool_call:") && "-->" !in body)
}
