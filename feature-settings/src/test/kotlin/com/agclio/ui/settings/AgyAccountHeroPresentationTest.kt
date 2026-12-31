package com.agclio.ui.settings

import com.agclio.data.session.AuthPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyAccountHeroPresentationTest {
    @Test fun nativeHubReadyWinsOverMissingProfileWideAuthRow() {
        val state = projectAgyAccountHero(null, hubReady = true)
        assertEquals(AgyAccountHeroState.SIGNED_IN, state)
        assertFalse(state.hasPrimaryAction)
    }

    @Test fun runtimeAccountRemainsSignedInWhileHubIsIdle() {
        val state = projectAgyAccountHero(AuthPhase.SIGNED_IN)
        assertEquals(AgyAccountHeroState.SIGNED_IN, state)
        assertFalse(state.hasPrimaryAction)
    }

    @Test fun absentCheckingAndTransientFailureAreNotSignOut() {
        for ((phase, expected) in listOf(null to AgyAccountHeroState.UNKNOWN,
            AuthPhase.UNKNOWN to AgyAccountHeroState.UNKNOWN,
            AuthPhase.SIGNING_IN to AgyAccountHeroState.CHECKING,
            AuthPhase.ERROR to AgyAccountHeroState.UNAVAILABLE)) {
            val state = projectAgyAccountHero(phase)
            assertEquals(expected, state)
            assertFalse(state.hasPrimaryAction)
        }
    }

    @Test fun explicitNativeSignOutAndExpiredScopeRequireLogin() {
        assertEquals(AgyAccountHeroState.SIGNED_OUT,
            projectAgyAccountHero(AuthPhase.SIGNED_IN, hubSignedOut = true))
        assertTrue(projectAgyAccountHero(AuthPhase.SIGNED_OUT).hasPrimaryAction)
        assertTrue(projectAgyAccountHero(AuthPhase.EXPIRED).hasPrimaryAction)
    }

    @Test fun explicitMissingInstallationGetsInstallInsteadOfDuplicateAccountMenu() {
        val state = projectAgyAccountHero(null, needsInstall = true)
        assertEquals(AgyAccountHeroState.NOT_INSTALLED, state)
        assertTrue(state.hasPrimaryAction)
    }
}
