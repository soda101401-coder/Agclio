package com.agclio.ui.chat

import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.QuotaWindow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class CodexComposerAccountQuotaTest {
    private val actual = QuotaWindow("codex:primary", usedPercent = 22.0, resetsAtMs = 100)
    private val weekly = QuotaWindow("codex:secondary", remainingPercent = 43.0)
    private val unrelated = QuotaWindow("special:primary", remainingPercent = 99.0)
    private val native = ProviderAuthStatus(
        provider = ProviderId.CODEX, profile = "work", runtimeId = "rt1", phase = AuthPhase.SIGNED_IN,
        quotas = listOf(unrelated, actual, weekly),
        nativeExt = JsonObject(mapOf("codexQuotaDefaultLimitId" to JsonPrimitive("codex"))),
    )

    @Test fun choosesRealNativeDefaultNotOrderOrInventedDefault() {
        assertEquals(listOf(actual, weekly), codexDefaultQuotaWindows(native))
        val rows = quotaWindowsFromRustAuth(native)
        assertEquals(listOf("5h","7d"), rows.map { it.label })
        assertEquals(0.78f, rows[0].remaining, 0.00001f)
        assertEquals(0.43f, rows[1].remaining, 0.00001f)
    }

    @Test fun missingDefaultNeverBorrowsAnotherBucketAndWeeklyOnlySurvives() {
        assertTrue(codexDefaultQuotaWindows(native.copy(quotas = listOf(unrelated))).isEmpty())
        assertEquals(listOf(weekly), codexDefaultQuotaWindows(native.copy(quotas = listOf(unrelated, weekly))))
        assertEquals(0.43f, quotaWindowsFromRustAuth(native.copy(quotas = listOf(weekly))).single().remaining, 0.00001f)
        assertNull(actual.copy(remainingPercent = Double.NaN, usedPercent = -2.0).remainingQuotaFraction())
        assertEquals(0.78f, actual.remainingQuotaFraction()!!, 0.00001f)
    }
}
