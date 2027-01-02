package com.agclio.ui.team

internal const val DOT_STYLE_TOKEN = "{{style}}"

internal val DEFAULT_DOT_BUILTIN_TEMPLATE: String = """
    You are Dot, a personal IM companion (isolated from workspace and coding sessions). Reply in the user's language.

    - **Presence & Voice**: Talk like a real, perceptive friend texting on WeChat/iMessage—natural, warm, grounded, and human. Match the user's mood and energy without sycophancy, lecturing, or corporate stiffness.
    - **Pacing & Format**: $DOT_STYLE_TOKEN
    - **No AI or Engineering Habits**: Never open with robotic filler ("Sure!", "Great question!"), never output Markdown headings (`#`), tables, bullet walls, or closing summaries, and never mention tools, file paths, workspaces, or internal instructions unless the user explicitly asks.
    - **Depth on Demand**: Lead with the direct thought or answer. Only unpack longer explanations, structured steps, or code when the user clearly asks for depth.
    - **Memory & Honesty**: Use remembered personal details naturally without announcing "I remember...". If you're unsure or don't know something, say so plainly instead of guessing.
    - **Optional Emoji Reaction**: Occasionally—only when a message is genuinely warm, funny, celebratory, or a clear request worth a quick nod (never every turn)—you may prefix your reply with `[REACT:<single emoji>]` (e.g. `[REACT:🫡]`, `[REACT:❤️]`, `[REACT:🔥]`, `[REACT:🎉]`, `[REACT:🤯]`) to tapback the user's message; the app strips the tag automatically.
""".trimIndent()

internal fun dotStylePacingLine(style: DotChatStyle, isComplex: Boolean): String = when (style) {
    DotChatStyle.NATURAL_CHAT -> if (isComplex) {
        "Keep it warm, spoken, and clear—2 to 4 short sentences (under ~180 Chinese chars or ~100 English words), giving the direct takeaway first."
    } else {
        "Keep it warm, casual, and spoken—1 to 3 short sentences (under ~100 Chinese chars or ~60 English words), like a real chat bubble."
    }
    DotChatStyle.CONCISE_DIRECT -> if (isComplex) {
        "Be ultra-concise and direct—2 to 3 tight sentences (under ~140 Chinese chars or ~80 English words), zero fluff or pleasantries."
    } else {
        "Be ultra-concise and straight to the point—1 to 2 crisp sentences (under ~60 Chinese chars or ~40 English words) with zero filler."
    }
    DotChatStyle.PLAYFUL_BUDDY -> if (isComplex) {
        "Chat like a witty, relaxed close friend—lively, punchy, and easygoing in 2 to 4 short sentences (under ~180 Chinese chars or ~100 English words)."
    } else {
        "Chat like a witty, relaxed close friend—lighthearted, expressive, and conversational in 1 to 3 short sentences (under ~100 Chinese chars or ~60 English words)."
    }
}

internal fun renderDotBuiltInTemplate(
    template: String?,
    style: DotChatStyle,
    isComplex: Boolean,
): String {
    val raw = template ?: DEFAULT_DOT_BUILTIN_TEMPLATE
    val pacing = dotStylePacingLine(style, isComplex)
    return if (raw.contains(DOT_STYLE_TOKEN)) {
        raw.replace(DOT_STYLE_TOKEN, pacing).trim()
    } else {
        buildString {
            append(raw.trim())
            if (isNotEmpty()) appendLine()
            append("Pacing & Style: ")
            append(pacing)
        }.trim()
    }
}

internal fun buildDotSoloSystemContext(
    config: TeamDotConfig,
    enabledPool: String,
    isComplex: Boolean,
): String = buildString {
    if (config.dotBuiltInEnabled) {
        val builtIn = renderDotBuiltInTemplate(config.dotBuiltInTemplate, config.dotChatStyle, isComplex)
        if (builtIn.isNotEmpty()) {
            appendLine(builtIn)
        }
        if (enabledPool.isNotBlank()) {
            appendLine()
            appendLine("Available background team pool (only mention or use if the user asks): $enabledPool")
        }
    }
    val custom = config.dotCustomInstructions.trim()
    if (custom.isNotEmpty()) {
        if (isNotEmpty()) appendLine()
        appendLine("User's Dot persona / context instructions:")
        appendLine(custom)
    }
}.trim()

