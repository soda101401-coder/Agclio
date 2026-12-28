package com.agclio.data.agent.opencode

import org.junit.Assert.*
import org.junit.Test

class OpenCodeStatusProjectionTest {
    private val owner = OpenCodeStatusOwner("work","linux-a","bridge" to "local:1","native-a")

    @Test fun installedBinaryIsNotProofOfReadinessWhenNativeReturnsError() {
        val failure = projectOpenCodeStatus(owner, OpenCodeStatus(success=true,installed=true,error="connection refused"))
        assertEquals(OpenCodeState.ERROR, failure.state)
        assertEquals("connection refused", failure.status?.error)
        assertEquals(OpenCodeState.INACTIVE, projectOpenCodeStatus(owner, OpenCodeStatus(installed=true)).state)
    }

    @Test fun historyUsesOnlyItsExactProfileRuntimeAndNativeGeneration() {
        val receipt = projectOpenCodeStatus(owner, OpenCodeStatus(installed=true,running=true,nativeGeneration="native-a"))
        val receipts = mapOf(owner to receipt)
        assertEquals(receipt, scopedOpenCodeStatus(receipts,owner))
        assertNull(scopedOpenCodeStatus(receipts,owner.copy(runtimeId="linux-b")))
        assertNull(scopedOpenCodeStatus(receipts,owner.copy(profile="personal")))
        assertNull(scopedOpenCodeStatus(receipts,owner.copy(transport="bridge" to "local:2")))
        assertNull(scopedOpenCodeStatus(receipts,owner.copy(nativeGeneration="native-b")))
        assertNull(scopedOpenCodeStatus(receipts,null))
        assertTrue(owner.sameConnection(owner.copy(nativeGeneration="native-b")))
        assertFalse(owner.sameConnection(owner.copy(runtimeId="linux-b")))
    }
}
