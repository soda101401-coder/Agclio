package com.agclio.navigation

import com.agclio.AppViewMode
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
