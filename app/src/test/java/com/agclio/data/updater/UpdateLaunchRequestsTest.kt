package com.agclio.data.updater

import org.junit.Assert.*
import org.junit.Test

class UpdateLaunchRequestsTest {
    @Test fun coldNotificationAndWarmSingleTaskDeliveryUseExplicitRequests() {
        val cold = UpdateLaunchRequests()
        assertTrue(cold.open(UpdateLaunchRequests.OPEN_ACTION,"cold-token"))
        val coldRequest = cold.requests.tryReceive().getOrThrow()
        assertTrue(coldRequest.explicit)
        cold.complete(coldRequest)
        assertTrue(cold.requests.tryReceive().isFailure)
        val warm = UpdateLaunchRequests()
        warm.normalLaunch()
        assertFalse(warm.requests.tryReceive().getOrThrow().explicit)
        assertFalse(warm.open("android.intent.action.VIEW",null))
        assertTrue(warm.requests.tryReceive().isFailure)
        assertTrue(warm.open(UpdateLaunchRequests.OPEN_ACTION,"warm-token"))
        assertTrue(warm.requests.tryReceive().getOrThrow().explicit)
        assertTrue(UpdateLaunchRequests.shouldCheck(true, 0))
        assertFalse(UpdateLaunchRequests.shouldCheck(false, 0))
        assertTrue(UpdateLaunchRequests.shouldCheck(false, 12))
    }

    @Test fun restoredActivityConsumesFreshNotificationAndDoesNotReplayHandledOnes() {
        val restored = UpdateLaunchRequests()
        restored.restore("previous", null)
        assertTrue(restored.open(UpdateLaunchRequests.OPEN_ACTION, "previous"))
        assertTrue(restored.requests.tryReceive().isFailure)
        assertTrue(restored.open(UpdateLaunchRequests.OPEN_ACTION, "new-click"))
        val request = restored.requests.tryReceive().getOrThrow()
        assertEquals("new-click", request.token)
        assertEquals("new-click", restored.pendingToken)

        val rotated = UpdateLaunchRequests()
        rotated.restore(restored.handledToken, restored.pendingToken)
        assertTrue(rotated.open(UpdateLaunchRequests.OPEN_ACTION, "new-click"))
        val resumed = rotated.requests.tryReceive().getOrThrow()
        assertEquals("new-click", resumed.token)
        assertTrue(rotated.requests.tryReceive().isFailure)
        rotated.complete(resumed)
        assertNull(rotated.pendingToken)
        assertEquals("new-click", rotated.handledToken)

        val finished = UpdateLaunchRequests()
        finished.restore(rotated.handledToken, rotated.pendingToken)
        assertTrue(finished.open(UpdateLaunchRequests.OPEN_ACTION, "new-click"))
        assertTrue(finished.requests.tryReceive().isFailure)
    }
}
