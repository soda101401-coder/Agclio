package ai.antigem.core.voice

/** Resolve provider-native calls from the actual chat owner, not the last provider's voice name. */
fun resolveCallVoiceEngine(
    configured: VoiceModeEngine,
    isAgyConversation: Boolean,
    isCloud: Boolean,
    isAcp: Boolean,
    isLocalHub: Boolean,
    isCodexConversation: Boolean = false,
    isLocalCodex: Boolean = false,
): VoiceModeEngine {
    // Independent external realtime and local cascaded selections remain explicit.
    if (configured != VoiceModeEngine.AUTO &&
        configured != VoiceModeEngine.AGY_NATIVE && configured != VoiceModeEngine.CODEX_NATIVE) return configured
    return when {
        isAgyConversation && !isCloud && !isAcp && isLocalHub -> VoiceModeEngine.AGY_NATIVE
        isCodexConversation && !isCloud && !isAcp && isLocalCodex -> VoiceModeEngine.CODEX_NATIVE
        else -> VoiceModeEngine.AGENT_CASCADED
    }
}

/** A provider-native failure remains visible instead of silently changing call transport. */
internal fun allowsCascadedVoiceFallback(
    configured: VoiceModeEngine,
    active: VoiceModeEngine,
): Boolean = configured == VoiceModeEngine.AUTO &&
    active != VoiceModeEngine.AGY_NATIVE && active != VoiceModeEngine.CODEX_NATIVE

fun VoiceSettings.selectAgyCallVoice(voice: String): VoiceSettings =
    copy(agyVoiceName = voice)
