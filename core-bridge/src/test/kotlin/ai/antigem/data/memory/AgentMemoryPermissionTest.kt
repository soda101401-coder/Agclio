package ai.antigem.data.memory

import ai.antigem.data.memory.AgentMemory.Permission
import ai.antigem.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentMemoryPermissionTest {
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
            assertEquals(permission == Permission.READ_WRITE, AgentMemory.canWrite(agent))
            assertEquals(permission == Permission.READ_WRITE, agent in AgentMemory.writeAgents.value)
            assertEquals(previousReaders - agent, AgentMemory.agents.value - agent)
            assertEquals(previousWriters - agent, AgentMemory.writeAgents.value - agent)
        }

        try {
            AgentMemory.setAgentPermission(agent, Permission.READ_WRITE)
            assertPermission(Permission.READ_WRITE)
            AgentMemory.setAgentPermission(agent, Permission.OFF)
            assertPermission(Permission.OFF)
            repeat(2) {
                AgentMemory.setAgentPermission(agent, Permission.READ_ONLY)
                assertPermission(Permission.READ_ONLY)
            }
        } finally {
            AgentMemory.setAgentPermission(agent, previous)
        }
    }
}
