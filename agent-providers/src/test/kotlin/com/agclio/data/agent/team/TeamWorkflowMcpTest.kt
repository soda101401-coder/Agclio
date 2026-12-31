package com.agclio.data.agent.team

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class TeamWorkflowMcpTest {
    @Test
    fun nativeCodexRequiresOnlyTheExplicitWorkflowServer() {
        for (name in listOf("agclio-video", "agclio-novel-memory")) {
            val (key, config) = requiredCodexWorkflow(name to buildJsonObject {
                put("url", "http://127.0.0.1:23145/mcp")
            })
            assertEquals("mcp_servers.$name", key)
            assertEquals(JsonPrimitive(true), config["enabled"])
            assertEquals(JsonPrimitive(true), config["required"])
            assertEquals(JsonPrimitive("http://127.0.0.1:23145/mcp"), config["url"])
        }
    }

    @Test
    fun resolvesNovelLockedRoleFromTeamProfileId() {
        assertEquals("novel-memory-keeper", resolveNovelLockedRole("  Novel-Memory-Keeper "))
        assertEquals("novel-upstream-lead", resolveNovelLockedRole("novel-upstream-lead"))
        assertEquals(null, resolveNovelLockedRole("   "))
        assertEquals(null, resolveNovelLockedRole(null))
    }
}
