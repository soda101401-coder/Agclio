package com.agclio.ui.team

internal enum class AutonomousChatPace(val followUps: Int) {
    QUIET(1), BALANCED(2), LIVELY(19)
}

internal data class ParsedGroupReply(
    val visibleText: String,
    val silent: Boolean,
    val stopRelay: Boolean,
    val replyTo: TeamDotReplyRef?,
    val handoffTo: String? = null,
)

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
    private val LOW_VALUE_FILLER_REGEX = Regex(
        """^(?:i\s+(?:have|don'?t have)\s+(?:nothing|anything)\s+(?:to add|new)|nothing to add|no further comments?|passing(?: on this)?|i'?ll pass|我?没(?:什么)?(?:好|要)?补充(?:的)?|先不插嘴了?|同意[，,]?\s*没补充)[.!。！~]*$""",
        RegexOption.IGNORE_CASE,
    )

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

    fun parseFinalReply(
        raw: String,
        allowSilentPass: Boolean,
        transcriptRefs: Map<String, TeamDotReplyRef>,
        suppressFiller: Boolean = true,
        workHandoff: Boolean = false,
    ): ParsedGroupReply {
        val nativeText = raw.trim()
        val markers = if (workHandoff) HANDOFF_MARKER.findAll(nativeText).toList() else emptyList()
        val marker = markers.singleOrNull()?.takeIf { it.range.last == nativeText.lastIndex }
        val trimmed = if (workHandoff) PARTIAL_HANDOFF.replace(HANDOFF_MARKER.replace(nativeText, ""), "").trim() else nativeText
        // A control-only, duplicate or nonterminal marker cannot hand off work.
        val handoffTo = marker?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() && trimmed.isNotBlank() }
        if (trimmed.isEmpty() || LEADING_SILENT_ONLY_REGEX.matches(trimmed)) {
            return ParsedGroupReply(
                visibleText = "",
                silent = allowSilentPass,
                stopRelay = false,
                replyTo = null,
            )
        }

        var working = trimmed
        var resolvedReplyTo: TeamDotReplyRef? = null
        val replyMatch = LEADING_REPLY_REGEX.find(working)
        if (replyMatch != null) {
            val rawId = replyMatch.groupValues[1].trim().lowercase()
            resolvedReplyTo = transcriptRefs[rawId] ?: transcriptRefs["#$rawId"]
            working = working.substring(replyMatch.range.last + 1).trimStart()
        }

        val stop = TRAILING_STOP_REGEX.find(working)?.groupValues?.get(1)
        working = TRAILING_STOP_REGEX.replace(working, "")
        working = PARTIAL_TRAILING_CONTROL_REGEX.replace(working, "").trim()

        val isSilent = allowSilentPass && (
            working.isBlank() ||
                LEADING_SILENT_ONLY_REGEX.matches(working) ||
                (suppressFiller && working.length <= 48 && LOW_VALUE_FILLER_REGEX.matches(working))
            )

        return ParsedGroupReply(
            visibleText = if (isSilent) "" else working,
            silent = isSilent,
            stopRelay = stop.equals("STOP", ignoreCase = true) || stop.equals("DONE", ignoreCase = true) ||
                (stop != null && working.isNotBlank() && !isSilent),
            replyTo = resolvedReplyTo,
            handoffTo = handoffTo.takeUnless { isSilent || working.isBlank() },
        )
    }
}
