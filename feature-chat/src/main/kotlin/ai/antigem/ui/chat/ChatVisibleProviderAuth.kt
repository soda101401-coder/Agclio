package ai.antigem.ui.chat

import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderAuthStatus

/** The at-rest catalog is profile-level, not a different runtime's active account status. */
internal fun localChatAuthStatus(
    status: ProviderAuthStatus?,
    activeProfile: String?,
    ownsLocalRoute: Boolean,
): ProviderAuthStatus? = status?.takeIf {
    ownsLocalRoute && activeProfile != null && it.profile == activeProfile && it.runtimeId == null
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
