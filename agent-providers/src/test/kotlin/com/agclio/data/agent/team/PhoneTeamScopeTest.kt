package com.agclio.data.agent.team

import com.agclio.data.local.RuntimeBridgeHooks.PhoneFocusScope
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTeamScopeTest {
    @Test fun exactOwnerDoesNotAcceptSameIdInAnotherScope() {
        val native = TeamNativeOwner("work","dsh","same","debian","generation-a")
        val owner = PhoneFocusScope("work","dsh","same","debian","generation-a")
        assertTrue(native.matchesPhoneScope(owner))
        assertFalse(native.matchesPhoneScope(owner.copy(profile="personal")))
        assertFalse(native.matchesPhoneScope(owner.copy(provider="codex")))
        assertFalse(native.matchesPhoneScope(owner.copy(thread="other")))
        assertFalse(native.matchesPhoneScope(owner.copy(runtime="ubuntu")))
        assertFalse(native.matchesPhoneScope(owner.copy(generation="generation-b")))
    }

    @Test fun acpOwnerUsesItsActualExecutionIdentity() {
        val native = TeamNativeOwner("work","acp","same","debian",executionId="execution-1")
        val owner = PhoneFocusScope("work","acp","same","debian","execution-1")
        assertTrue(native.matchesPhoneScope(owner))
        assertFalse(native.matchesPhoneScope(owner.copy(generation="execution-2")))
    }
}
