package com.agclio.ui.chat

import com.agclio.data.session.AuthCanonicalMeta
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.CanonicalQuotaWindow
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.data.session.QuotaWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustAccountQuotaProjectionTest {
    private val canonicalWindow = CanonicalQuotaWindow(
        id = "5h",
        label = "5h",
        slot = "primary",
        remainingFraction = 0.725,
        deltaUsedPercent = 2.5,
    )
    private val receipt = ProviderAuthStatus(
        provider = ProviderId.AGY,
        profile = "work",
        phase = AuthPhase.SIGNED_IN,
        quotas = listOf(QuotaWindow("5h", remainingPercent = 72.5, deltaUsedPercent = 2.5)),
        canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(canonicalWindow)),
    )

    @Test
    fun cachedQuotaOnlySuppressesReadWhileActualReceiptIsFresh() {
        val now = 100_000L
        val freshWindow = canonicalWindow.copy(observedAtMs = now - 1)
        val fresh = receipt.copy(
            updatedAtMs = now,
            canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(freshWindow)),
        )
        assertTrue(nativeQuotaReceiptFresh(fresh, now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(phase = AuthPhase.UNKNOWN), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(freshWindow.copy(observedAtMs = 0)))), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(freshWindow.copy(observedAtMs = now + 1)))), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = emptyList())), now))
        assertFalse(nativeQuotaReceiptFresh(fresh.copy(canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(
            freshWindow.copy(resetsAtMs = now),
        ))), now))
        assertFalse(nativeQuotaReceiptFresh(fresh, now + com.agclio.data.agent.AgentQuotaStatus.NATIVE_FRESHNESS_MS))
    }

    @Test
    fun forwardsRustWindowDifferenceWithoutInferringItFromRemaining() {
        val window = quotaWindowsFromRustAuth(receipt).single()
        assertEquals("5h", window.label)
        assertEquals(0.725f, window.remaining, 0.00001f)
        assertEquals(2.5, requireNotNull(window.accountDeltaUsedPercent), 0.0)
        assertEquals(0L, window.observedAtMs!!)
        val observed = receipt.copy(
            updatedAtMs = 100L,
            canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(canonicalWindow.copy(observedAtMs = 23L))),
        )
        assertEquals(23L, quotaWindowsFromRustAuth(observed).single().observedAtMs!!)
        val noDelta = receipt.copy(
            canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = listOf(canonicalWindow.copy(deltaUsedPercent = null))),
        )
        assertNull(quotaWindowsFromRustAuth(noDelta).single().accountDeltaUsedPercent)
    }

    @Test
    fun signedOutOrMissingCanonicalWindowsReturnEmpty() {
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(phase = AuthPhase.UNKNOWN)).isEmpty())
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(phase = AuthPhase.SIGNED_OUT)).isEmpty())
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(canonicalMeta = null)).isEmpty())
        assertTrue(quotaWindowsFromRustAuth(receipt.copy(canonicalMeta = AuthCanonicalMeta(displayQuotaWindows = emptyList()))).isEmpty())
    }
}
