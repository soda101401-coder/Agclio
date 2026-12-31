package com.agclio.data.agent

import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionRunHost
import com.agclio.data.session.SessionRunOwner
import com.agclio.data.session.alertReceiptKey
import com.agclio.domain.util.AlertReceiptLedger
import org.junit.Assert.*
import org.junit.Test

class DeveloperAlertReceiptTest {
    private val owner = SessionRunOwner(SessionKey("work", ProviderId.ACP, "conversation"), SessionRunHost("shared:work", "bridge-1"))

    @Test fun terminalAndAttentionReceiptsSurviveRestartAndBridgeRebinding() {
        var saved = emptyList<String>()
        fun ledger() = AlertReceiptLedger({ saved }, { saved = it; true })
        val restartedOwner = owner.copy(host = owner.host.copy(generation = "bridge-2"))
        val terminal = owner.alertReceiptKey("terminal", "native-turn-one")
        val request = owner.alertReceiptKey("attention", "execution-a:request-one")
        assertTrue(ledger().claim(terminal))
        assertTrue(ledger().claim(request))
        val restarted = ledger()
        assertFalse(restarted.claim(restartedOwner.alertReceiptKey("terminal", "native-turn-one")))
        assertFalse(restarted.claim(restartedOwner.alertReceiptKey("attention", "execution-a:request-one")))
        assertTrue(restarted.claim(restartedOwner.alertReceiptKey("terminal", "native-turn-two")))
        assertTrue(restarted.claim(restartedOwner.alertReceiptKey("attention", "execution-a:request-two")))
        assertTrue(restarted.claim(restartedOwner.copy(key = owner.key.copy(profile = "other")).alertReceiptKey("attention", "execution-a:request-one")))
    }

    @Test fun dismissedApprovalDoesNotResurrectButNewRequestsAndSilentUpdatesWork() {
        assertFalse(shouldPostApprovalNotice(false, false, true))
        assertFalse(shouldPostApprovalNotice(false, true, false))
        assertTrue(shouldPostApprovalNotice(false, true, true))
        assertTrue(shouldPostApprovalNotice(true, false, false))
        assertTrue(shouldPostApprovalNotice(true, true, false))
    }
}
