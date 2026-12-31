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
}
