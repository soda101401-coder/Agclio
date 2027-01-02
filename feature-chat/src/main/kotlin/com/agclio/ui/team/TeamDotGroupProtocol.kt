package com.agclio.ui.team

internal enum class AutonomousChatPace(val followUps: Int) {
    QUIET(1), BALANCED(2), LIVELY(19)
}

internal object TeamDotGroupProtocol {
    private val LEADING_REPLY_REGEX = Regex(
        """^\s*\[\[?\s*reply(?:_to)?\s*[:#]\s*#?([A-Za-z0-9_-]{1,24})\s*\]?\]\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_SILENT_ONLY_REGEX = Regex(
        """^\s*(?:\[\[?\s*(?:PASS|SKIP|NO_REPLY|HEARTBEAT_OK)\s*\]?\]|NO_REPLY|HEARTBEAT_OK)(?:[\s.!。！]*(?:\[\[?\s*(?:PASS|SKIP|NO_REPLY|HEARTBEAT_OK)\s*\]?\]|NO_REPLY|HEARTBEAT_OK))*[\s.!。！]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_STOP_REGEX = Regex(
        """\s*\[\s*(PASS|DONE|SKIP|STOP)\s*\][.。!！]*\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val PARTIAL_LEADING_CONTROL_REGEX = Regex(
        """^\s*(?:\[\[?\s*(?:P(?:A(?:S(?:S)?)?)?|S(?:(?:K(?:I(?:P)?)?)|(?:T(?:O(?:P)?)?))?|D(?:O(?:N(?:E)?)?)?|R(?:E(?:P(?:L(?:Y(?:_(?:T(?:O)?)?)?)?)?)?)?(?:[:#]#?[A-Za-z0-9_-]{0,24})?|N(?:O(?:_(?:R(?:E(?:P(?:L(?:Y)?)?)?)?)?)?)?)?|N(?:O(?:_(?:R(?:E(?:P(?:L(?:Y)?)?)?)?)?)?)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val PARTIAL_TRAILING_CONTROL_REGEX = Regex(
        """\s*\[(?:P(?:A(?:S(?:S)?)?)?|D(?:O(?:N(?:E)?)?)?|S(?:(?:K(?:I(?:P)?)?)|(?:T(?:O(?:P)?)?))?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val HANDOFF_MARKER = Regex("""\[handoff:@([^\]\r\n]{1,160})\]""", RegexOption.IGNORE_CASE)
    private val PARTIAL_HANDOFF = Regex("""\s*\[(?:h|ha|han|hand|hando|handof|handoff(?::@?[^\]\r\n]*)?)?$""", RegexOption.IGNORE_CASE)

    /**
     * Leak-proof streaming sanitizer: holds back incomplete leading control tokens
     * ([PASS], NO_REPLY, [reply:#m1]) and trailing partial directives so they never
     * flash into user-visible chat bubbles mid-stream.
     */
    fun sanitizeStreamingText(raw: String, workHandoff: Boolean = false): String {
        val trimmed = (if (workHandoff) PARTIAL_HANDOFF.replace(HANDOFF_MARKER.replace(raw, ""), "") else raw).trimStart()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= 64 && PARTIAL_LEADING_CONTROL_REGEX.matches(trimmed)) {
            return ""
        }
        if (LEADING_SILENT_ONLY_REGEX.matches(trimmed)) {
            return ""
        }
        var out = trimmed
        out = LEADING_REPLY_REGEX.replaceFirst(out, "")
        out = TRAILING_STOP_REGEX.replace(out, "")
        out = PARTIAL_TRAILING_CONTROL_REGEX.replace(out, "")
        // If after stripping leading [reply:#mX] the remainder is still a partial control token, hold it.
        if (out.trim().length <= 24 && PARTIAL_LEADING_CONTROL_REGEX.matches(out.trim())) {
            return ""
        }
        return out.trim()
    }

}
