package ai.antigem.ui.chat

import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSnapshot
import ai.antigem.data.session.acpPromptSuggestions
import ai.antigem.data.session.acpSessionNotice
import ai.antigem.data.session.claudeActiveHookNotice
import ai.antigem.data.session.mcpToolProgress
import ai.antigem.data.session.openCodeQuotaExhausted
import ai.antigem.data.session.openCodeRevertStaged
import ai.antigem.data.session.openCodeShellActive
import ai.antigem.data.session.paseoBackgroundWorkCount
import ai.antigem.data.session.paseoLastSendDisposition
import ai.antigem.data.session.paseoWaitingOn
import ai.antigem.data.session.toAgentRunPhase

/** Immutable display values from one revision of the Rust session. */
internal data class ChatSessionChrome(
    val key: SessionKey? = null,
    val mcpProgress: String? = null,
    val quotaExhausted: Boolean = false,
    val claudeHook: String? = null,
    val shellActive: Boolean = false,
    val revertStaged: Boolean = false,
    val acpNotice: String? = null,
    val waitingOn: String? = null,
    val backgroundWorkCount: Int = 0,
    val sendDisposition: String? = null,
    val promptSuggestions: List<String> = emptyList(),
) {
    fun forSession(selected: SessionKey?): ChatSessionChrome =
        if (key == selected) this else ChatSessionChrome()
}

internal fun SessionSnapshot?.toChatSessionChrome(): ChatSessionChrome {
    if (this == null) return ChatSessionChrome()
    return ChatSessionChrome(
        key = key,
        mcpProgress = if (key.provider == ProviderId.CODEX) {
            mcpToolProgress().values.lastOrNull()?.message?.trim()?.takeIf(String::isNotBlank)
        } else null,
        quotaExhausted = openCodeQuotaExhausted(),
        claudeHook = claudeActiveHookNotice(),
        shellActive = openCodeShellActive(),
        revertStaged = openCodeRevertStaged(),
        acpNotice = acpSessionNotice(),
        waitingOn = paseoWaitingOn(),
        backgroundWorkCount = paseoBackgroundWorkCount(),
        sendDisposition = paseoLastSendDisposition(),
        promptSuggestions = if (runState.phase.toAgentRunPhase().isActive) emptyList() else acpPromptSuggestions(),
    )
}
