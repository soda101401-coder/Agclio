package ai.antigem.ui.drawer

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceCardCornerTest {
    @Test
    fun openingBounceNeverPassesANegativeCornerToCompose() {
        // The reported -0.93574834 px overshoot on a 3.25x display.
        val overshoot = (-0.93574834f / 3.25f).dp
        assertEquals(0.dp, boundedWorkspaceCardCorner(overshoot, 22.dp))
    }

    @Test
    fun closingBounceDoesNotExceedTheCardRadius() {
        assertEquals(22.dp, boundedWorkspaceCardCorner(22.7.dp, 22.dp))
    }

    @Test
    fun intermediateFramesAndEndpointsArePreserved() {
        for (radius in listOf(0.dp, 8.dp, 22.dp)) {
            assertEquals(radius, boundedWorkspaceCardCorner(radius, 22.dp))
        }
    }
}
