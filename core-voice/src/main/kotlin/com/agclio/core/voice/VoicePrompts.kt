package com.agclio.core.voice

const val AGENT_TASK_TOOL_NAME = "dispatch_agent_task"

const val AGENT_TASK_TOOL_DESCRIPTION =
    "Send the user's requested coding, file, terminal, search or workspace task to the active agent."

private const val TALKER_BRIDGE_ADDENDUM =
    "Answer casual questions directly in one or two short spoken sentences. " +
        "Describe code, paths and formatting in everyday language. " +
        "For project work, briefly acknowledge the request, call $AGENT_TASK_TOOL_NAME with a clear instruction, " +
        "then summarize the confirmed result in one or two spoken sentences."

private const val SPOKEN_REPLY =
    "Use the conversation so far. Reply warmly in the user's language in one to three short spoken sentences. " +
        "Describe technical details in plain language."

private const val CASCADED_VOICE_PREFIX =
    "[Phone Call Turn — this reply. $SPOKEN_REPLY " +
        "For requested work, follow workspace instructions and approvals. Use team delegation when requested and available. " +
        "Report confirmed progress and outcomes.]"

private const val CASCADED_VOICE_DISCUSS_ONLY_PREFIX =
    "[Phone Call Turn (Light Chat) — this reply. $SPOKEN_REPLY " +
        "Keep this turn entirely conversational. Explain possible actions as advice and leave execution to the user.]"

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
