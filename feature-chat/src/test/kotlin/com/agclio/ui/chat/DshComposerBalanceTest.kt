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
        val shown = projectDshComposerBalance(null, state)
        assertEquals("¥4.25", shown?.totalText)
        assertTrue(shown?.isLow == true)
        assertNull(projectDshComposerBalance(null, null))
        assertNull(projectDshComposerBalance(null, state.copy(balance = null))?.totalText)
    }
}
