package ai.antigem.data.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdbConnectionInputTest {
    @Test fun acceptsAddressOrHostnameWithoutAPort() {
        assertEquals("localhost", normalizeAdbConnectionHost(" localhost "))
        assertEquals("192.168.1.20", normalizeAdbConnectionHost("192.168.1.20"))
        assertEquals("android-device.local", normalizeAdbConnectionHost("android-device.local"))
        assertEquals("[::1]", normalizeAdbConnectionHost("::1"))
        assertEquals("[::1]", normalizeAdbConnectionHost("[::1]"))
    }

    @Test fun rejectsInvalidHostsAndPorts() {
        assertNull(normalizeAdbConnectionHost(""))
        assertNull(normalizeAdbConnectionHost("example.com:5555"))
        assertNull(normalizeAdbConnectionHost("999.168.1.20"))
        assertNull(normalizeAdbConnectionHost("not a hostname"))
        assertNull(normalizeAdbConnectionHost("-not-a-host"))
        assertNull(parseAdbConnectionPort("0"))
        assertNull(parseAdbConnectionPort("65536"))
        assertNull(parseAdbConnectionPort("+5555"))
        assertEquals(5555, parseAdbConnectionPort(" 5555 "))
        assertEquals(65535, parseAdbConnectionPort("65535"))
    }
}
