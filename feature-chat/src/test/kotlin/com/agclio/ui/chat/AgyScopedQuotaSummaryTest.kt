package com.agclio.ui.chat

import com.agclio.data.session.*
import org.junit.Assert.*
import org.junit.Test

class AgyScopedQuotaSummaryTest {
    private val auth = ProviderAuthStatus(ProviderId.AGY, "default", AuthPhase.SIGNED_IN, email = "one@example.invalid",
        canonicalMeta = AuthCanonicalMeta(
            generation = "9",
            confirmedAgyQuotaSummary = CanonicalAgyQuotaSummary(
                groups = listOf(CanonicalAgyQuotaGroup(groupId = "fresh", groupName = "Gemini")),
            ),
        ))
    @Test fun nativeGroupReceiptRequiresMatchingGenerationAndSignedInStatus() {
        assertEquals("fresh", projectScopedAgyQuotaSummary(auth, "9")?.groups?.single()?.groupId)
        assertNull(projectScopedAgyQuotaSummary(auth, "10"))
        assertNull(projectScopedAgyQuotaSummary(auth.copy(phase = AuthPhase.SIGNED_OUT), "9"))
        assertNull(projectScopedAgyQuotaSummary(auth.copy(canonicalMeta = AuthCanonicalMeta(generation = "9")), "9"))
        assertNull(projectScopedAgyQuotaSummary(null, "9"))
    }
}
