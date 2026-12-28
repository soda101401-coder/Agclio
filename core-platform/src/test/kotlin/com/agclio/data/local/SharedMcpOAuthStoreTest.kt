package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedMcpOAuthStoreTest {

    @Test
    fun roundTripsOAuthRecordJson() {
        val original = SharedMcpOAuthRecord(
            mcpId = "0123456789abcdef0123456789abcdef",
            serverUrl = "https://mcp.example.com/v1",
            accessToken = "at_live_123",
            refreshToken = "rt_live_456",
            tokenType = "Bearer",
            expiresAtEpochSec = 1_800_000_000L,
            scope = "mcp:read mcp:write",
            clientId = "client_abc",
            clientSecret = "secret_xyz",
            tokenEndpoint = "https://auth.example.com/oauth/token",
            revocationEndpoint = "https://auth.example.com/oauth/revoke",
            issuer = "https://auth.example.com",
            resource = "https://mcp.example.com/v1",
            updatedAtEpochSec = 1_799_996_400L
        )
        val encoded = SharedMcpOAuthStore.encodeRecordJson(original)
        val decoded = SharedMcpOAuthStore.decodeRecordJson(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun computesStatusTransitionsWithSkew() {
        val record = SharedMcpOAuthRecord(
            mcpId = "a".repeat(32),
            serverUrl = "https://mcp.example.com/v1",
            accessToken = "tok",
            expiresAtEpochSec = 1000L,
            clientId = "cid",
            tokenEndpoint = "https://auth.example.com/token"
        )
        assertEquals(SharedMcpOAuthStatus.AUTHORIZED, record.statusAt(nowEpochSec = 800L, refreshSkewSec = 120L))
        assertEquals(SharedMcpOAuthStatus.EXPIRING_SOON, record.statusAt(nowEpochSec = 900L, refreshSkewSec = 120L))
        assertEquals(SharedMcpOAuthStatus.EXPIRED, record.statusAt(nowEpochSec = 1000L, refreshSkewSec = 120L))

        val nonExpiring = record.copy(expiresAtEpochSec = null)
        assertEquals(SharedMcpOAuthStatus.AUTHORIZED, nonExpiring.statusAt(nowEpochSec = 9_999_999L))
        assertEquals("Bearer tok", nonExpiring.authorizationHeaderValue())
    }

    @Test
    fun replacesOrClearsAuthorizationHeaderCaseInsensitively() {
        val headers = mapOf(
            "X-Tenant" to "alpha",
            "authorization" to "Bearer old_token"
        )
        val updated = SharedMcpOAuthStore.withAuthorizationHeader(headers, "Bearer new_token")
        assertEquals(mapOf("X-Tenant" to "alpha", "Authorization" to "Bearer new_token"), updated)

        val cleared = SharedMcpOAuthStore.withAuthorizationHeader(updated, null)
        assertEquals(mapOf("X-Tenant" to "alpha"), cleared)
    }

    @Test
    fun computesExpiresAtOnlyForPositiveDuration() {
        assertEquals(1360L, SharedMcpOAuthStore.computeExpiresAtEpochSec(1000L, 360L))
        assertNull(SharedMcpOAuthStore.computeExpiresAtEpochSec(1000L, 0L))
        assertNull(SharedMcpOAuthStore.computeExpiresAtEpochSec(1000L, -5L))
        assertNull(SharedMcpOAuthStore.computeExpiresAtEpochSec(1000L, null))
    }
}
