package com.agclio.data.memory

import com.agclio.data.memory.AgentMemory.Permission
import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMemoryPermissionTest {
    @Test fun retiredCloudSelectionCannotRunExtractionAndRetainsExplicitMemoryAccess() {
        val previousMode = AgentMemory.extractMode.value
        val previousEnabled = AgentMemory.enabled.value
        val agent = AgentKind.AGY
        val previousAccess = when {
            agent !in AgentMemory.agents.value -> Permission.OFF
            agent in AgentMemory.writeAgents.value -> Permission.READ_WRITE
            else -> Permission.READ_ONLY
        }
        try {
            AgentMemory.setEnabled(true)
            AgentMemory.setAgentPermission(agent, Permission.READ_WRITE)
            AgentMemory.setExtractMode("cloud")
            assertEquals("off", AgentMemory.extractMode.value)
            assertTrue(AgentMemory.canRecall(agent))
            assertTrue(AgentMemory.canWrite(agent))
            assertTrue(AgentMemory.writePrompt(agent).orEmpty().contains("```agclio-memory"))
            // Off mode must fail before touching transport even after refresh/reconnect.
            kotlinx.coroutines.runBlocking {
                MemoryAutoExtractor.refreshRustStatus()
                assertTrue(MemoryAutoExtractor.testConnection().isFailure)
            }
            AgentMemory.setExtractMode("opencode")
            assertEquals("opencode", AgentMemory.extractMode.value)
            val explicit = MemoryAutoExtractor.rustTurnIntent("app:linux:debian", "default", agent, null)
            assertEquals("true", explicit?.get("explicitWrite").toString())
        } finally {
            AgentMemory.setExtractMode(previousMode)
            AgentMemory.setAgentPermission(agent, previousAccess)
            AgentMemory.setEnabled(previousEnabled)
        }
    }

    @Test fun recallReceiptOnlySuppressesIdenticalContextInTheSameStorage() {
        val chatId = "recall-test"
        try {
            assertEquals("note", AgentMemory.recallText(chatId, "storage-a", "note"))
            AgentMemory.markRecall(chatId, "storage-a", "note")
            assertNull(AgentMemory.recallText(chatId, "storage-a", "note"))
            assertEquals("new note", AgentMemory.recallText(chatId, "storage-a", "new note"))
            assertEquals("note", AgentMemory.recallText(chatId, "storage-b", "note"))
            assertEquals("note", AgentMemory.recallText("another-chat", "storage-a", "note"))
            AgentMemory.markRecall(chatId, "storage-a", null)
            assertNull(AgentMemory.recallText(chatId, "storage-a", "note"))
            assertEquals("note", AgentMemory.recallText(chatId, "storage-a", "note", force = true))
            AgentMemory.resendAfterCompaction(chatId)
            assertEquals("note", AgentMemory.recallText(chatId, "storage-a", "note"))
        } finally {
            AgentMemory.resendAfterCompaction(chatId)
        }
    }

    @Test fun selectsRequestedPermissionDirectlyWithoutChangingOtherAgents() {
        val agent = AgentKind.AGY
        val previousReaders = AgentMemory.agents.value
        val previousWriters = AgentMemory.writeAgents.value
        val previous = when {
            agent !in previousReaders -> Permission.OFF
            agent in previousWriters -> Permission.READ_WRITE
            else -> Permission.READ_ONLY
        }

        fun assertPermission(permission: Permission) {
            assertEquals(permission != Permission.OFF, agent in AgentMemory.agents.value)
            assertEquals(permission != Permission.OFF, AgentMemory.canRecall(agent))
            assertEquals(permission == Permission.READ_WRITE, AgentMemory.canWrite(agent))
            assertEquals(permission == Permission.READ_WRITE, agent in AgentMemory.writeAgents.value)
            assertEquals(previousReaders - agent, AgentMemory.agents.value - agent)
            assertEquals(previousWriters - agent, AgentMemory.writeAgents.value - agent)
        }

        val previousEnabled = AgentMemory.enabled.value
        try {
            AgentMemory.setEnabled(true)
            AgentMemory.setAgentPermission(agent, Permission.READ_WRITE)
            assertPermission(Permission.READ_WRITE)
            val explicitWithoutExtractor = MemoryAutoExtractor.rustTurnIntent("app:linux:debian", "default", agent, null)
            assertEquals("true", explicitWithoutExtractor?.get("explicitWrite").toString())
            assertEquals("[]", explicitWithoutExtractor?.get("models").toString())
            assertTrue(AgentMemory.writePrompt(agent).orEmpty().contains("```agclio-memory"))
            assertTrue(AgentMemory.writePrompt(agent, allowProjectScope = false).orEmpty().contains("Only use scope: global"))
            assertTrue(AgentMemory.writePrompt(agent).orEmpty().contains("scope: project"))
            assertTrue(!AgentMemory.writePrompt(agent, allowProjectScope = false).orEmpty().contains("scope: project"))
            assertTrue(AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = true))
            assertEquals(false, AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = false))
            assertEquals(false, AgentMemory.isMcpReadOnly(agent))
            AgentMemory.setEnabled(false)
            assertNull(MemoryAutoExtractor.rustTurnIntent("app:linux:debian", "default", agent, null))
            assertNull(AgentMemory.writePrompt(agent))
            assertNull(AgentMemory.writePrompt(agent, allowProjectScope = false))
            assertEquals(false, AgentMemory.canWrite(agent))
            assertEquals(false, AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = true))
            assertTrue(AgentMemory.isMcpReadOnly(agent))
            AgentMemory.setEnabled(true)
            AgentMemory.setAgentPermission(agent, Permission.OFF)
            assertPermission(Permission.OFF)
            assertNull(AgentMemory.writePrompt(agent))
            assertNull(AgentMemory.writePrompt(agent, allowProjectScope = false))
            repeat(2) {
                AgentMemory.setAgentPermission(agent, Permission.READ_ONLY)
                assertPermission(Permission.READ_ONLY)
                assertNull(MemoryAutoExtractor.rustTurnIntent("app:linux:debian", "dot", agent, null))
                assertNull(AgentMemory.writePrompt(agent))
                assertNull(AgentMemory.writePrompt(agent, allowProjectScope = false))
                assertTrue(AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = true))
                assertTrue(AgentMemory.isMcpReadOnly(agent))
            }
        } finally {
            AgentMemory.setAgentPermission(agent, previous)
            AgentMemory.setEnabled(previousEnabled)
        }
    }
}
