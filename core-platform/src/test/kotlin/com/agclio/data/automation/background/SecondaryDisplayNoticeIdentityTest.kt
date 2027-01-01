package com.agclio.data.automation.background

import org.junit.Assert.*
import org.junit.Test

class SecondaryDisplayNoticeIdentityTest {
    @Test fun exactLeaseDoesNotMatchReusedDisplayOrRestartedProcess() {
        val active = ExperimentalPhoneSession.DisplayNotice(71, 2, "native-token", "host")
        assertTrue(active.matches(71, 2, "native-token", "host"))
        assertFalse(active.matches(72, 2, "native-token", "host"))
        assertFalse(active.matches(71, 3, "native-token", "host"))
        assertFalse(active.matches(71, 2, "new-process-token", "host"))
        assertFalse(active.matches(71, 2, "native-token", "other"))
    }
}
