package com.agclio.data.remote

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class ExternalMcpAccessAndPolicyTest {

    @Test
    fun privateAndLanAddressesAcceptedPublicRejected() {
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("172.16.4.1")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("192.168.1.42")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("100.64.0.1")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("100.127.255.254")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("fd00::1")))
        assertTrue(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("fe80::1")))

        assertFalse(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("172.32.0.1")))
        assertFalse(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("100.63.255.255")))
        assertFalse(ExternalMcpAccess.isPrivateOrLanAddress(InetAddress.getByName("2606:4700:4700::1111")))
    }

    @Test
    fun hostHeaderBlocksDnsRebindingAndEnforcesLanFlag() {
        assertTrue(ExternalMcpAccess.isValidHostHeader("127.0.0.1:18923", 18923, lanEnabled = false))
        assertTrue(ExternalMcpAccess.isValidHostHeader("localhost:18923", 18923, lanEnabled = false))
        assertFalse(ExternalMcpAccess.isValidHostHeader("192.168.1.10:18923", 18923, lanEnabled = false))

        assertTrue(ExternalMcpAccess.isValidHostHeader("192.168.1.10:18923", 18923, lanEnabled = true, allowedLanHosts = setOf("192.168.1.10")))
        assertFalse(ExternalMcpAccess.isValidHostHeader("192.168.1.11:18923", 18923, lanEnabled = true, allowedLanHosts = setOf("192.168.1.10")))
        assertFalse(ExternalMcpAccess.isValidHostHeader("localhost:18923", 18923, lanEnabled = true, allowedLanHosts = setOf("192.168.1.10")))
        assertTrue(ExternalMcpAccess.isValidHostHeader("[fd12::1]:18923", 18923, lanEnabled = true, allowedLanHosts = setOf("fd12:0:0:0:0:0:0:1")))
        assertNull(ExternalMcpAccess.parseIpLiteralOrNull("256.1.2.3"))
        assertFalse(ExternalMcpAccess.isValidHostHeader("evil.example.com:18923", 18923, lanEnabled = true))
        assertFalse(ExternalMcpAccess.isValidHostHeader("8.8.8.8:18923", 18923, lanEnabled = true))
        assertFalse(ExternalMcpAccess.isValidHostHeader("192.168.1.10:9999", 18923, lanEnabled = true))
    }

    @Test
    fun authRateLimiterTriggersAfterTenFailuresAndExpires() {
        var now = 1_000_000L
        val limiter = ExternalMcpAccess.AuthRateLimiter(maxFailures = 10, windowMs = 60_000L) { now }
        repeat(9) {
            limiter.recordFailure("192.168.1.5")
            assertNull(limiter.retryAfterSeconds("192.168.1.5"))
        }
        limiter.recordFailure("192.168.1.5")
        val retryAfter = limiter.retryAfterSeconds("192.168.1.5")
        assertNotNull(retryAfter)
        assertTrue(retryAfter!! in 1..60)
        assertNull(limiter.retryAfterSeconds("192.168.1.6"))

        now += 61_000L
        assertNull(limiter.retryAfterSeconds("192.168.1.5"))
    }

    @Test
    fun policyClassificationAndAuditRingBufferCapacity() {
        assertEquals(ExternalMcpTier.READ_ONLY, ExternalMcpPolicy.classifyTool("agclio_status"))
        assertEquals(ExternalMcpTier.READ_ONLY, ExternalMcpPolicy.classifyTool("app_functions_list"))
        assertEquals(ExternalMcpTier.AGENT_DRIVE, ExternalMcpPolicy.classifyTool("agclio_run_agent"))
        assertEquals(ExternalMcpTier.PHONE_READ, ExternalMcpPolicy.classifyTool("android_get_ui_tree"))
        assertEquals(ExternalMcpTier.PHONE_ACT, ExternalMcpPolicy.classifyTool("android_tap"))
        assertEquals(ExternalMcpTier.APP_FUNCTIONS, ExternalMcpPolicy.classifyTool("app_functions_execute"))

        assertFalse(ExternalMcpPolicy.requiresRuntimeApproval(ExternalMcpTier.READ_ONLY, isRemoteLanClient = true))
        assertFalse(ExternalMcpPolicy.requiresRuntimeApproval(ExternalMcpTier.PHONE_READ, isRemoteLanClient = false))
        assertTrue(ExternalMcpPolicy.requiresRuntimeApproval(ExternalMcpTier.PHONE_READ, isRemoteLanClient = true))
        assertTrue(ExternalMcpPolicy.requiresRuntimeApproval(ExternalMcpTier.PHONE_ACT, isRemoteLanClient = false))

        val log = ExternalMcpAuditLog(capacity = 3)
        repeat(5) { idx ->
            log.record(
                ExternalMcpAuditEntry(
                    timestampMs = idx.toLong(),
                    remoteIp = "192.168.1.2",
                    tool = "tool_$idx",
                    tier = ExternalMcpTier.READ_ONLY,
                    decision = ExternalMcpDecision.ALLOWED,
                    durationMs = 12L
                )
            )
        }
        val snapshot = log.snapshot()
        assertEquals(3, snapshot.size)
        assertEquals("tool_4", snapshot.first().tool)
        assertEquals("tool_2", snapshot.last().tool)
        val repeated = snapshot.first()
        log.record(repeated)
        log.record(repeated)
        assertEquals(3, log.snapshot().map { it.sequence }.distinct().size)
    }

    @Test
    fun approvalTenMinuteTierGrantExpiresAndResets() {
        var now = 10_000L
        ExternalMcpApproval.clockMs = { now }
        ExternalMcpApproval.reset(null)
        assertFalse(ExternalMcpApproval.hasActiveTierGrant(ExternalMcpTier.PHONE_ACT))
        ExternalMcpApproval.grantTierForTenMinutes(ExternalMcpTier.PHONE_ACT)
        assertTrue(ExternalMcpApproval.hasActiveTierGrant(ExternalMcpTier.PHONE_ACT))
        now += 10 * 60_000L + 1
        assertFalse(ExternalMcpApproval.hasActiveTierGrant(ExternalMcpTier.PHONE_ACT))
        ExternalMcpApproval.reset(null)
    }

    @Test
    fun approvalGrantIsClientScopedAndRevocationAppliesBeforeDispatch() {
        ExternalMcpApproval.reset()
        try {
            ExternalMcpApproval.grantTierForTenMinutes(ExternalMcpTier.PHONE_ACT, "192.168.1.2")
            assertTrue(ExternalMcpApproval.hasActiveTierGrant(ExternalMcpTier.PHONE_ACT, "192.168.1.2"))
            assertFalse(ExternalMcpApproval.hasActiveTierGrant(ExternalMcpTier.PHONE_ACT, "192.168.1.3"))
            ExternalMcpApproval.revokeTier(ExternalMcpTier.PHONE_ACT, null)
            assertFalse(ExternalMcpApproval.hasActiveTierGrant(ExternalMcpTier.PHONE_ACT, "192.168.1.2"))
            var allowed = true
            ExternalMcpApproval.testApprovalHandler = { _, _, _ ->
                allowed = false
                ExternalMcpDecision.ALLOWED
            }
            assertEquals(ExternalMcpDecision.DENIED, ExternalMcpApproval.requestApproval(null, "android_tap", ExternalMcpTier.PHONE_ACT, "192.168.1.2", admitted = { allowed }))
        } finally {
            ExternalMcpApproval.testApprovalHandler = null
            ExternalMcpApproval.reset()
        }
    }
    
    @Test
    fun nativeMcpReceiptPreservesImageAndText() {
        val raw = org.json.JSONObject("""{"content":[{"type":"image","mimeType":"image/jpeg","data":"YWJj"},{"type":"text","text":"screen"}]}""")
        val receipt = ExternalMcpExtensions.nativeMcpResult(raw)
        val content = receipt["content"] as kotlinx.serialization.json.JsonArray
        assertEquals(kotlinx.serialization.json.JsonPrimitive("image"), (content[0] as kotlinx.serialization.json.JsonObject)["type"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("YWJj"), (content[0] as kotlinx.serialization.json.JsonObject)["data"])
    }
}
