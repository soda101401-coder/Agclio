package com.agclio.ui.chat

import com.agclio.data.session.AuthPhase
import com.agclio.data.agent.claude.ClaudeStatus
import com.agclio.data.session.ProviderAuthStatus

/** Only the actual local profile/runtime observation may describe this conversation. */
internal fun localChatAuthStatus(
    status: ProviderAuthStatus?,
    activeProfile: String?,
    ownsLocalRoute: Boolean,
    runtimeId: String?,
): ProviderAuthStatus? = status?.takeIf {
    ownsLocalRoute && activeProfile != null && it.profile == activeProfile.removePrefix("shared:") && it.runtimeId == runtimeId
}

/** Remote Rust Bridges publish profile-scoped auth under the active remote profile (typically "default"). */
internal fun remoteChatAuthStatus(
    status: ProviderAuthStatus?,
    ownsRemoteRustRoute: Boolean,
): ProviderAuthStatus? = status?.takeIf {
    ownsRemoteRustRoute && it.runtimeId == null
}

internal enum class ChatAuthBlock { SIGN_IN, SIGNING_IN }

internal fun ProviderAuthStatus?.authBlock(): ChatAuthBlock? = when (this?.phase) {
    AuthPhase.SIGNED_OUT, AuthPhase.EXPIRED -> ChatAuthBlock.SIGN_IN
    AuthPhase.SIGNING_IN -> ChatAuthBlock.SIGNING_IN
    AuthPhase.ERROR -> ChatAuthBlock.SIGN_IN.takeIf { this?.isRevokedOrNonRetryable == true }
    else -> null
}

/** Account evidence may correct authentication presentation, not manufacture a live CLI. */
internal fun projectClaudeOwnerState(state: ClaudeStatus, auth: ProviderAuthStatus?, usesByok: Boolean): ClaudeStatus = when {
    state == ClaudeStatus.NOT_INSTALLED || state == ClaudeStatus.BRIDGE_OUTDATED -> state
    usesByok -> if (state == ClaudeStatus.SIGNED_OUT || state == ClaudeStatus.SIGNING_IN) ClaudeStatus.READY else state
    auth.authBlock() == ChatAuthBlock.SIGNING_IN -> ClaudeStatus.SIGNING_IN
    auth.authBlock() == ChatAuthBlock.SIGN_IN -> ClaudeStatus.SIGNED_OUT
    auth?.phase == AuthPhase.SIGNED_IN && state in setOf(ClaudeStatus.SIGNED_OUT, ClaudeStatus.SIGNING_IN, ClaudeStatus.CHECKING) -> ClaudeStatus.READY
    else -> state
}
