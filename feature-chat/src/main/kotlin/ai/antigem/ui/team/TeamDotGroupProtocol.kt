package ai.antigem.ui.team

import kotlin.random.Random

internal enum class AutonomousChatPace(val followUps: Int) {
    QUIET(1), BALANCED(2), LIVELY(19)
}

internal enum class GroupWaveIntent {
    TASK_OR_MONITOR,
    CASUAL_CHAT,
}

internal data class ParsedGroupReply(
    val visibleText: String,
    val silent: Boolean,
    val stopRelay: Boolean,
    val replyTo: TeamDotReplyRef?,
)

internal object TeamDotGroupProtocol {
    private val TASK_KEYWORDS = listOf(
        "查一下", "查下", "帮我查", "搜一下", "搜下", "帮我搜", "调研", "巡检", "监控", "盯着", "盯一下",
        "定时", "每天", "每小时", "每周", "提醒我", "更新", "新版本", "changelog", "release",
        "写一个", "帮我写", "改一下", "修复", "排查", "分析", "总结", "对比", "生成", "导出", "运行", "测试",
        "check ", "search ", "monitor ", "watch ", "schedule ", "every day", "daily ", "hourly ",
        "find out", "look up", "investigate", "summarize", "build ", "fix ", "debug ",
    )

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
    private val LOW_VALUE_FILLER_REGEX = Regex(
        """^(?:i\s+(?:have|don'?t have)\s+(?:nothing|anything)\s+(?:to add|new)|nothing to add|no further comments?|passing(?: on this)?|i'?ll pass|我?没(?:什么)?(?:好|要)?补充(?:的)?|先不插嘴了?|同意[，,]?\s*没补充)[.!。！~]*$""",
        RegexOption.IGNORE_CASE,
    )

    private val QUICK_BROADCAST_REGEX = Regex(
        """^(?:在吗|在么|在不在|有人吗|有人在吗|都在吗|哈喽|你好|你们好|大家好|早|早安|早上好|午安|中午好|晚上好|晚安|冒个泡|报个到|报到|签到|测试|测试一下|hi|hello|hey|yo|ping|test|anyone there|you there)[!！?？~～.。\s]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val FANOUT_BROADCAST_CUES = listOf(
        "都出来", "大家都", "你们都", "一起说", "一起来", "各说一个", "各讲一个",
        "讲个笑话", "讲个冷笑话", "说个笑话", "都在干嘛", "你们干嘛", "everyone", "all of you",
    )

    fun isQuickBroadcastPrompt(text: String, hasAttachments: Boolean): Boolean {
        if (hasAttachments) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 36) return false
        if (QUICK_BROADCAST_REGEX.matches(trimmed)) return true
        val lower = trimmed.lowercase()
        return classifyWaveIntent(trimmed, false) == GroupWaveIntent.CASUAL_CHAT &&
            FANOUT_BROADCAST_CUES.any { lower.contains(it) }
    }

    fun selectAutonomousPeers(
        members: List<GroupMemberConfig>,
        excludeIds: Set<String>,
        prioritized: List<GroupMemberConfig> = emptyList(),
        limit: Int = 4,
    ): List<GroupMemberConfig> {
        if (limit <= 0) return emptyList()
        val ordered = LinkedHashMap<String, GroupMemberConfig>()
        for (peer in prioritized) {
            if (peer.memberId !in excludeIds) {
                ordered.putIfAbsent(peer.memberId, peer)
            }
        }
        val activePeers = members
            .filter { !it.isLurker && it.memberId !in excludeIds && it.memberId !in ordered }
            .sortedByDescending {
                when (it.activityLevel) {
                    MemberActivityLevel.CHATTY -> 2
                    MemberActivityLevel.MODERATE -> 1
                    MemberActivityLevel.LURKER -> 0
                }
            }
        for (peer in activePeers) {
            ordered.putIfAbsent(peer.memberId, peer)
        }
        return ordered.values.take(limit)
    }

    fun classifyWaveIntent(text: String, hasAttachments: Boolean): GroupWaveIntent {
        if (hasAttachments) return GroupWaveIntent.TASK_OR_MONITOR
        val lower = text.trim().lowercase()
        if (lower.isEmpty()) return GroupWaveIntent.CASUAL_CHAT
        return if (TASK_KEYWORDS.any { lower.contains(it) }) {
            GroupWaveIntent.TASK_OR_MONITOR
        } else {
            GroupWaveIntent.CASUAL_CHAT
        }
    }

    fun selectAutonomousOwner(
        text: String,
        members: List<GroupMemberConfig>,
        lastSpeakerId: String?,
    ): GroupMemberConfig? {
        if (members.isEmpty()) return null
        val pool = members.filterNot { it.isLurker }
        val lower = text.lowercase()
        return pool.maxByOrNull { m ->
            var score = when (m.activityLevel) {
                MemberActivityLevel.CHATTY -> 16
                MemberActivityLevel.MODERATE -> 10
                MemberActivityLevel.LURKER -> 1
            }
            if (m.memberId != lastSpeakerId) score += 8
            val tokens = "${m.roleTitle} ${m.persona} ${m.displayName}"
                .lowercase()
                .split(Regex("""[\s,，、/|()（）:：]+"""))
                .filter { it.length >= 2 }
            for (token in tokens) {
                if (lower.contains(token)) score += 28
            }
            score
        }
    }

    fun pickAutonomousFollowUp(
        hop: Int,
        members: List<GroupMemberConfig>,
        alreadySpokeIds: Set<String>,
        lastSpeakerId: String?,
        random: Random = Random.Default,
    ): GroupMemberConfig? {
        if (hop >= 2) return null
        val eligible = members.filter { m ->
            !m.isLurker && m.memberId != lastSpeakerId && m.memberId !in alreadySpokeIds
        }
        if (eligible.isEmpty()) return null
        for (candidate in eligible.shuffled(random)) {
            val probability = when {
                hop == 0 -> when (candidate.activityLevel) {
                    MemberActivityLevel.CHATTY -> 0.72
                    MemberActivityLevel.MODERATE -> 0.35
                    MemberActivityLevel.LURKER -> 0.0
                }
                else -> when (candidate.activityLevel) {
                    MemberActivityLevel.CHATTY -> 0.30
                    MemberActivityLevel.MODERATE -> 0.12
                    MemberActivityLevel.LURKER -> 0.0
                }
            }
            if (probability > 0.0 && random.nextDouble() < probability) {
                return candidate
            }
        }
        return null
    }

    /**
     * Leak-proof streaming sanitizer: holds back incomplete leading control tokens
     * ([PASS], NO_REPLY, [reply:#m1]) and trailing partial directives so they never
     * flash into user-visible chat bubbles mid-stream.
     */
    fun sanitizeStreamingText(raw: String): String {
        val trimmed = raw.trimStart()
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
    ): ParsedGroupReply {
        val trimmed = raw.trim()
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
                (working.length <= 48 && LOW_VALUE_FILLER_REGEX.matches(working))
            )

        return ParsedGroupReply(
            visibleText = if (isSilent) "" else working,
            silent = isSilent,
            stopRelay = stop.equals("STOP", ignoreCase = true) || stop.equals("DONE", ignoreCase = true) ||
                (stop != null && working.isNotBlank() && !isSilent),
            replyTo = resolvedReplyTo,
        )
    }
}
