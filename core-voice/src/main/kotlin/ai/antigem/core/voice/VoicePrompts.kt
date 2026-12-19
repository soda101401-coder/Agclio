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
    "[Phone Call Turn — applies to this turn only. " +
        "Reply warmly in one to three short spoken sentences in the user's language. " +
        "Use plain spoken text without markdown or file paths. Use the ongoing conversation and avoid unnecessary lookups. " +
        "When the user asks you to do work, follow the workspace instructions and approval requirements. " +
        "Use team delegation when requested and available. Report what has actually started or finished.]"

private const val CASCADED_VOICE_DISCUSS_ONLY_PREFIX =
    "[Phone Call Turn (Light Chat) — applies to this turn only. " +
        "Reply warmly in one to three short spoken sentences in the user's language. " +
        "Use the ongoing conversation. Keep this to verbal discussion without using tools or changing files. " +
        "Use plain spoken text without markdown or file paths.]"

fun buildTalkerSystemPrompt(basePrompt: String, enableAgentBridge: Boolean): String {
    val trimmed = basePrompt.trim()
    if (!enableAgentBridge) return trimmed
    return if (trimmed.isEmpty()) TALKER_BRIDGE_ADDENDUM else "$trimmed\n\n$TALKER_BRIDGE_ADDENDUM"
}

fun cascadedVoiceInstruction(conciseEnabled: Boolean, discussOnly: Boolean): String? = when {
    discussOnly -> CASCADED_VOICE_DISCUSS_ONLY_PREFIX
    conciseEnabled -> CASCADED_VOICE_PREFIX
    else -> null
}
