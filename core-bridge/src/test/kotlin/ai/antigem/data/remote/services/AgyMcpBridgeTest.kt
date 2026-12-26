package ai.antigem.data.remote.services

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyMcpBridgeTest {
    @Test fun nativeStateRetainsConfigAndToolMetadataWithoutPublishingTheOAuthUrl() {
        val state = decodeAgyMcpStates(Json.parseToJsonElement("""
            {"states":[{"spec":{"serverName":"demo","serverUrl":"https://example.test/mcp",
                "headers":{"X-Key":"stored"},"env":{"MODE":"native"},"disabled":true},
                "status":4,"tools":[{"name":"list","jsonSchemaString":"{}"}],
                "serverInfo":{"version":"1.2"},"toolErrors":["not loaded"],
                "authUrl":"https://example.test/oauth","needsPluginSignIn":true}]}
        """).jsonObject).single()
        assertEquals("MCP_SERVER_STATUS_DISABLED_BY_ADMIN", state.status)
        assertFalse(state.isEnabled)
        assertEquals(mapOf("X-Key" to "stored"), state.spec?.headers)
        assertEquals(mapOf("MODE" to "native"), state.spec?.env)
        assertEquals("{}", state.tools.single().inputSchema)
        assertEquals("1.2", state.serverVersion)
        assertEquals(listOf("not loaded"), state.toolErrors)
        assertTrue(state.oauthAvailable)
        assertTrue(state.needsPluginSignIn)
    }

    @Test fun nativeEmptyListIsAcceptedButMalformedListIsNotAnEmptySuccess() {
        assertTrue(decodeAgyMcpStates(Json.parseToJsonElement("""{"states":[]}""").jsonObject).isEmpty())
        assertTrue(runCatching {
            decodeAgyMcpStates(Json.parseToJsonElement("""{"states":"missing"}""").jsonObject)
        }.isFailure)
    }
}
