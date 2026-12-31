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
    @Test fun peerDeliveryUsesOnlyNewlySealedPublicIntermediateMessage() {
        val rows = linkedMapOf<String, TeamDotThreadItem.DotBubble>()
        val pending = TeamDotThreadItem.DotBubble("pending", "", 0, groupMemberId = "a")
        val pub = DotNativeMessagePublication("room", "a", pending,
            { bubble, _ -> rows[bubble.id] = bubble }, { rows.remove(it) })
        val draft = DotNativeAssistantMessage("session", "turn", "item", "hidden source text", true, false, "profile", "codex")
        assertEquals(null, pub.observe(draft, "@b visible correction"))
        val sealed = pub.observe(draft.copy(streaming = false), "@b visible correction")
        assertEquals("@b visible correction", sealed?.text)
        assertEquals(GroupBubbleStatus.COMPLETED, sealed?.groupStatus)
        assertEquals(null, pub.observe(draft.copy(streaming = false), "@b visible correction"))
        assertEquals(null, pub.observe(draft.copy(itemId = "final", streaming = false, terminalReply = true), "@b final"))
        assertEquals(null, pub.observe(draft.copy(itemId = "empty", streaming = false), ""))
    }

    @Test fun onlyWithdrawAbandonedStreamingNativeItem() {
        val rows = linkedMapOf<String, TeamDotThreadItem.DotBubble>()
        val pending = TeamDotThreadItem.DotBubble("pending", "", 0)
        val pub = DotNativeMessagePublication("room", "member", pending,
            { bubble, _ -> rows[bubble.id] = bubble }, { rows.remove(it) })
        val draft = DotNativeAssistantMessage("session", "1", "dsh-reply-1-2", "draft", true, false, "profile", "dsh")
        pub.observe(draft, "draft")
        pub.observe(draft.copy(withdrawn = true, streaming = false), "draft")
        assertEquals(emptyMap<String, TeamDotThreadItem.DotBubble>(), rows)
        val done = draft.copy(text = "done", streaming = false, terminalReply = true)
        pub.observe(done, "done")
        pub.observe(done.copy(withdrawn = true), "done")
        assertEquals("done", rows.values.single().text)
    }
    @Test fun onlyCompletedPublicNonterminalItemsPublishMessageNotifications() {
        val pending = TeamDotThreadItem.DotBubble("pending", "", 0)
        val notified = mutableListOf<TeamDotThreadItem.DotBubble>()
        val pub = DotNativeMessagePublication(
            "room", "member", pending, { _, _ -> }, {},
            onPublicMessageCompleted = { notified += it },
        )
        val item = DotNativeAssistantMessage("session", "turn", "item", "public", true, false, "profile", "codex", publicIntermediate = true)
        pub.observe(item, "public")
        pub.observe(item.copy(streaming = false), "")
        assertEquals(emptyList<TeamDotThreadItem.DotBubble>(), notified)
        pub.observe(item.copy(streaming = false), "public")
        pub.observe(item.copy(streaming = false), "public")
        assertEquals(listOf("public"), notified.map { it.text })
        // An unsettled final may be non-streaming before terminalReply is assigned.
        pub.observe(item.copy(itemId = "ambiguous", streaming = false, publicIntermediate = false), "candidate")
        // The final native item is not sent until the enclosing turn's confirmed public result.
        pub.observe(item.copy(itemId = "final", streaming = false, terminalReply = true), "done")
        pub.discardFinal()
        pub.observe(item.copy(itemId = "interrupted"), "draft")
        pub.preserveInterrupted()
        assertEquals(listOf("public"), notified.map { it.text })
    }

}
