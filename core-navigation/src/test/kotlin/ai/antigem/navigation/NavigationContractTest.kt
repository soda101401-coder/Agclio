package ai.antigem.navigation

import ai.antigem.AppViewMode
import org.junit.Assert.assertEquals
import org.junit.Test

class NavigationContractTest {
    @Test
    fun appViewMode_roundTripsLosslesslyWithAppRoute() {
        for (mode in AppViewMode.entries) {
            val route = mode.toAppRoute()
            assertEquals(mode, route.toViewModeOrNull())
        }
    }
}
