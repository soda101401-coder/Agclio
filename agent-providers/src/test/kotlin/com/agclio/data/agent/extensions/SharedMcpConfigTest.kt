package com.agclio.data.agent.extensions

import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SharedMcpConfigTest {
    @Test fun systemWorkflowNameAndCoveragePreserveNativeRoleAndUserOwnership() {
        val def = SharedMcpDefinition("agclio-novel-memory",url="http://127.0.0.1:12121/api/mcp/novel-memory",
            headers=mapOf("X-Bridge" to "1"),id=NOVEL_BUILTIN_ID)
        assertEquals(def.name,def.nativeName)
        assertEquals(def.name,def.legacyNativeName)
        val user=def.copy(id="1234567890abcdef1234567890abcdef")
        assertNotEquals(user.name,user.nativeName)
        for(agent in listOf(AgentKind.CLAUDE,AgentKind.OPENCODE,AgentKind.AGY)){
            val expected=nativeMcpConfig(def,agent)
            val role=nativeMcpConfig(def.copy(headers=def.headers+("X-Agclio-Novel-Role" to "review")),agent)
            assertTrue(matchesWorkflowBuiltinCoverage(def,expected,expected))
            assertFalse(matchesWorkflowBuiltinCoverage(def,expected,role))
            assertFalse(matchesWorkflowBuiltinCoverage(def,expected,JsonObject(expected+("enabled" to JsonPrimitive(false)))))
            assertFalse(matchesWorkflowBuiltinCoverage(user,expected,expected))
        }
    }

    @Test fun nativeNameFitsEveryProviderLimitAndKeepsLegacyAlias() {
        val def = SharedMcpDefinition(
            "android_automation_mcp",
            url = "http://127.0.0.1:8769/android",
            id = "537dea56c9e64440aa3bdd6ccbf82283",
        )
        assertTrue(def.nativeName.matches(Regex("[A-Za-z0-9_-]{1,32}")))
        assertEquals(32, def.nativeName.length)
        assertEquals("agclio_huggingface_0123456789ab", SharedMcpDefinition(
            "huggingface",
            url = "https://example.com/mcp",
            id = "0123456789abcdef0123456789abcdef",
        ).nativeName)
    }

    @Test fun eachProviderReceivesItsNativeTransportShape() {
        val http = SharedMcpDefinition("demo", url = "https://example.com/mcp", headers = mapOf("X-Test" to "abc"))
        assertEquals(JsonPrimitive("https://example.com/mcp"), nativeMcpConfig(http, AgentKind.AGY)["serverUrl"])
        assertEquals(JsonObject(mapOf("X-Test" to JsonPrimitive("abc"))), nativeMcpConfig(http, AgentKind.CODEX)["http_headers"])
        assertEquals(JsonPrimitive("remote"), nativeMcpConfig(http, AgentKind.OPENCODE)["type"])
        assertEquals(JsonPrimitive("http"), nativeMcpConfig(http, AgentKind.CLAUDE)["type"])
        val local = SharedMcpDefinition("demo", command = listOf("node", "server.js"))
        assertEquals(JsonArray(listOf(JsonPrimitive("node"), JsonPrimitive("server.js"))), nativeMcpConfig(local, AgentKind.OPENCODE)["command"])
        assertEquals(JsonPrimitive("node"), nativeMcpConfig(local, AgentKind.CODEX)["command"])
    }

    @Test fun changedNativeConfigCannotBeRemovedAsManaged() {
        val def = SharedMcpDefinition("demo", url = "https://example.com/mcp", headers = mapOf("X-Test" to "abc"))
        val expected = nativeMcpConfig(def, AgentKind.CODEX)
        assertTrue(matchesMcpConfig(expected, expected))
        assertFalse(matchesMcpConfig(expected, JsonObject(expected + ("url" to JsonPrimitive("https://example.com/other")))))
        assertFalse(matchesMcpConfig(expected, JsonObject(expected + ("http_headers" to JsonObject(emptyMap())))))
    }

    @Test fun omittedEmptyNativeFieldsAreAccepted() {
        val def = SharedMcpDefinition("demo", command = listOf("server"))
        val expected = nativeMcpConfig(def, AgentKind.CODEX)
        assertTrue(matchesMcpConfig(expected, JsonObject(mapOf("command" to JsonPrimitive("server")))))
        assertFalse(matchesMcpConfig(expected, JsonObject(mapOf("command" to JsonPrimitive("other")))))
    }

    @Test fun appManagedBuiltinMcpsAreIdentifiedForUiFiltering() {
        assertTrue(SharedMcpDefinition("web_preview_mcp", url = "http://127.0.0.1:8769/web-preview", id = WEB_PREVIEW_BUILTIN_ID).isAppManagedBuiltin)
        assertTrue(SharedMcpDefinition("agclio-novel-memory", url = "http://127.0.0.1:12121/api/mcp/novel-memory", id = NOVEL_BUILTIN_ID).isAppManagedBuiltin)
        assertTrue(SharedMcpDefinition("agclio-video", url = "http://127.0.0.1:12121/api/mcp/video", id = VIDEO_BUILTIN_ID).isAppManagedBuiltin)
        assertTrue(SharedMcpDefinition("agclio-memory", url = "http://127.0.0.1:12121/api/mcp/memory", id = MEMORY_BUILTIN_ID).isAppManagedBuiltin)
        assertFalse(SharedMcpDefinition("github", url = "https://api.githubcopilot.com/mcp/").isAppManagedBuiltin)
    }

    @Test fun anExternalOrLegacySameNameIsNotAppOwned() {
        for ((name, path, id) in listOf(
            Triple("web_preview_mcp", "/web-preview", WEB_PREVIEW_BUILTIN_ID),
            Triple("agclio-video", "/api/mcp/video", VIDEO_BUILTIN_ID),
            Triple("agclio-novel-memory", "/api/mcp/novel-memory", NOVEL_BUILTIN_ID),
            Triple("agclio-memory", "/api/mcp/memory", MEMORY_BUILTIN_ID),
        )) {
            val local = "http://127.0.0.1:8769" + path
            assertTrue(isAppManagedBuiltinMcp(name, local, id, emptyMap()))
            assertTrue(SharedMcpDefinition(name, url = local, id = "abcdefabcdefabcdefabcdefabcdefab").isAppManagedBuiltin)
            assertTrue(isAppManagedBuiltinMcp(name, "http://localhost:8769" + path, id = "", headers = emptyMap()))
            assertTrue(isAppManagedBuiltinMcp(name, local + "?scope=1", id, emptyMap()))
            assertFalse(isAppManagedBuiltinMcp(name, "https://example.invalid" + path, id, emptyMap()))
            assertFalse(SharedMcpDefinition(name, url = "https://example.invalid" + path).isAppManagedBuiltin)
            assertFalse(SharedMcpDefinition(name, command = listOf("custom")).isAppManagedBuiltin)
            // Native inventory has no catalog id. Exact known name and endpoint
            // identify the app transport; a remote or differently routed server remains visible.
            assertTrue(isAppManagedBuiltinMcp(name, local, id = "", headers = emptyMap()))
            assertFalse(isAppManagedBuiltinMcp(name, "http://127.0.0.1:8769/other", id = "", headers = emptyMap()))
        }
        for (name in listOf("android", "android_automation_mcp")) {
            assertFalse(SharedMcpDefinition(name, url = "https://example.invalid/android").isAppManagedBuiltin)
            assertFalse(SharedMcpDefinition(name, command = listOf("android-mcp")).isAppManagedBuiltin)
            assertFalse(SharedMcpDefinition(name, url = "http://127.0.0.1:8769/android").isAppManagedBuiltin)
            assertTrue(SharedMcpDefinition(name, url = "http://127.0.0.1:8769/android",
                headers = mapOf("X-Device-Id" to "device-id")).isAppManagedBuiltin)
        }
    }
}
