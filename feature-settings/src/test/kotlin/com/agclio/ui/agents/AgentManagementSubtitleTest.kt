package com.agclio.ui.agents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentManagementSubtitleTest {
    @Test
    fun enableReceiptAndAccountRefreshNeverRemoveTheSubtitleLine() {
        val disabled = agentManagementSubtitle(null, "Tap to enable", "Enabled")
        val enabled = agentManagementSubtitle(null, null, "Enabled")
        val signingIn = agentManagementSubtitle(null, "Signing in", "Enabled")
        val signedIn = agentManagementSubtitle(null, "owner@example.test", "Enabled")
        val failed = agentManagementSubtitle(null, "Sign in again", "Enabled")
        assertEquals(listOf("Tap to enable", "Enabled", "Signing in", "owner@example.test", "Sign in again"),
            listOf(disabled, enabled, signingIn, signedIn, failed))
        assertTrue(listOf(disabled, enabled, signingIn, signedIn, failed).all { it.isNotBlank() })
    }

    @Test
    fun nativeAndAcpLabelsRemainSeparateFromAccountReadiness() {
        assertEquals("ACP", agentManagementSubtitle("ACP", null, "Enabled"))
        assertEquals("ACP · Sign in required", agentManagementSubtitle("ACP", "Sign in required", "Enabled"))
        assertEquals("Enabled", agentManagementSubtitle("", " ", "Enabled"))
    }
}
