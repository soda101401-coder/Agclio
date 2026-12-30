package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeHostObservationTest {
    private class Owner(var exited: Boolean = false) {
        var statusCalls = 0
        fun slowStatus(): String? {
            statusCalls++
            error("a slow or failed status endpoint must not authorize shutdown")
        }
    }

    @Test fun liveForegroundOwnerIsReconciledWithoutStatusProbeOrReplacement() {
        val live = Owner()
        var reconciled: Owner? = null
        var reattach = 0
        reconcileForegroundOwner(live, { it.exited }, { reattach++ }, { reconciled = it })
        assertSame(live, reconciled)
        assertEquals(0, reattach)
        assertEquals(0, live.statusCalls)
    }

    @Test fun missingOrConfirmedExitedOwnerUsesExistingAttachPath() {
        val dead = Owner(exited = true)
        val missingOrExited = mutableListOf<Owner?>()
        reconcileForegroundOwner(dead, { it.exited }, { missingOrExited += it }, { error("dead owner reused") })
        reconcileForegroundOwner<Owner>(null, { it.exited }, { missingOrExited += it }, { error("missing owner reused") })
        assertEquals(listOf(dead, null), missingOrExited)
        assertEquals(0, dead.statusCalls)
    }

    @Test fun lifecycleIdleRpcIsBackgroundOnlyAndKeepsRealReceipt() {
        var calls = 0
        val foreground = readBackgroundIdleReceipt(true) {
            calls++
            error("foreground idle RPC must never be evaluated")
        }
        assertNull(foreground)
        assertEquals(0, calls)
        val receipt = Any()
        val background = readBackgroundIdleReceipt(false) {
            calls++
            receipt
        }
        assertSame(receipt, background)
        assertEquals(1, calls)
    }
}
