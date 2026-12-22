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
}
