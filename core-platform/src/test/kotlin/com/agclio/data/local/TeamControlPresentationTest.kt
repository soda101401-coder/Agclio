package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class TeamControlPresentationTest {
    private fun node(
        id: String,
        parent: String? = null,
        root: String = id,
        depth: Int = if (parent == null) 0 else 1,
        status: TeamControlNodeStatus = TeamControlNodeStatus.RUNNING,
        profile: String = "work",
        runtime: String = "android-debian",
        epoch: String = "binding-1",
    ) = TeamControlNode(
        sessionId = id, parentSessionId = parent, rootSessionId = root, depth = depth,
        profileId = "codex", agentKind = "CODEX", modelId = "model", title = id, status = status,
        turnCount = 0, readOnly = false, worktreePath = null, bindingEpoch = epoch, lastSummary = "",
        capabilities = TeamControlCapabilities(), checkpoints = emptyList(), lastTriggeredBy = null,
        lastHeartbeatMs = 0, createdAtMs = 0, updatedAtMs = 0,
        nativeOwner = TeamControlNativeOwner(profile, "codex", id, runtime, "one"),
    )

    @Test fun onlyTheExactRustGraphIsVisible() {
        val rows = listOf(
            node("root", status = TeamControlNodeStatus.IDLE),
            node("prepared", "root", "root", status = TeamControlNodeStatus.PENDING),
            node("real", "root", "root"),
            node("grandchild", "real", "root", depth = 2),
            node("other-profile", "root", "root", profile = "personal"),
            node("other-runtime", "root", "root", runtime = "android-other"),
            node("other-binding", "root", "root", epoch = "binding-2"),
            node("missing-parent", "abandoned", "root"),
            node("unadmitted-root"),
            node("other-root", profile = "personal"),
        )
        val snapshot = TeamControlSnapshot(nodes = rows, rootReceiptScopes = mapOf("root" to "scope", "other-root" to "scope-2"))
        val projected = snapshot.forTeamProfile("work")
        assertEquals(listOf("root", "prepared", "real", "grandchild"), projected.nodes.map { it.sessionId })
        assertEquals(TeamControlNodeStatus.PENDING, projected.nodes[1].status)
        assertEquals(mapOf("root" to "scope"), projected.rootReceiptScopes)
    }

    @Test fun aLateActiveChildCannotResurrectAnInterruptedTree() {
        val rows = listOf(
            node("root", status = TeamControlNodeStatus.INTERRUPTED),
            node("stale-running", "root", "root"),
            node("actual-completion", "root", "root", status = TeamControlNodeStatus.COMPLETED),
        )
        val projected = TeamControlSnapshot(nodes = rows, rootReceiptScopes = mapOf("root" to "scope")).forTeamProfile("work")
        assertEquals(listOf("root", "actual-completion"), projected.nodes.map { it.sessionId })
    }

    @Test fun aFreshNativeGraphCoversOnlySameEpochEventsWithoutMovingTheEventCursor() {
        val graph = TeamControlSnapshot(epoch = "a", seq = 10)
        val health = TeamControlHealthState(ready = true, epoch = "a", seq = 10)
        assertTrue(graph.coversTeamEvent("a", 9))
        assertTrue(graph.coversTeamEvent("a", 10))
        assertFalse(graph.coversTeamEvent("a", 11))
        assertFalse(graph.coversTeamEvent("b", 1))
        assertTrue(health.coversTeamEvent("a", 10))
        assertFalse(health.copy(busy = true).coversTeamEvent("a", 10))
        assertFalse(health.coversTeamEvent("b", 1))
    }

    @Test fun disconnectOrReplacementDoesNotPublishAnOldHostGraph() {
        val snapshot = TeamControlSnapshot(nodes = listOf(node("root")))
        val old = RustLocalBridge.Session("http://127.0.0.1:1", "test", null)
        val replacement = RustLocalBridge.Session("http://127.0.0.1:1", "test", null)
        val projection = OwnedTeamControlSnapshot(old, snapshot)
        assertNull(projection.forHost(null))
        assertNull(projection.forHost(replacement))
        assertNull(projection.forHost(old)) // matching object alone is not enough: this host has no live process
    }
}
