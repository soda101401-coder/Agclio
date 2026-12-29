package com.agclio.ui.settings

import com.agclio.data.agent.extensions.SharedMcpReadOwner
import com.agclio.data.session.ScopedReadProjection
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExtensionRouteReadTest {
    private val target = AgentSkillsClient.Target("linux:a", null, "profile-a")
    private val owner = SkillsSettingsRead.Owner(AgentKind.CODEX, target, "scope-a", "profile-a")
    private val route = ExtensionRouteRead.Skills(owner)
    private val mcp = ExtensionRouteRead.Mcp(SharedMcpReadOwner("scope-a", "linux:a", "profile-a", setOf(AgentKind.CODEX), null, null))

    @Test fun cachedIndependentEntryReadsActualInventoryAgain() = runBlocking {
        val projection = ScopedReadProjection<ExtensionRouteRead, List<String>>()
        projection.refresh(route) { Result.success(listOf("old")) }
        assertEquals(listOf("old"), projection.states.value[route]?.snapshot)
        if (needsExtensionEntryRead(route, null)) projection.refresh(route) { Result.success(listOf("old", "agent-installed")) }
        assertEquals(listOf("old", "agent-installed"), projection.states.value[route]?.snapshot)
    }

    @Test fun onlyExactPrefetchOwnerSuppressesDuplicateEntryRead() {
        assertFalse(needsExtensionEntryRead(route, route))
        assertFalse(needsExtensionEntryRead(mcp, mcp))
        assertTrue(needsExtensionEntryRead(route, mcp))
        assertTrue(needsExtensionEntryRead(route.copy(owner = owner.copy(agent = AgentKind.CLAUDE)), route))
        assertTrue(needsExtensionEntryRead(route.copy(owner = owner.copy(target = target.copy(profile = "profile-b"), profile = "profile-b")), route))
        assertTrue(needsExtensionEntryRead(mcp.copy(owner = mcp.owner.copy(workspace = "/other")), mcp))
    }

    @Test fun mutationRevisionAlwaysReReadsTheExactOwner() {
        assertTrue(needsExtensionEntryRead(route, route, changed = true))
        assertTrue(needsExtensionEntryRead(mcp, mcp, changed = true))
        assertTrue(needsExtensionEntryRead(mcp, null))
    }
}
