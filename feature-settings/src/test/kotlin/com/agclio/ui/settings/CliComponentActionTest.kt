package com.agclio.ui.settings

import org.junit.Assert.*
import org.junit.Test

class CliComponentActionTest {
    @Test fun installedButOfflineDoesNotLoseTheUpdateEntry() {
        assertEquals(CliComponentAction.UPDATE, cliComponentAction(true, true, false))
        assertEquals(CliComponentAction.INSTALL, cliComponentAction(true, false, true))
        assertEquals(CliComponentAction.NONE, cliComponentAction(true, false, false))
        assertEquals(CliComponentAction.NONE, cliComponentAction(false, true, false))
    }

    @Test fun exactRunningActionSurvivesTemporaryInstallationProjectionLoss() {
        assertEquals(CliComponentAction.UPDATE, cliComponentAction(true, false, false, "update"))
        assertEquals(CliComponentAction.INSTALL, cliComponentAction(true, true, false, "install"))
        assertEquals(CliComponentAction.NONE, cliComponentAction(false, true, false, "update"))
    }

    @Test fun anUpdateRequiresAComparableNewerRealRelease() {
        assertTrue(cliUpdateComparison("1.10.0", "1.9.0")!! > 0)
        assertEquals(0, cliUpdateComparison("v1.10.0", "1.10.0"))
        assertTrue(cliUpdateComparison("1.10.0", "1.11.0")!! < 0)
        assertNull(cliUpdateComparison("1.10.0", null))
        assertNull(cliUpdateComparison("1.10.0", "installed"))
        assertNull(cliUpdateComparison(null, "1.10.0"))
        assertNull(cliUpdateComparison("", "1.10.0"))
    }
}
