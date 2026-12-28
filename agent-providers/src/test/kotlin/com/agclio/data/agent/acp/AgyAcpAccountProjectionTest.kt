package com.agclio.data.agent.acp

import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import org.junit.Assert.*
import org.junit.Test

class AgyAcpAccountProjectionTest {
    private val owner = AgyAcpAccountOwner("work", "linux", "bridge" to "local:1")
    private val signedIn = ProviderAuthStatus(ProviderId.AGY, "work", AuthPhase.SIGNED_IN,
        email = "work@example.com", runtimeId = "linux", updatedAtMs = 10)

    @Test fun accountCannotCrossOwnersAndNewerNativeSignOutWins() {
        val cached = projectAgyAcpAccount(owner, signedIn)
        assertTrue(cached.verifiedSession)
        assertEquals(cached, visibleAgyAcpAccount(owner, cached, null))
        assertNull(visibleAgyAcpAccount(owner.copy(profile = "personal"), cached, signedIn))
        assertNull(visibleAgyAcpAccount(owner.copy(runtimeId = "other"), cached, signedIn))
        assertNull(visibleAgyAcpAccount(owner.copy(transport = "bridge" to "local:2"), cached, null))
        val signedOut = visibleAgyAcpAccount(owner, cached, signedIn.copy(phase=AuthPhase.SIGNED_OUT, updatedAtMs=11))
        assertEquals("unauthenticated", signedOut?.state)
        assertNull(signedOut?.email)
        assertEquals(cached, visibleAgyAcpAccount(owner,cached,signedIn.copy(phase=AuthPhase.SIGNED_OUT,updatedAtMs=9)))
    }
}