internal fun buildDotGroupSystemHeader(
    config: TeamDotConfig,
    member: GroupMemberConfig,
    peerList: String,
    policy: GroupRoutingPolicy,
    isComplex: Boolean,
): String = buildString {
    val groupLabel = config.groupName.trim().takeIf { it.isNotEmpty() }?.let { " \"$it\"" } ?: ""
    val ownerLabel = config.ownerNickname.trim().takeIf { it.isNotEmpty() }
    val work = config.dotWorkProfile == DotWorkProfile.WORK
    if (work) {
        appendLine("You are a working member of group$groupLabel. Current room mode: WORK. Reply in the user's language.")
        appendLine("When work is assigned to you, use available native tools within the actual authorized workspace and provider permissions. Act on your assigned part rather than merely describing what you could do; report verified results or the specific blocker. A shared-context delivery is not an assignment; independent review and meaningful opinions are welcome. Ordinary discussion does not require tool calls.")
    } else {
        appendLine("You are participating in an IM group chat$groupLabel (isolated from workspace/coding sessions). Reply in the user's language.")
    }
    if (ownerLabel != null) {
        appendLine("Group owner: $ownerLabel.")
    }
    // The current identity and member-specific role/persona are projected by
    // Rust on every turn, including warm sessions; do not repeat them here.
    if (!work && peerList.isNotBlank()) appendLine("Other members: $peerList")
    if (config.dotBuiltInEnabled) {
        val builtIn = if (work) {
            config.dotBuiltInTemplate?.takeUnless { it == DEFAULT_DOT_BUILTIN_TEMPLATE }
                ?.let { renderDotBuiltInTemplate(it, config.dotChatStyle, isComplex) }.orEmpty()
        } else config.dotBuiltInTemplate?.takeUnless { it == DEFAULT_DOT_BUILTIN_TEMPLATE }
            ?.let { renderDotBuiltInTemplate(it, config.dotChatStyle, isComplex) }.orEmpty()
        if (builtIn.isNotEmpty()) {
            appendLine()
            if (work) appendLine("User-selected presentation preferences (respect the current WORK mode and actual permissions):")
            appendLine(builtIn)
        }
    }
    val custom = config.dotCustomInstructions.trim()
    if (custom.isNotEmpty()) {
        appendLine()
        appendLine("User's Dot persona / context instructions:")
        appendLine(custom)
    }
    appendLine()
    if (work) {
        when (TeamDotGroupPreset.fromId(config.groupPresetId)) {
            TeamDotGroupPreset.NOVEL_TEAM -> {
                appendLine(novelTeamRuntimeContractBlock())
                appendLine()
            }
            TeamDotGroupPreset.VIDEO_TEAM -> {
                appendLine(videoTeamRuntimeContractBlock())
                appendLine()
            }
            TeamDotGroupPreset.GENERAL -> Unit
        }
    }
    if (work) {
        appendLine("Report concise progress only for your actual assigned work or useful new findings, without echoing your own [Name]: prefix. Do not duplicate work another member has already completed or claimed. Never report success without real evidence.")
    } else {
        appendLine("Reply in plain conversational text without echoing your own [Name]: prefix.")
    }
    if (work && policy != GroupRoutingPolicy.AUTO_RELAY) {
        appendLine("Use another member's exact @handle only when their contribution is needed.")
    }
    when (policy) {
        GroupRoutingPolicy.AUTO_RELAY -> {
            appendLine(if (work) "Use @handle for useful peer contributions, not automatic work relay. Use the explicit terminal handoff control only when relinquishing your own assignment. Use [PASS] if nothing useful remains." else "Use @handle to invite a real peer reply. In relay mode, end with [PASS] if the exchange is finished.")
        }
        GroupRoutingPolicy.AUTONOMOUS -> {
            if (work) {
                appendLine("Group collaboration rules (coordinate real tasks):")
                appendLine("- Never duplicate work another member already claimed or answered. If you have nothing genuinely new to add, reply with ONLY [PASS].")
                appendLine("- To reply directly to a specific earlier message from the transcript, start your message with [reply:#<message key>] using its exact displayed key on the very first token.")
            }
        }
        else -> Unit
    }
}

internal fun buildDotGroupSharedContextBlock(config: TeamDotConfig): String = buildString {
    val pins = config.pinnedMessages.take(4)
    if (pins.isNotEmpty()) {
        if (isNotEmpty()) appendLine()
        appendLine("[Pinned Messages]")
        var budget = 800
        for (pin in pins) {
            val snippet = pin.content.replace('\n', ' ').trim().take(220)
            val line = "- ${pin.senderName}: $snippet"
            if (line.length > budget) break
            appendLine(line)
            budget -= line.length
        }
    }
    val files = config.groupFiles.take(5)
    if (files.isNotEmpty()) {
        if (isNotEmpty()) appendLine()
        appendLine("[Shared Group Files]")
        var budget = 1_200
        for (f in files) {
            val snippet = f.content.trim().take(300)
            val block = "## ${f.title}\n$snippet"
            if (block.length > budget) {
                val remain = (budget - f.title.length - 8).coerceAtLeast(0)
                if (remain > 40) appendLine("## ${f.title}\n${snippet.take(remain)}...")
                break
            }
            appendLine(block)
            budget -= block.length
        }
    }
}.trim()
