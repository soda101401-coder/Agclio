package com.agclio.ui.settings

import com.agclio.core.voice.VoiceModeEngine
import com.agclio.core.voice.VoiceSettings
import com.agclio.domain.model.AgentKind

/** The three native preferences share owner-based routing. Preserve the old value until
 * the user actually changes the call method (AUTO also has a distinct work-session rule). */
internal val VoiceModeEngine.callMethod: VoiceModeEngine
    get() = when (this) {
        VoiceModeEngine.AGY_NATIVE, VoiceModeEngine.CODEX_NATIVE -> VoiceModeEngine.AUTO
        else -> this
    }

internal fun VoiceSettings.selectCallMethod(method: VoiceModeEngine): VoiceSettings =
    if (voiceModeEngine.callMethod == method.callMethod) this else copy(voiceModeEngine = method.callMethod)

internal fun enabledNativeVoiceProviders(enabledAgents: Set<AgentKind>): List<AgentKind> =
    listOf(AgentKind.AGY, AgentKind.CODEX).filter { it in enabledAgents }
