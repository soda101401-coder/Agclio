package com.agclio.ui.agents

import com.agclio.core.resources.R
import com.agclio.data.agent.claude.ClaudeStatus
import com.agclio.data.agent.codex.CodexState
import com.agclio.data.agent.dsh.DshAccountManager
import com.agclio.data.agent.opencode.OpenCodeState
import com.agclio.data.session.AuthPhase
import com.agclio.ui.designsystem.DsStatusTone

/** Shared account presentation only. Runtime lifecycle stays in each provider's service row. */
internal enum class ProviderAccountHeroState(
    val labelRes: Int,
    val tone: DsStatusTone = DsStatusTone.NEUTRAL,
    val primaryActionRes: Int? = null,
) {
    SIGNED_IN(R.string.claude_settings_screen_signed_in, DsStatusTone.SUCCESS),
    CHECKING(R.string.bridge_ui_checking),
    UNKNOWN(R.string.agent_settings_account_status_unknown),
    UNAVAILABLE(R.string.agy_cloud_ui_not_ready, DsStatusTone.WARNING),
    SIGNED_OUT(R.string.settings_signed_out, DsStatusTone.WARNING, R.string.claude_settings_screen_sign_in),
    EXPIRED(R.string.agent_settings_account_expired, DsStatusTone.WARNING, R.string.agent_management_sign_in_again),
    NOT_INSTALLED(R.string.android_dev_screen_not_installed, DsStatusTone.WARNING, R.string.agclio_setup_open_install),
    // These native capabilities do not imply a personal account identity.
    AVAILABLE(R.string.main_ui_ready, DsStatusTone.SUCCESS),
    MANUAL_AUTH(R.string.agclio_settings_dsh_manual_api_key);

    val hasPrimaryAction: Boolean get() = primaryActionRes != null
    val signedIn: Boolean get() = this == SIGNED_IN
}

internal fun projectProviderAccountHero(
    phase: AuthPhase?,
    verifiedAccount: Boolean = false,
    explicitlySignedOut: Boolean = false,
    pending: Boolean = false,
    needsInstall: Boolean = false,
): ProviderAccountHeroState = when {
    verifiedAccount -> ProviderAccountHeroState.SIGNED_IN
    needsInstall -> ProviderAccountHeroState.NOT_INSTALLED
    explicitlySignedOut -> ProviderAccountHeroState.SIGNED_OUT
    phase == AuthPhase.SIGNED_IN -> ProviderAccountHeroState.SIGNED_IN
    phase == AuthPhase.SIGNED_OUT -> ProviderAccountHeroState.SIGNED_OUT
    phase == AuthPhase.EXPIRED -> ProviderAccountHeroState.EXPIRED
    pending || phase == AuthPhase.SIGNING_IN -> ProviderAccountHeroState.CHECKING
    phase == AuthPhase.ERROR -> ProviderAccountHeroState.UNAVAILABLE
    else -> ProviderAccountHeroState.UNKNOWN
}

internal fun projectCodexHero(state: CodexState, accountObserved: Boolean): ProviderAccountHeroState {
    // READY without an account is the explicit requiresOpenaiAuth=false native state.
    if (state == CodexState.READY && !accountObserved) return ProviderAccountHeroState.AVAILABLE
    return projectProviderAccountHero(
        phase = if (state == CodexState.ERROR) AuthPhase.ERROR else null,
        verifiedAccount = accountObserved && state !in setOf(CodexState.SIGNED_OUT, CodexState.NOT_INSTALLED),
        explicitlySignedOut = state == CodexState.SIGNED_OUT,
        pending = state == CodexState.CHECKING,
        needsInstall = state == CodexState.NOT_INSTALLED,
    )
}

internal fun projectClaudeHero(state: ClaudeStatus, accountObserved: Boolean) = projectProviderAccountHero(
    phase = if (state == ClaudeStatus.ERROR) AuthPhase.ERROR else null,
    verifiedAccount = accountObserved && state !in setOf(ClaudeStatus.SIGNED_OUT, ClaudeStatus.NOT_INSTALLED, ClaudeStatus.SIGNING_IN),
    explicitlySignedOut = state == ClaudeStatus.SIGNED_OUT,
    pending = state == ClaudeStatus.CHECKING || state == ClaudeStatus.SIGNING_IN,
    needsInstall = state == ClaudeStatus.NOT_INSTALLED,
)

internal fun projectOpenCodeHero(state: OpenCodeState): ProviderAccountHeroState = when {
    state == OpenCodeState.NOT_INSTALLED -> ProviderAccountHeroState.NOT_INSTALLED
    state == OpenCodeState.READY || state == OpenCodeState.INACTIVE -> ProviderAccountHeroState.AVAILABLE
    state == OpenCodeState.CHECKING -> ProviderAccountHeroState.CHECKING
    state == OpenCodeState.ERROR -> ProviderAccountHeroState.UNAVAILABLE
    else -> ProviderAccountHeroState.UNKNOWN
}

internal fun projectDshHero(phase: DshAccountManager.Phase, needsInstall: Boolean, runtimePending: Boolean): ProviderAccountHeroState {
    if (phase == DshAccountManager.Phase.UNSUPPORTED && !needsInstall) return ProviderAccountHeroState.MANUAL_AUTH
    return projectProviderAccountHero(
        phase = when (phase) {
            DshAccountManager.Phase.SIGNED_IN -> AuthPhase.SIGNED_IN
            DshAccountManager.Phase.SIGNED_OUT -> AuthPhase.SIGNED_OUT
            DshAccountManager.Phase.SIGNING_IN -> AuthPhase.SIGNING_IN
            else -> null
        },
        verifiedAccount = phase == DshAccountManager.Phase.SIGNED_IN && !needsInstall,
        needsInstall = needsInstall,
        pending = runtimePending,
    )
}

internal data class ProviderHeroIdentity(val title: String, val subtitle: String?)

internal fun providerHeroIdentity(brand: String, signedIn: Boolean, accountName: String?, email: String?, detail: String?): ProviderHeroIdentity {
    val name = accountName?.trim()?.takeIf { signedIn && it.isNotEmpty() }
    val contact = email?.trim()?.takeIf { signedIn && it.isNotEmpty() }
    val title = name ?: contact ?: brand
    val subtitle = listOfNotNull(contact, detail?.trim()?.takeIf { it.isNotEmpty() })
        .filterNot { it.equals(title, ignoreCase = true) }.distinct().joinToString(" · ").ifBlank { null }
    return ProviderHeroIdentity(title, subtitle)
}
