package ai.antigem.data.session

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
        val req = ExpandPromptRequest(
            profile = "work",
            provider = "codex",
            conversationId = "conv-1",
            rawText = "/automation check",
            isFirstTurn = true,
            memorySnippets = listOf("prefers rust"),
        )
        val encoded = SessionRuntimeJson.encodeToString(req)
        assertTrue(encoded.contains("\"conversation_id\":\"conv-1\""))
        assertTrue(encoded.contains("\"raw_text\":\"/automation check\""))
        assertTrue(encoded.contains("\"is_first_turn\":true"))
        assertTrue(encoded.contains("\"memory_snippets\":[\"prefers rust\"]"))

        val expandRaw = """
            {
              "expanded_text": "<antigem-expansion>expanded</antigem-expansion>",
              "matched_slash": "automation",
              "injected_context_ids": ["ctx-1"]
            }
        """.trimIndent()
        val expandParsed = SessionRuntimeJson.decodeFromString(ExpandPromptResponse.serializer(), expandRaw)
        assertEquals("automation", expandParsed.matchedSlash)
        assertEquals(listOf("ctx-1"), expandParsed.injectedContextIds)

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
    fun `decodes paseo v2 config status and prepare team responses`() {
        val cfgRaw = """
            {
              "success": true,
              "config": {
                "enabled": true,
                "mode": "MANUAL",
                "endpoint": "ws://10.0.0.5:6767/ws",
                "authMode": "PASSWORD",
                "dataDirectory": "",
                "hasPassword": true,
                "hasLocalCredential": false,
                "consoleUrl": "http://10.0.0.5:6767/",
                "localHostAvailable": false
              }
            }
        """.trimIndent()
        val cfg = SessionRuntimeJson.decodeFromString(PaseoV2ConfigResponse.serializer(), cfgRaw).config
        assertEquals("MANUAL", cfg.mode)
        assertTrue(cfg.hasPassword)
        assertEquals("http://10.0.0.5:6767/", cfg.consoleUrl)

        val prepRaw = """
            {
              "success": true,
              "providerId": "codex",
              "providerAvailable": true,
              "toolsInjected": true,
              "ready": true,
              "models": [{"id": "gpt-5.4"}]
            }
        """.trimIndent()
        val prep = SessionRuntimeJson.decodeFromString(PaseoV2PrepareTeamResponse.serializer(), prepRaw)
        assertTrue(prep.ready)
        assertEquals("codex", prep.providerId)
        assertEquals(1, prep.models.size)
    }

    @Test
    fun `decodes agy codex claude webpreview dsh and marketplace v2 schemas`() {
        val agyCfg = SessionRuntimeJson.decodeFromString(
            AgyConfigV2Response.serializer(),
            """{"success":true,"runtimeId":"local","source":"hub","config":{"autoExecutionPolicy":"CASCADE_COMMANDS_AUTO_EXECUTION_OFF","enableTerminalSandbox":false,"planningMode":"PLANNING_MODE_ON"}}""",
        )
        assertTrue(agyCfg.success)
        assertEquals("PLANNING_MODE_ON", agyCfg.config.planningMode)

        val claudeQuota = SessionRuntimeJson.decodeFromString(
            ClaudeQuotaGroupsV2Response.serializer(),
            """{"success":true,"profile":"default","rateLimitsAvailable":true,"groups":[{"id":"all","title":"All models","fiveHour":{"label":"5h","remaining":0.8,"usedPercent":20.0}}]}""",
        )
        assertEquals(1, claudeQuota.groups.size)
        assertEquals("all", claudeQuota.groups.single().id)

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

        val preview = SessionRuntimeJson.decodeFromString(
            WebPreviewSessionsV2Response.serializer(),
            """{"success":true,"profile":"default","sessions":[{"id":"port-5173","url":"http://localhost:5173/","port":5173,"active":true}]}""",
        )
        assertEquals(5173, preview.sessions.single().port)
    }

    @Test
    fun providerAuthStatusWave24RetryableAndTimeoutHelpers() {
        val revoked = SessionRuntimeJson.decodeFromString(
            ProviderAuthStatus.serializer(),
            """{"provider":"codex","profile":"default","phase":"expired","error":"OAuth error: invalid_grant","nativeExt":{"retryable":false}}""",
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
}
