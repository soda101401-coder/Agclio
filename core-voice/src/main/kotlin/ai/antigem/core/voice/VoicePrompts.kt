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
    "[Voice mode: reply in natural, brief spoken language (1-3 short sentences), like a phone call. " +
        "Do not output markdown headings, bullet lists, tables, or raw code blocks unless explicitly asked. " +
        "Match the user's language. If the request needs code or file work, complete it directly and summarize the outcome in 1-2 spoken sentences.]"

fun buildTalkerSystemPrompt(basePrompt: String, enableAgentBridge: Boolean): String {
    val trimmed = basePrompt.trim()
    if (!enableAgentBridge) return trimmed
    return if (trimmed.isEmpty()) TALKER_BRIDGE_ADDENDUM else "$trimmed\n\n$TALKER_BRIDGE_ADDENDUM"
}

fun formatCascadedVoicePrompt(userSpeech: String, conciseEnabled: Boolean): String {
    val trimmed = userSpeech.trim()
    if (!conciseEnabled || trimmed.isEmpty()) return trimmed
    return "$CASCADED_VOICE_PREFIX\n\n$trimmed"
}
