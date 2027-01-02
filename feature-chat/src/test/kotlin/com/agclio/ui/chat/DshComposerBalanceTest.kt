package com.agclio.ui.chat

import com.agclio.data.agent.dsh.DshAccountManager
import com.agclio.data.session.AuthCanonicalMeta
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.CanonicalAccountLinks
import com.agclio.data.session.NormalizedBalanceSummary
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.protocol.dsh.DshAccountBalance
import com.agclio.protocol.dsh.DshAccountWallet
import org.junit.Assert.*
import org.junit.Test

class DshComposerBalanceTest {
    private val canonicalBalance = NormalizedBalanceSummary("CNY", 12.34, 5.0, false)

    @Test fun scopedRustReceiptSurvivesAnIdleDaemon() {
        val auth = ProviderAuthStatus(
            ProviderId.DSH,
            "p",
            phase = AuthPhase.SIGNED_IN,
            runtimeId = "ubuntu",
            canonicalMeta = AuthCanonicalMeta(
                normalizedBalance = canonicalBalance,
                accountLinks = CanonicalAccountLinks(
                    topUpUrl = "https://dsh.example/topup",
                    usageUrl = "https://dsh.example/usage",
                ),
            ),
        )
        val shown = projectDshComposerBalance(auth, null)!!
        assertEquals("¥12.34", shown.totalText)
        assertEquals("https://dsh.example/topup", shown.topUpUrl)
        assertEquals("https://dsh.example/usage", shown.usageUrl)
        assertNull(projectDshComposerBalance(auth, DshAccountManager.State(phase = DshAccountManager.Phase.SIGNED_OUT)))
    }

    @Test fun nativeBalanceReceiptIsUsedBeforeCatalogWithoutMixingCurrencies() {
        val state = DshAccountManager.State(phase = DshAccountManager.Phase.SIGNED_IN,
            balance = DshAccountBalance(
                recharge = listOf(DshAccountWallet("CNY", "4.10"), DshAccountWallet("USD", "100")),
                bonus = listOf(DshAccountWallet("CNY", "0.15"))))
        val shown = projectDshComposerBalance(null, state, directRoute = true)
        assertEquals("¥4.25", shown?.totalText)
        assertTrue(shown?.isLow == true)
        val roundedBoundary = projectDshComposerBalance(
            null,
            state.copy(balance = DshAccountBalance(recharge = listOf(DshAccountWallet("CNY", "4.999")))),
            directRoute = true,
        )
        assertEquals("¥5.00", roundedBoundary?.totalText)
        assertFalse(roundedBoundary?.isLow == true)
        assertNull(projectDshComposerBalance(null, null))
        assertNull(projectDshComposerBalance(null, state.copy(balance = null), directRoute = true)?.totalText)
    }

    @Test fun managedAndDirectReceiptsNeverCompeteOnTimestamp() {
        val auth = ProviderAuthStatus(
            ProviderId.DSH,
            "p",
            phase = AuthPhase.SIGNED_IN,
            runtimeId = "ubuntu",
            updatedAtMs = 100L,
            balanceObservedAtMs = 100L,
            canonicalMeta = AuthCanonicalMeta(normalizedBalance = canonicalBalance),
        )
        val state = DshAccountManager.State(phase = DshAccountManager.Phase.SIGNED_IN,
            balance = DshAccountBalance(recharge = listOf(DshAccountWallet("CNY", "4.25"))),
            balanceObservedAtMs = 200L)
        val managed = projectDshComposerBalance(auth, state)!!
        assertEquals("¥12.34", managed.totalText); assertEquals(100L, managed.observedAtMs)
        val live = projectDshComposerBalance(auth, state, directRoute = true)!!
        assertEquals("¥4.25", live.totalText); assertEquals(200L, live.observedAtMs)
        assertNull(projectDshComposerBalance(null, state))
        assertNull(projectDshComposerBalance(auth, null, directRoute = true))
        assertNull(projectDshComposerBalance(auth.copy(canonicalMeta = AuthCanonicalMeta(accountId = "old", normalizedBalance = canonicalBalance)),
            state.copy(profile = com.agclio.protocol.dsh.DshAccountProfile(id = "new"))))
        val cached = projectDshComposerBalance(auth.copy(updatedAtMs = 300L, balanceObservedAtMs = 300L), state)!!
        assertEquals("¥12.34", cached.totalText); assertEquals(300L, cached.observedAtMs)
    }
}
