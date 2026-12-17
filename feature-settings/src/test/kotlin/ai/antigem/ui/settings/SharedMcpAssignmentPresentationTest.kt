package ai.antigem.ui.settings

import ai.antigem.data.agent.extensions.SharedMcpState
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedMcpAssignmentPresentationTest {
    @Test fun chipOnlySelectsConfiguredOrScheduledTargetsAndCanRetryMissingTargets() {
        for ((state, expected) in mapOf(
            SharedMcpState.OFF to Triple(false, true, null),
            SharedMcpState.ASSIGNED to Triple(true, false, false),
            SharedMcpState.PENDING_SESSION to Triple(true, false, false),
            SharedMcpState.MISSING to Triple(false, true, null),
            SharedMcpState.CONFLICT to Triple(false, null, null),
            SharedMcpState.UNAVAILABLE to Triple(false, null, null)
        )) {
            assertEquals(state.name, expected.first, state.isSelectedForSharedMcp())
            assertEquals(state.name, expected.second, state.sharedMcpChipAction(oldAddress = false))
            assertEquals(state.name, expected.third, state.sharedMcpChipAction(oldAddress = true))
        }
    }
}
