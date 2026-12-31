package com.agclio.ui.team

import com.agclio.data.agent.team.DotGroupExecutionUpdate
import com.agclio.data.session.ToolRecord
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DotExecutionRoomProjectionTest {
    @Test fun unrelatedRoomUpdatesNeverChangeFocusedExecutionProjection() = runBlocking {
        val member = GroupMemberConfig("member", AgentKind.CODEX, "model", "model", "@member")
        fun publication(room: String, id: String) = GroupExecutionPublication(room, member,
            DotGroupExecutionUpdate(listOf(ToolRecord(id = id, kind = "bash", name = "test", status = "RUNNING")), emptyList()))
        val active = publication("a", "first")
        val updated = publication("a", "second")
        val other = publication("b", "other")
        val rows = flowOf(mapOf("a1" to active), mapOf("a1" to active, "b1" to other),
            mapOf("a1" to active, "b1" to publication("b", "changed")),
            mapOf("a1" to updated, "b1" to other), mapOf("b1" to other))
            .forDotExecutionRoom("a").toList()
        assertEquals(listOf(mapOf("a1" to active), mapOf("a1" to updated), emptyMap()), rows)
    }
    @Test fun headerEmitsOnlyChangedSummariesAndNeverUsesOtherRoom() = runBlocking {
        val member = GroupMemberConfig("member", AgentKind.CODEX, "model", "model", "@member")
        fun publication(room: String, name: String, output: String) = GroupExecutionPublication(room, member,
            DotGroupExecutionUpdate(listOf(ToolRecord(id = "tool", kind = "tool", name = name, status = "RUNNING", output = output)), emptyList()))
        val first = publication("a", "read", "")
        val stream = flowOf(
            mapOf("a" to first),
            mapOf("a" to first, "b" to publication("b", "other", "")),
            mapOf("a" to publication("a", "read", "chunk one"), "b" to publication("b", "other", "busy")),
            mapOf("a" to publication("a", "read", "chunk one and two")),
            mapOf("a" to publication("a", "write", "")),
            mapOf("b" to publication("b", "other", "different")),
        )
        val results = stream.forDotExecutionHeader("a") { scoped ->
            scoped.values.firstOrNull()?.state?.tools?.firstOrNull()?.let {
                DotActiveExecutionSummary(it.name, null, false)
            }
        }.toList()
        assertEquals(listOf(
            DotActiveExecutionSummary("read", null, false), DotActiveExecutionSummary("write", null, false), null,
        ), results)
    }

}
