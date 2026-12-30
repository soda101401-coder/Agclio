package com.agclio.data.local

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgyLocalSandboxDefaultsTest {
    @Test fun defaultsOnlyFillUnsetKeys() {
        val settings = JSONObject().put("agentMode", "manual").put("toolPermission", "ask")
        assertTrue(applyAgyNativeDefaults(settings))
        assertFalse(settings.getBoolean("enableTerminalSandbox"))
        assertTrue(settings.getBoolean("allowNonWorkspaceAccess"))
        assertEquals("manual", settings.getString("agentMode"))
        assertEquals("ask", settings.getString("toolPermission"))
        assertFalse(applyAgyNativeDefaults(settings))
    }

    @Test fun explicitNativePolicyRemainsAuthoritative() {
        val settings = JSONObject().put("enableTerminalSandbox", true).put("allowNonWorkspaceAccess", false)
        assertFalse(applyAgyNativeDefaults(settings))
        assertTrue(settings.getBoolean("enableTerminalSandbox"))
        assertFalse(settings.getBoolean("allowNonWorkspaceAccess"))
    }
}
