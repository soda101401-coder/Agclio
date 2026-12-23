package ai.antigem.core.voice

/** Keep the selected login bound until the client starts native speech capture. */
class ClaudeVoiceAccess(val token: String, val isCurrent: () -> Boolean)
