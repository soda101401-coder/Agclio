package ai.antigem.data.agent.team

private val dotThoughtOpen = Regex("""^[ \t]*<!--[ \t]*thought(?::streaming)?(?::[0-9]+)?[ \t]*-->""", RegexOption.IGNORE_CASE)
private val dotThoughtClose = Regex("""<!--[ \t]*/thought[ \t]*-->""", RegexOption.IGNORE_CASE)
private val dotThoughtPartialSuffix = Regex("""(?::(?:(?:streaming:)?[0-9]*|streaming)?)?[ \t]*-{0,2}""")
private val dotReplyFence = Regex("^ {0,3}(`{3,}|~{3,})")

/** Removes only the native transcript's internal thought comments from a Dot reply. */
fun dotVisibleReply(raw: String, streaming: Boolean = false): String {
    // Only a streaming reply can hide an unfinished comment opener.
    if (if (streaming) '<' !in raw else "<!--" !in raw) return raw
    var thought = false
    var fence: String? = null
    var offset = 0
    return buildString(raw.length) {
        while (offset < raw.length) {
            val newline = raw.indexOf('\n', offset)
            val end = if (newline < 0) raw.length else newline
            var line = raw.substring(offset, end)
            var removedThought = false
            offset = if (newline < 0) raw.length else newline + 1
            val openFence = fence
            if (openFence != null) {
                val marker = dotReplyFence.find(line)?.groupValues?.get(1)
                if (marker != null && marker.first() == openFence.first() &&
                    marker.length >= openFence.length && line.trimStart().drop(marker.length).isBlank()
                ) fence = null
            } else {
                while (true) {
                    if (thought) {
                        val close = dotThoughtClose.find(line) ?: break
                        removedThought = true
                        line = line.substring(close.range.last + 1)
                        thought = false
                        if (line.isBlank()) break
                    }
                    val marker = dotReplyFence.find(line)
                    if (marker != null) {
                        val run = marker.groupValues[1]
                        if (run.first() == '~' || '`' !in line.substring(marker.range.last + 1)) fence = run
                        break
                    }
                    val open = dotThoughtOpen.find(line) ?: break
                    thought = true
                    line = line.substring(open.range.last + 1)
                }
                if (thought || (removedThought && line.isBlank())) continue
                if (newline < 0 && fence == null && isDotThoughtPrefix(line, streaming)) continue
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
