package com.agclio.ui.team

import com.agclio.data.agent.team.DotNativeAssistantMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DotNativeMessagePublicationTest {
    @Test fun preservesNativeItemsAroundUserInterjectionAndUsesActualFinalIdentity() {
        val rows = linkedMapOf<String, TeamDotThreadItem>()
        var clock = 1L
        val pending = TeamDotThreadItem.DotBubble("pending", "", 0)
        fun publisher(room: String, member: String) = DotNativeMessagePublication(room, member, pending,
            { bubble, _ -> rows[bubble.id] = bubble }, { rows.remove(it) }, { clock++ })
        val pub = publisher("room", "member")
        fun item(id: String, text: String, streaming: Boolean = false, final: Boolean = false) =
            DotNativeAssistantMessage("session", "turn", id, text, streaming, final, "profile", "codex")
        pub.observe(item("a", "working", true), "working")
        val aKey = rows.keys.single()
        rows["user"] = TeamDotThreadItem.UserBubble("user", "what is happening?", 2)
        pub.observe(item("a", "working"), "working")
        pub.observe(item("b", "working"), "working")
        pub.observe(item("b", "working"), "working") // reconnect/repeated snapshot.
        pub.observe(item("c", "done", true), "done")
        pub.observe(item("c", "done", final = true), "done")
        val actualFinal = pub.finalize(pending.copy(text = "done", groupStatus = GroupBubbleStatus.COMPLETED))
        rows[actualFinal.id] = actualFinal
        assertEquals(listOf("working", "what is happening?", "working", "done"), rows.values.map {
            when (it) { is TeamDotThreadItem.DotBubble -> it.text; is TeamDotThreadItem.UserBubble -> it.text; else -> "" }
        })
        assertEquals(aKey, rows.keys.first())
        assertNotEquals(pending.id, actualFinal.id)
        assertEquals(actualFinal.id, rows.keys.last())
        publisher("other-room", "member").observe(item("a", "working"), "working")
        publisher("room", "other-member").observe(item("a", "working"), "working")
        assertEquals(6, rows.size)
    }
}
