package ai.antigem.core.voice

/** Resolve the call transport independently of dictation and message read-aloud settings. */
fun resolveCallVoiceEngine(
    configured: VoiceModeEngine,
    isAgyConversation: Boolean,
    isCloud: Boolean,
    isAcp: Boolean,
    isLocalHub: Boolean,
): VoiceModeEngine = when {
    configured != VoiceModeEngine.AUTO -> configured
    isAgyConversation && !isCloud && !isAcp && isLocalHub -> VoiceModeEngine.AGY_NATIVE
    else -> VoiceModeEngine.AGENT_CASCADED
}

/** A native AGY failure must remain visible instead of opening Android SpeechRecognizer. */
internal fun allowsCascadedVoiceFallback(
    configured: VoiceModeEngine,
    active: VoiceModeEngine,
): Boolean = configured == VoiceModeEngine.AUTO && active != VoiceModeEngine.AGY_NATIVE

fun VoiceSettings.selectAgyCallVoice(voice: String): VoiceSettings =
    copy(agyVoiceName = voice, voiceModeEngine = VoiceModeEngine.AGY_NATIVE)
