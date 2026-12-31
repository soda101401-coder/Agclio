package com.agclio.ui.settings

import com.agclio.data.session.AuthPhase
import com.agclio.ui.agents.ProviderAccountHeroState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyAccountHeroPresentationTest {
    @Test fun nativeHubReadyWinsOverMissingProfileWideAuthRow() {
        val state = projectAgyAccountHero(null, hubReady = true)
        assertEquals(ProviderAccountHeroState.SIGNED_IN, state)
        assertFalse(state.hasPrimaryAction)
    }

    @Test fun runtimeAccountRemainsSignedInWhileHubIsIdle() {
        val state = projectAgyAccountHero(AuthPhase.SIGNED_IN)
        assertEquals(ProviderAccountHeroState.SIGNED_IN, state)
        assertFalse(state.hasPrimaryAction)
    }

    @Test fun absentCheckingAndTransientFailureAreNotSignOut() {
        for ((phase, expected) in listOf(null to ProviderAccountHeroState.UNKNOWN,
            AuthPhase.UNKNOWN to ProviderAccountHeroState.UNKNOWN,
            AuthPhase.SIGNING_IN to ProviderAccountHeroState.CHECKING,
            AuthPhase.ERROR to ProviderAccountHeroState.UNAVAILABLE)) {
            val state = projectAgyAccountHero(phase)
            assertEquals(expected, state)
            assertFalse(state.hasPrimaryAction)
        }
    }

    @Test fun explicitNativeSignOutAndExpiredScopeRequireLogin() {
        assertEquals(ProviderAccountHeroState.SIGNED_OUT,
            projectAgyAccountHero(AuthPhase.SIGNED_IN, hubSignedOut = true))
        assertTrue(projectAgyAccountHero(AuthPhase.SIGNED_OUT).hasPrimaryAction)
        assertTrue(projectAgyAccountHero(AuthPhase.EXPIRED).hasPrimaryAction)
    }

    @Test fun explicitMissingInstallationGetsInstallInsteadOfDuplicateAccountMenu() {
        val state = projectAgyAccountHero(null, needsInstall = true)
        assertEquals(ProviderAccountHeroState.NOT_INSTALLED, state)
        assertTrue(state.hasPrimaryAction)
    }
}
