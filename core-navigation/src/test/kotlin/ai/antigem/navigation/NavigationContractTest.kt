package ai.antigem.navigation

import ai.antigem.AppViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationContractTest {
    @Test
    fun appViewMode_roundTripsLosslesslyWithAppRoute() {
        for (mode in AppViewMode.entries) {
            val route = mode.toAppRoute()
            assertEquals(mode, route.toViewModeOrNull())
        }
    }

    @Test
    fun settingsRoute_preservesOptionalSectionAndDetailIds() {
        val route = AppRoute.Settings(sectionId = "CODEX_PAGE", detailId = "MCP")
        assertEquals("CODEX_PAGE", route.sectionId)
        assertEquals("MCP", route.detailId)
        assertNull(AppRoute.Settings().detailId)
        assertNull(route.toViewModeOrNull())
    }
}
