package com.agclio.data.session

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RustAuthCatalogProjectionTest {
    private val profile = "profile-a"
    private val provider = ProviderId.OPENCODE
    private val generic = ProviderAuthStatus(provider, profile, AuthPhase.SIGNED_OUT)
    private val exact = generic.copy(runtimeId = "runtime-a", phase = AuthPhase.SIGNED_IN)
    private fun catalog(row: ProviderAuthStatus) = ScopedRustAuthCatalog("scope", "local:g1",
        mapOf(provider to generic), mapOf(Triple(profile, provider, "runtime-a") to row))

    @Test fun currentRuntimeUsesLatestCatalogOnlyAndNeverOtherOwner() {
        assertEquals(exact, catalog(exact).visibleRow("scope", "local:g1", provider, profile, "runtime-a"))
        val updated = exact.copy(quotas = listOf(QuotaWindow("5h", remainingPercent = 12.0)))
        assertEquals(updated, catalog(updated).visibleRow("scope", "local:g1", provider, profile, "runtime-a"))
        assertNull(catalog(exact).visibleRow("scope", "local:g2", provider, profile, "runtime-a"))
        assertNull(catalog(exact).visibleRow("new-scope", "local:g1", provider, profile, "runtime-a"))
        assertNull(catalog(exact).visibleRow("scope", "local:g1", provider, "profile-b", "runtime-a"))
        assertNull(catalog(exact).visibleRow("scope", "local:g1", provider, profile, "runtime-b"))
        assertNull(catalog(exact).visibleRow("scope", "local:g1", provider, null, "runtime-a"))
        assertEquals(generic, catalog(exact).visibleRow("scope", "local:g1", provider, profile, null))
    }

    @Test fun quotaRetentionRequiresConfirmedUnchangedNativeAccountAndRejectsStaleReplies() {
        fun account(id: String) = buildJsonObject { put("accountId", JsonPrimitive(id)) }
        val previous = exact.copy(nativeExt = account("one"), updatedAtMs = 100,
            quotas = listOf(QuotaWindow("5h", remainingPercent = 75.0)))
        val next = previous.copy(quotas = emptyList(), updatedAtMs = 200)
        assertEquals(previous.quotas, mergeAuthPreservingQuotas(previous, next).quotas)
        assertEquals(emptyList<QuotaWindow>(), mergeAuthPreservingQuotas(previous, next.copy(nativeExt = account("two"))).quotas)
        assertEquals(emptyList<QuotaWindow>(), mergeAuthPreservingQuotas(previous, next.copy(nativeExt = kotlinx.serialization.json.JsonNull)).quotas)
        assertEquals(emptyList<QuotaWindow>(), mergeAuthPreservingQuotas(previous, next.copy(runtimeId = "runtime-b")).quotas)
        assertEquals(previous, mergeAuthPreservingQuotas(previous, next.copy(updatedAtMs = 50)))
        assertEquals(emptyList<QuotaWindow>(), mergeAuthPreservingQuotas(previous, next.copy(phase = AuthPhase.SIGNED_OUT)).quotas)
    }

    @Test fun parsesRustQuotaDeltaAndNormalizedDshBalance() {
        val raw = """
            {
              "provider": "dsh",
              "profile": "default",
              "phase": "signedIn",
              "balance": {
                "currency": "CNY",
                "totalBalance": 4.3,
                "lowThreshold": 5.0,
                "isLow": true
              },
              "quotas": [
                {
                  "id": "codex:primary",
                  "label": "5h",
                  "usedPercent": 27.5,
                  "remainingPercent": 72.5,
                  "deltaUsedPercent": 7.5
                }
              ]
            }
        """.trimIndent()
        val parsed = SessionRuntimeJson.decodeFromString(ProviderAuthStatus.serializer(), raw)
        assertEquals(7.5, parsed.quotas.single().deltaUsedPercent!!, 1e-6)
        val bal = parsed.normalizedBalance!!
        assertEquals("CNY", bal.currency)
        assertEquals(4.3, bal.totalBalance, 1e-6)
        assertEquals(5.0, bal.lowThreshold, 1e-6)
        assertEquals(true, bal.isLow)
    }
}
