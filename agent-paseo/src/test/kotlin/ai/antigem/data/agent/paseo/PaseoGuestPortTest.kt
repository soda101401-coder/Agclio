package ai.antigem.data.agent.paseo

import ai.antigem.data.local.LinuxTerminalRuntime
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaseoGuestPortTest {
    @Test fun eachGuestHasAStableDistinctDefault() {
        val ports = LinuxTerminalRuntime.entries.map(::paseoGuestPort)
        assertEquals(ports.size, ports.distinct().size)
        assertFalse(6799 in ports)
        assertEquals(6800, paseoGuestPort(LinuxTerminalRuntime.UBUNTU))
    }

    @Test fun migratesLegacyDefaultWithoutChangingOtherConfig() {
        val config = JSONObject().put("daemon", JSONObject().put("listen", "127.0.0.1:6799")
            .put("relay", JSONObject().put("enabled", false)))
        assertTrue(migratePaseoGuestPort(config, 6800))
        assertEquals("127.0.0.1:6800", config.getJSONObject("daemon").getString("listen"))
        assertFalse(config.getJSONObject("daemon").getJSONObject("relay").getBoolean("enabled"))
        assertFalse(migratePaseoGuestPort(config, 6800))
    }

    @Test fun keepsCustomPortsAndTermuxDefault() {
        val config = JSONObject().put("daemon", JSONObject().put("listen", "127.0.0.1:7777"))
        assertFalse(migratePaseoGuestPort(config, 6800))
        assertEquals("127.0.0.1:7777", config.getJSONObject("daemon").getString("listen"))
        config.getJSONObject("daemon").put("listen", "localhost:6799")
        assertFalse(migratePaseoGuestPort(config, 6799))
        assertTrue(migratePaseoGuestPort(config, 6801))
    }
}
