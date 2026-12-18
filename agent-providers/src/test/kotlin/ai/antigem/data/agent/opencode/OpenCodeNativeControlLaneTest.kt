package ai.antigem.data.agent.opencode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeNativeControlLaneTest {
    @Test fun explicitPermissionWaitsUntilAgentAndItsPriorPresetAreConfirmed() = runBlocking {
        val lane = OpenCodeNativeControlLane()
        val postAgent = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            lane.run {
                events.add("agent")
                postAgent.await()
                events.add("carried-permission")
            }
        }
        val action = launch(start = CoroutineStart.UNDISPATCHED) {
            lane.run { events.add("explicit-permission") }
        }
        assertEquals(listOf("agent"), events)
        postAgent.complete(Unit)
        action.join()
        assertEquals(listOf("agent", "carried-permission", "explicit-permission"), events)
    }

    @Test fun historyModelReadCannotOverwriteNewSettingThatRanWhileSuspended() = runBlocking {
        val lane = OpenCodeNativeControlLane()
        val before = lane.modelRevision
        assertTrue(lane.allowsModelRead(before))
        lane.run(model = true) {
            assertFalse(lane.allowsModelRead(before))
            assertFalse(lane.allowsModelRead(lane.modelRevision))
        }
        assertFalse(lane.allowsModelRead(before))
        assertTrue(lane.allowsModelRead(lane.modelRevision))
        val afterWrite = lane.modelRevision
        lane.onNativeModelChange()
        assertFalse(lane.allowsModelRead(afterWrite))
        assertTrue(lane.allowsModelRead(lane.modelRevision))
    }
}
