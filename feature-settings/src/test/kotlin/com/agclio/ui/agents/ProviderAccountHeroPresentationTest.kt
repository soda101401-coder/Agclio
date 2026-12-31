package com.agclio.ui.agents

import com.agclio.data.agent.claude.ClaudeStatus
import com.agclio.data.agent.codex.CodexState
import com.agclio.data.agent.dsh.DshAccountManager
import com.agclio.data.agent.opencode.OpenCodeState
import com.agclio.data.session.AuthPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderAccountHeroPresentationTest {
    @Test fun confirmedAccountsStaySignedInWhenRuntimeIsIdleOrUnavailable() {
        assertEquals(ProviderAccountHeroState.SIGNED_IN, projectCodexHero(CodexState.INACTIVE, true))
        assertEquals(ProviderAccountHeroState.SIGNED_IN, projectCodexHero(CodexState.OFFLINE, true))
        assertEquals(ProviderAccountHeroState.SIGNED_IN, projectClaudeHero(ClaudeStatus.BRIDGE_OFFLINE, true))
        assertEquals(ProviderAccountHeroState.SIGNED_IN, projectDshHero(DshAccountManager.Phase.SIGNED_IN, false, false))
        assertEquals(ProviderAccountHeroState.SIGNED_IN, projectProviderAccountHero(AuthPhase.SIGNED_IN))
    }

    @Test fun missingOrLoadingAccountMustNotBecomeSignOut() {
        assertEquals(ProviderAccountHeroState.UNKNOWN, projectCodexHero(CodexState.INACTIVE, false))
        assertEquals(ProviderAccountHeroState.UNKNOWN, projectClaudeHero(ClaudeStatus.BRIDGE_OFFLINE, false))
        assertEquals(ProviderAccountHeroState.UNKNOWN, projectDshHero(DshAccountManager.Phase.UNKNOWN, false, false))
        assertEquals(ProviderAccountHeroState.CHECKING, projectOpenCodeHero(OpenCodeState.CHECKING))
        assertEquals(ProviderAccountHeroState.UNKNOWN, projectProviderAccountHero(null))
        assertFalse(ProviderAccountHeroState.UNKNOWN.hasPrimaryAction)
    }

    @Test fun explicitSignOutAndMissingInstallationHaveOnePrimaryAction() {
        assertEquals(ProviderAccountHeroState.SIGNED_OUT, projectCodexHero(CodexState.SIGNED_OUT, true))
        assertEquals(ProviderAccountHeroState.SIGNED_OUT, projectClaudeHero(ClaudeStatus.SIGNED_OUT, false))
        assertEquals(ProviderAccountHeroState.SIGNED_OUT, projectDshHero(DshAccountManager.Phase.SIGNED_OUT, false, false))
        assertEquals(ProviderAccountHeroState.NOT_INSTALLED, projectOpenCodeHero(OpenCodeState.NOT_INSTALLED))
        assertEquals(ProviderAccountHeroState.NOT_INSTALLED, projectDshHero(DshAccountManager.Phase.UNKNOWN, true, false))
        assertTrue(ProviderAccountHeroState.SIGNED_OUT.hasPrimaryAction)
        assertTrue(ProviderAccountHeroState.NOT_INSTALLED.hasPrimaryAction)
        assertFalse(ProviderAccountHeroState.SIGNED_IN.hasPrimaryAction)
    }

    @Test fun providerReadyAndManualKeyAreNotInventedAccountIdentities() {
        assertEquals(ProviderAccountHeroState.AVAILABLE, projectCodexHero(CodexState.READY, false))
        assertEquals(ProviderAccountHeroState.AVAILABLE, projectOpenCodeHero(OpenCodeState.READY))
        assertEquals(ProviderAccountHeroState.AVAILABLE, projectOpenCodeHero(OpenCodeState.INACTIVE))
        assertEquals(ProviderAccountHeroState.MANUAL_AUTH, projectDshHero(DshAccountManager.Phase.UNSUPPORTED, false, false))
        assertFalse(ProviderAccountHeroState.AVAILABLE.hasPrimaryAction)
        assertFalse(ProviderAccountHeroState.MANUAL_AUTH.hasPrimaryAction)
    }

    @Test fun identityAndDetailNeverRepeatOrExposeUnverifiedIdentity() {
        assertEquals(ProviderHeroIdentity("Alice", "alice@example.com · Plus"),
            providerHeroIdentity("Codex", true, "Alice", "alice@example.com", "Plus"))
        assertEquals(ProviderHeroIdentity("alice@example.com", "Plus"),
            providerHeroIdentity("Claude Code", true, null, "alice@example.com", "Plus"))
        assertEquals(ProviderHeroIdentity("DeepSeek DSH", "1.6.5"),
            providerHeroIdentity("DeepSeek DSH", false, "Alice", "alice@example.com", "1.6.5"))
    }
}
