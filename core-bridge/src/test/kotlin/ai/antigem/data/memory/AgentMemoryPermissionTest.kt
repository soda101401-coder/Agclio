package ai.antigem.data.memory

import ai.antigem.data.memory.AgentMemory.Permission
import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMemoryPermissionTest {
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
            assertTrue(AgentMemory.writePrompt(agent).orEmpty().contains("```agclio-memory"))
            assertTrue(AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = true))
            assertEquals(false, AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = false))
            assertEquals(false, AgentMemory.isMcpReadOnly(agent))
            AgentMemory.setEnabled(false)
            assertNull(AgentMemory.writePrompt(agent))
            assertEquals(false, AgentMemory.canWrite(agent))
            assertEquals(false, AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = true))
            assertTrue(AgentMemory.isMcpReadOnly(agent))
            AgentMemory.setEnabled(true)
            AgentMemory.setAgentPermission(agent, Permission.OFF)
            assertPermission(Permission.OFF)
            assertNull(AgentMemory.writePrompt(agent))
            repeat(2) {
                AgentMemory.setAgentPermission(agent, Permission.READ_ONLY)
                assertPermission(Permission.READ_ONLY)
                assertNull(AgentMemory.writePrompt(agent))
                assertTrue(AgentMemory.shouldAutoAttachMcp(agent, autoInjectEnabled = true))
                assertTrue(AgentMemory.isMcpReadOnly(agent))
            }
        } finally {
            AgentMemory.setAgentPermission(agent, previous)
            AgentMemory.setEnabled(previousEnabled)
        }
    }
}
