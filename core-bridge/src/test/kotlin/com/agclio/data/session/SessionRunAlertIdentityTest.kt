package com.agclio.data.session

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SessionRunAlertIdentityTest {
    @Test fun distinctAcpRequestsAndNativeTurnsNeverShareNoticeReceipt() {
        val key = SessionKey("work", ProviderId.ACP, "s")
        val request = ApprovalItem("1", "acp_permission", "Fixture")
        val first = SessionSnapshot(key, runState = RunState(activeTurnId = "native-a"),
            nativeExt = buildJsonObject { put("runtimeId", "runtime"); put("executionId", "execution") })
        val original = first.approvalAlertIdentity(request)
        assertEquals(original, first.copy(bridgeEpoch = 2, revision = 5).approvalAlertIdentity(request))
        assertNotEquals(original, first.approvalAlertIdentity(request.copy(requestId = "2")))
        assertNotEquals(original, first.copy(runState = first.runState.copy(activeTurnId = "native-b")).approvalAlertIdentity(request))
        assertNotEquals(original, first.copy(nativeExt = buildJsonObject {
            put("runtimeId", "runtime"); put("executionId", "replacement")
        }).approvalAlertIdentity(request))
    }
}
