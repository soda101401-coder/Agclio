package com.agclio.ui.settings

import com.agclio.data.session.AuthPhase
import com.agclio.ui.agents.ProviderAccountHeroState
import com.agclio.ui.agents.projectProviderAccountHero

/** Native Hub account evidence is passed only for the selected Hub route. */
internal fun projectAgyAccountHero(
    phase: AuthPhase?,
    hubReady: Boolean = false,
    hubSignedOut: Boolean = false,
    hubPending: Boolean = false,
    needsInstall: Boolean = false,
): ProviderAccountHeroState = projectProviderAccountHero(
    phase, hubReady, hubSignedOut, hubPending, needsInstall,
)
