package com.agclio.data.session

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgclioV2ServicesModelsTest {

    @Test
    fun decodesAuthStatusWithOmittedQuotasAndNativeExt() {
        val raw = """
            {
              "success": true,
              "profile": "default",
              "status": {
                "provider": "agy",
                "profile": "default",
                "phase": "signedIn",
                "accountLabel": "demo@example.com",
                "plan": "pro",
                "updatedAtMs": 1700000000000
              },
              "statuses": [
                {
                  "provider": "agy",
                  "profile": "default",
                  "phase": "signedIn",
                  "accountLabel": "demo@example.com",
                  "plan": "pro",
                  "updatedAtMs": 1700000000000
                }
              ]
            }
        """.trimIndent()

        val parsed = SessionRuntimeJson.decodeFromString(AuthStatusListResponse.serializer(), raw)
        assertTrue(parsed.success)
        assertEquals(ProviderId.AGY, parsed.status?.provider)
        assertEquals(AuthPhase.SIGNED_IN, parsed.status?.phase)
        assertEquals(emptyList<QuotaWindow>(), parsed.status?.quotas)
        assertEquals(JsonNull, parsed.status?.nativeExt)
    }

    @Test
    fun decodesAcpDiscoveryAndEncodesRegistryMutation() {
        val raw = """
            {
              "success": true,
              "runtimeId": "linux",
              "providers": [
                {
                  "id": "provider:npm:codex-acp",
                  "name": "Codex ACP",
                  "command": ["codex-acp"],
                  "source": "npm",
                  "usesAgyAccount": false
                }
              ],
              "savedCount": 0,
              "discoveredCount": 1
            }
        """.trimIndent()

        val parsed = SessionRuntimeJson.decodeFromString(AcpDiscoverResponse.serializer(), raw)
        assertTrue(parsed.success)
        assertEquals("linux", parsed.runtimeId)
        assertEquals(1, parsed.discoveredCount)
        assertEquals(AcpProviderSource.NPM, parsed.providers.single().source)

        val mutation = SessionRuntimeJson.encodeToString(
            AcpRegistryMutationRequest(action = "delete", id = "provider:manual:1234"),
        )
        assertTrue(mutation.contains("\"action\":\"delete\""))
        assertTrue(mutation.contains("\"id\":\"provider:manual:1234\""))
    }

    @Test
    fun roundTripsSnakeCasePromptPipelineWireSchemas() {
        val ctxRaw = """
            {
              "success": true,
              "profile": "default",
              "entries": [
                {
                  "id": "ctx-1",
                  "title": "Rules",
                  "content": "Use Rust",
                  "enabled": true,
                  "frequency": "every_turn",
                  "updated_at_ms": 1700000001000
                }
              ]
            }
        """.trimIndent()
        val ctxParsed = SessionRuntimeJson.decodeFromString(GlobalContextsResponse.serializer(), ctxRaw)
        assertEquals(ContextFrequency.EVERY_TURN, ctxParsed.entries.single().frequency)
        assertEquals(1700000001000L, ctxParsed.entries.single().updatedAtMs)

        val slashRaw = """
            {
              "success": true,
              "profile": "default",
              "commands": [
                {
                  "name": "automation",
                  "description": "builtin",
                  "template": "run",
                  "builtin": true,
                  "provider_scope": null
                }
              ]
            }
        """.trimIndent()
        val slashParsed = SessionRuntimeJson.decodeFromString(SlashCommandsResponse.serializer(), slashRaw)
        assertNull(slashParsed.commands.single().providerScope)
        assertTrue(slashParsed.commands.single().builtin)
    }

    @Test
    fun `decodes agy codex claude webpreview dsh and marketplace v2 schemas`() {
        val agyCfg = SessionRuntimeJson.decodeFromString(
            AgyConfigV2Response.serializer(),
            """{"success":true,"runtimeId":"local","source":"hub","config":{"autoExecutionPolicy":"CASCADE_COMMANDS_AUTO_EXECUTION_OFF","enableTerminalSandbox":false,"planningMode":"PLANNING_MODE_ON"}}""",
        )
        assertTrue(agyCfg.success)
        assertEquals("PLANNING_MODE_ON", agyCfg.config.planningMode)

        val claudeVoice = SessionRuntimeJson.decodeFromString(
            ClaudeVoiceTokenV2Response.serializer(),
            """{"success":true,"token":{"available":true,"status":"valid","accessToken":"tok","expiresAtMs":9999999,"needsRefresh":false}}""",
        )
        assertTrue(claudeVoice.token.available)
        assertEquals("valid", claudeVoice.token.status)

        val dshPricing = SessionRuntimeJson.decodeFromString(
            DshPricingV2Response.serializer(),
            """{"success":true,"window":{"timestampMs":1787020200000,"isPeak":true,"window":"peak","multiplier":1.0,"beijingDate":"2026-08-18","beijingHour":10},"estimate":{"modelCanonicalId":"deepseek-flash","currency":"CNY","ratesPerMillion":{"cacheHit":0.04,"cacheMiss":2.0,"output":8.0},"estimatedCost":0.012}}""",
        )
        assertTrue(dshPricing.window.isPeak)
        assertEquals("deepseek-flash", dshPricing.estimate?.modelCanonicalId)

    }

    @Test
    fun providerAuthStatusWave24RetryableAndTimeoutHelpers() {
        val legacyOnly = SessionRuntimeJson.decodeFromString(
            ProviderAuthStatus.serializer(),
            """{"provider":"codex","profile":"default","phase":"expired","error":"OAuth error: invalid_grant","nativeExt":{"retryable":false,"accountId":"stale"}}""",
        )
        assertEquals(null, legacyOnly.isRetryable)
        assertEquals(null, legacyOnly.resolvedAccountId)

        val revoked = SessionRuntimeJson.decodeFromString(
            ProviderAuthStatus.serializer(),
            """{"provider":"codex","profile":"default","phase":"expired","error":"OAuth error: invalid_grant","canonicalMeta":{"retryable":false}}""",
        )
        assertEquals(false, revoked.isRetryable)
        assertTrue(revoked.isRevokedOrNonRetryable)
        assertTrue(!revoked.isSignInTimedOut)

        val transient = SessionRuntimeJson.decodeFromString(
            ProviderAuthStatus.serializer(),
            """{"provider":"claude","profile":"default","phase":"error","accountLabel":"Alice","email":"alice@example.com","error":"Network offline"}""",
        )
        assertEquals(null, transient.isRetryable)
        assertTrue(!transient.isRevokedOrNonRetryable)
        assertTrue(transient.hasAccountMetadata)

        val timedOut = SessionRuntimeJson.decodeFromString(
            ProviderAuthStatus.serializer(),
            """{"provider":"codex","profile":"default","phase":"error","error":"Sign-in timed out","nativeExt":{"retryable":"yes"}}""",
        )
        assertTrue(timedOut.isSignInTimedOut)
        assertEquals(null, timedOut.isRetryable)
    }

    @Test
    fun authCanonicalMetaOverridesLegacyNativeExtFields() {
        val status = SessionRuntimeJson.decodeFromString(
            ProviderAuthStatus.serializer(),
            """{
                "provider":"codex",
                "profile":"default",
                "phase":"signed_in",
                "canonicalMeta":{
                    "retryable":false,
                    "accountId":"acct-canonical",
                    "generation":"gen-2",
                    "codexQuotaDefaultLimitId":"primary"
                },
                "nativeExt":{
                    "retryable":true,
                    "accountId":"acct-stale",
                    "generation":"gen-old",
                    "codexQuotaDefaultLimitId":"stale"
                }
            }""",
        )
        assertEquals(false, status.isRetryable)
        assertEquals("acct-canonical", status.resolvedAccountId)
        assertEquals("acct-canonical", status.resolvedAccountOrServerId)
        assertEquals("gen-2", status.resolvedGeneration)
        assertEquals("primary", status.resolvedCodexQuotaDefaultLimitId)
    }
}
