package ai.antigem.core.voice

const val AGENT_TASK_TOOL_NAME = "dispatch_agent_task"

const val AGENT_TASK_TOOL_DESCRIPTION =
    "Delegate a concrete coding, file, terminal, search, or workspace task to the active background coding agent. " +
        "Call this only when the user asks to inspect, modify, build, run, or look up something in the project."

private const val TALKER_BRIDGE_ADDENDUM =
    "You are the voice interface for a coding workspace. Keep replies brief, natural, and spoken (1-2 short sentences), " +
        "and never read raw code, file paths, or markdown symbols aloud. Handle casual chat directly. " +
        "When the user asks for actual project work, briefly say you are checking on it, call $AGENT_TASK_TOOL_NAME " +
        "with a clear instruction, and summarize the returned result in 1-2 spoken sentences."

private const val CASCADED_VOICE_PREFIX =
    "[Live Voice Call — respond as yourself on a real phone call: " +
        "1) Speak naturally in 1-3 short, conversational sentences matching the user's language. " +
        "2) Never output markdown headings, bullet lists, tables, raw code blocks, or long file paths; phrase numbers and abbreviations as spoken words. " +
        "3) Answer questions directly. If the user asks for concrete workspace or coding work, execute it or delegate to a subagent/team member, then summarize the result in 1-2 brief spoken sentences.]"

private const val CASCADED_VOICE_DISCUSS_ONLY_PREFIX =
    "[Live Voice Call (Discussion-Only Mode) — respond as yourself on a real phone call: " +
        "1) Speak naturally in 1-3 short, conversational sentences matching the user's language. " +
        "2) Do NOT edit files, run terminal commands, or start long tool executions — focus purely on fast verbal discussion, brainstorming, and confirming plans. " +
        "3) Never output markdown headings, bullet lists, tables, raw code blocks, or raw file paths.]"

fun buildTalkerSystemPrompt(basePrompt: String, enableAgentBridge: Boolean): String {
    val trimmed = basePrompt.trim()
    if (!enableAgentBridge) return trimmed
    return if (trimmed.isEmpty()) TALKER_BRIDGE_ADDENDUM else "$trimmed\n\n$TALKER_BRIDGE_ADDENDUM"
}

fun formatCascadedVoicePrompt(
    userSpeech: String,
    conciseEnabled: Boolean,
    discussOnly: Boolean = false
): String {
    val trimmed = userSpeech.trim()
    if (trimmed.isEmpty()) return trimmed
    if (discussOnly) return "$CASCADED_VOICE_DISCUSS_ONLY_PREFIX\n\n$trimmed"
    if (!conciseEnabled) return trimmed
    return "$CASCADED_VOICE_PREFIX\n\n$trimmed"
}
