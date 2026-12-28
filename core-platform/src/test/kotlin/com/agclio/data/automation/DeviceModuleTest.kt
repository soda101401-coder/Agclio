package com.agclio.data.automation

import org.junit.Assert.assertNull
import org.junit.Test

class DeviceModuleTest {
    @Test
    fun accessibilityService_startsDetachedInUnitTest() {
        assertNull(AutomationAccessibilityService.instance)
    }
}
