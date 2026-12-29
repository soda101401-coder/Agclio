package com.agclio.ui.chat

import com.agclio.data.session.*
import com.agclio.domain.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AgyScopedQuotaSummaryTest {
    private val old = QuotaSummaryResponse(groups = listOf(ModelQuotaGroup(groupId = "old")))
    private val auth = ProviderAuthStatus(ProviderId.AGY, "default", AuthPhase.SIGNED_IN, email = "one@example.invalid",
        nativeExt = buildJsonObject {
            put("generation", 9)
            put("agyQuotaSummary", buildJsonObject {
                put("groups",buildJsonArray{ add(buildJsonObject { put("groupId","fresh"); put("groupName","Gemini") }) })
            })
        })
    @Test fun nativeGroupReceiptReplacesStaleLocalSnapshotButCannotCrossOwners() {
        assertEquals("fresh", projectScopedAgyQuotaSummary(auth, "9", old, auth.email)?.groups?.single()?.groupId)
        assertNull(projectScopedAgyQuotaSummary(auth, "10", old, auth.email))
        assertNull(projectScopedAgyQuotaSummary(auth.copy(phase = AuthPhase.SIGNED_OUT), "9", old, auth.email))
        val legacyAuth = auth.copy(nativeExt = buildJsonObject { put("generation", 9) })
        assertNull(projectScopedAgyQuotaSummary(legacyAuth, "9", null, "two@example.invalid"))
        assertEquals(old, projectScopedAgyQuotaSummary(auth, "9", old, "two@example.invalid"))
        assertEquals(old, projectScopedAgyQuotaSummary(legacyAuth, "9", old, auth.email))
    }
}
