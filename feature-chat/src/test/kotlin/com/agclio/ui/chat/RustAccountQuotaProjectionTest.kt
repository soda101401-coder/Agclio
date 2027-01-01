package com.agclio.ui.chat

import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.QuotaWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustAccountQuotaProjectionTest {
    private val receipt = ProviderAuthStatus(
        provider = ProviderId.AGY,
        profile = "work",
        phase = AuthPhase.SIGNED_IN,
        quotas = listOf(QuotaWindow("5h", remainingPercent = 72.5, deltaUsedPercent = 2.5)),
    )

    @Test
    fun cachedQuotaOnlySuppressesReadWhileActualReceiptIsFresh() {
        val now = 100_000L
        val fresh = receipt.copy(updatedAtMs = now, quotas = listOf(receipt.quotas.single().copy(observedAtMs = now-1)))
        assertTrue(nativeQuotaReceiptFresh(fresh, now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(phase = AuthPhase.UNKNOWN), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(quotas = listOf(fresh.quotas.single().copy(observedAtMs = 0))), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(quotas = listOf(fresh.quotas.single().copy(observedAtMs = now+1))), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(quotas = emptyList()), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(quotas = listOf(
            fresh.quotas.single().copy(resetsAtMs = now),
        )), now))
        assertFalse(nativeQuotaReceiptFresh(fresh, now + com.agclio.data.agent.AgentQuotaStatus.NATIVE_FRESHNESS_MS))
    }

    @Test
    fun forwardsRustWindowDifferenceWithoutInferringItFromRemaining() {
        val window = quotaWindowsFromRustAuth(receipt).single()
        assertEquals("5h", window.label)
        assertEquals(0.725f, window.remaining, 0.00001f)
        assertEquals(2.5, requireNotNull(window.accountDeltaUsedPercent), 0.0)
        assertEquals(0L,window.observedAtMs!!)
        assertEquals(23L,quotaWindowsFromRustAuth(receipt.copy(updatedAtMs=100L, quotas=listOf(receipt.quotas.single().copy(observedAtMs=23L)))).single().observedAtMs!!)
        assertNull(quotaWindowsFromRustAuth(receipt.copy(
            quotas = listOf(receipt.quotas.single().copy(deltaUsedPercent = null)),
        )).single().accountDeltaUsedPercent)
    }

    @Test
    fun invalidOrUnconfirmedDifferencesDoNotBecomeAccountChanges() {
        val window = receipt.quotas.single()
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(phase = AuthPhase.UNKNOWN)).isEmpty())
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(phase = AuthPhase.SIGNED_OUT)).isEmpty())
        assertNull(quotaWindowsFromRustAuth(receipt.copy(
            quotas = listOf(window.copy(deltaUsedPercent = Double.NaN)),
        )).single().accountDeltaUsedPercent)
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(
            quotas = listOf(window.copy(remainingPercent = null, usedPercent = null)),
        )).isEmpty())
    }
}
