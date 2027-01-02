package com.agclio.ui.chat

import com.agclio.data.agent.dsh.DshAccountManager
import com.agclio.data.session.AuthPhase
import com.agclio.data.session.ProviderAuthStatus
import com.agclio.data.session.ProviderId
import com.agclio.protocol.dsh.DshAccountBalance
import com.agclio.protocol.dsh.DshAccountWallet
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DshComposerBalanceTest {
    @Test fun scopedRustReceiptSurvivesAnIdleDaemon() {
        val auth = ProviderAuthStatus(ProviderId.DSH, "p", phase = AuthPhase.SIGNED_IN,
            runtimeId = "ubuntu", balance = Json.parseToJsonElement("""{"currency":"CNY","totalBalance":12.34}"""))
        assertEquals("¥12.34", projectDshComposerBalance(auth, null)?.totalText)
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
        assertNull(projectDshComposerBalance(null, null))
        assertNull(projectDshComposerBalance(null, state.copy(balance = null), directRoute = true)?.totalText)
    }
    @Test fun managedAndDirectReceiptsNeverCompeteOnTimestamp() {
        val auth = ProviderAuthStatus(ProviderId.DSH, "p", phase = AuthPhase.SIGNED_IN,
            runtimeId = "ubuntu", updatedAtMs = 100L, balanceObservedAtMs = 100L, balance = Json.parseToJsonElement("""{"currency":"CNY","totalBalance":12.34}"""))
        val state = DshAccountManager.State(phase = DshAccountManager.Phase.SIGNED_IN,
            balance = DshAccountBalance(recharge = listOf(DshAccountWallet("CNY", "4.25"))),
            balanceObservedAtMs = 200L)
        val managed = projectDshComposerBalance(auth, state)!!
        assertEquals("¥12.34", managed.totalText); assertEquals(100L, managed.observedAtMs)
        val live = projectDshComposerBalance(auth, state, directRoute = true)!!
        assertEquals("¥4.25", live.totalText); assertEquals(200L, live.observedAtMs)
        assertNull(projectDshComposerBalance(null, state))
        assertNull(projectDshComposerBalance(auth, null, directRoute = true))
        assertNull(projectDshComposerBalance(auth.copy(canonicalMeta = com.agclio.data.session.AuthCanonicalMeta(accountId = "old")),
            state.copy(profile = com.agclio.protocol.dsh.DshAccountProfile(id = "new"))))
        val cached = projectDshComposerBalance(auth.copy(updatedAtMs = 300L, balanceObservedAtMs = 300L), state)!!
        assertEquals("¥12.34", cached.totalText); assertEquals(300L, cached.observedAtMs)
    }
}
