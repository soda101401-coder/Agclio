package com.agclio.ui.settings

import com.agclio.data.session.AuthPhase

internal enum class AgyAccountHeroState(val hasPrimaryAction: Boolean = false) {
    SIGNED_IN, CHECKING, UNKNOWN, UNAVAILABLE, SIGNED_OUT(true), EXPIRED(true), NOT_INSTALLED(true)
}

/** Native Hub account evidence is passed only for the selected Hub route. */
internal fun projectAgyAccountHero(
    phase: AuthPhase?,
    hubReady: Boolean = false,
    hubSignedOut: Boolean = false,
    hubPending: Boolean = false,
    needsInstall: Boolean = false,
): AgyAccountHeroState = when {
    hubReady -> AgyAccountHeroState.SIGNED_IN
    needsInstall -> AgyAccountHeroState.NOT_INSTALLED
    hubSignedOut -> AgyAccountHeroState.SIGNED_OUT
    phase == AuthPhase.SIGNED_IN -> AgyAccountHeroState.SIGNED_IN
    phase == AuthPhase.SIGNED_OUT -> AgyAccountHeroState.SIGNED_OUT
    phase == AuthPhase.EXPIRED -> AgyAccountHeroState.EXPIRED
    hubPending || phase == AuthPhase.SIGNING_IN -> AgyAccountHeroState.CHECKING
    phase == AuthPhase.ERROR -> AgyAccountHeroState.UNAVAILABLE
    else -> AgyAccountHeroState.UNKNOWN
}
