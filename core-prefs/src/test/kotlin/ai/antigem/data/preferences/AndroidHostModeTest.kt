package ai.antigem.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidHostModeTest {
    @Test fun existingInstallKeepsItsCurrentResidentBehavior() {
        assertEquals(AndroidHostMode.CONTINUOUS, decodeAndroidHostMode(null))
        assertEquals(AndroidHostMode.CONTINUOUS, decodeAndroidHostMode("invalid"))
    }
    @Test fun onDemandSleepsOnlyWithConfirmedIdleAndNoVisibleActivity() {
        assertTrue(AndroidHostMode.ON_DEMAND.canSleep(false, true, false))
        assertFalse(AndroidHostMode.ON_DEMAND.canSleep(false, false, false))
        assertFalse(AndroidHostMode.ON_DEMAND.canSleep(true, true, false))
        assertFalse(AndroidHostMode.ON_DEMAND.canSleep(false, true, true))
        assertFalse(AndroidHostMode.CONTINUOUS.canSleep(false, true, false))
    }
}
