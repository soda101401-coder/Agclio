package com.agclio.ui.team

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamDotReactionTest {
    @Test fun localActorReplacesAndRemovesOnlyTheirReaction() {
        val other = TeamDotReaction("🔥", count = 2, mine = false)
        val first = toggleTeamDotReaction(listOf(other), "👍")
        assertEquals(listOf(other, TeamDotReaction("👍")), first)
        val replacement = toggleTeamDotReaction(first, "🔥")
        assertEquals(listOf(other.copy(count = 3, mine = true)), replacement)
        assertEquals(listOf(other), toggleTeamDotReaction(replacement, "🔥"))
        assertEquals(first, toggleTeamDotReaction(first, " "))
    }

    @Test fun reactionCodecRoundTripsBothMessageTypesAndInvalidRowsDoNotInventActor() {
        val mine = listOf(TeamDotReaction("❤️‍🔥"), TeamDotReaction("👍", 2, false))
        val user = TeamDotThreadItem.UserBubble(id = "user", text = "hi", timestampMs = 1, reactions = mine)
        val dot = TeamDotThreadItem.DotBubble(id = "dot", text = "reply", timestampMs = 2, reactions = mine)
        val decoded = parseMessagesArray(JSONArray(listOf(encodeDotHistoryItem(user), encodeDotHistoryItem(dot))))
        assertEquals(mine, decoded[0].messageReactions())
        assertEquals(mine, decoded[1].messageReactions())
        assertEquals(listOf(TeamDotReaction("👍", 2, false)),
            decodeDotReactions(JSONArray("""[{"emoji":"👍","count":2},{"emoji":"👍","count":2},{"emoji":"","count":1}]""")))
        assertFalse(dot.copy(groupStatus = GroupBubbleStatus.STREAMING).canReact())
        assertFalse(dot.copy(failed = true).canReact())
    }

    @Test fun reactionsNeverEnterSoloGroupOrPeerModelPayloads() {
        val marker = "🌱"
        val localReaction = listOf(TeamDotReaction(marker))
        val user = TeamDotThreadItem.UserBubble("user", "hello", 1, reactions = localReaction)
        val peer = TeamDotThreadItem.DotBubble("peer", "reply", 2, groupMemberId = "member", reactions = localReaction)
        for (group in listOf(false, true)) {
            val wire = RustTeamDotContext.toWire(listOf(user, peer), group = group)
            assertEquals(2, wire.length())
            assertFalse(wire.toString().contains("reactions"))
            assertFalse(wire.toString().contains(marker))
            assertEquals("hello", wire.getJSONObject(0).getString("text"))
            assertEquals("reply", wire.getJSONObject(1).getString("text"))
        }
        for (item in listOf(user, peer)) {
            assertTrue(encodeDotHistoryItem(item).has("reactions"))
            assertFalse(encodeDotDispatchItem(item).has("reactions"))
        }
    }

    @Test fun fieldOnlyJournalUpdatePreservesUnknownDataAndCannotResurrectDeletedMessage() {
        val row = JSONObject("""{"id":"same","type":"dot","text":"old","unknown":{"keep":true}}""")
        val sameIdOtherRoom = JSONArray(listOf(JSONObject(row.toString())))
        val room = JSONArray(listOf(row))
        val change = DotHistoryIntent.SetReactions("same", listOf(TeamDotReaction("👍"))).json()
        val reacted = projectDotHistoryChange(room, change) as JSONArray
        assertTrue(reacted.getJSONObject(0).getJSONObject("unknown").getBoolean("keep"))
        assertEquals("old", reacted.getJSONObject(0).getString("text"))
        assertFalse(sameIdOtherRoom.getJSONObject(0).has("reactions"))
        assertFalse(row.has("reactions"))
        val cleared = projectDotHistoryChange(reacted, DotHistoryIntent.SetReactions("same", emptyList()).json()) as JSONArray
        val replay = projectDotHistoryChange(cleared, JSONObject("""{"kind":"upsert","item":{"id":"same","type":"dot","text":"final","reactions":[{"emoji":"👍","count":1,"mine":true}]}}""")) as JSONArray
        assertEquals(0, replay.getJSONObject(0).getJSONArray("reactions").length())
        val deleted = projectDotHistoryChange(replay, DotHistoryIntent.Remove("same").json()) as JSONArray
        assertEquals(0, (projectDotHistoryChange(deleted, change) as JSONArray).length())
    }

    @Test fun agentReactionTagExtractsEmojiAndCleansVisibleReply() {
        assertEquals("\uD83E\uDEE1", extractDotAgentReactionEmoji("[REACT:\uD83E\uDEE1] 收到，马上看"))
        assertEquals("收到，马上看", cleanDotReplyText("[REACT:\uD83E\uDEE1] 收到，马上看"))
        assertEquals("正在想", cleanDotReplyText("正在想 [REACT:\uD83D", streaming = true))
        assertNull(extractDotAgentReactionEmoji("[REACT:ok] plain ascii rejected"))

        val withUser = listOf(TeamDotReaction("\uD83D\uDC4D", count = 1, mine = true))
        val afterSame = addExternalTeamDotReaction(withUser, "\uD83D\uDC4D")
        assertEquals(listOf(TeamDotReaction("\uD83D\uDC4D", count = 2, mine = true)), afterSame)
        val afterOther = addExternalTeamDotReaction(withUser, "\uD83D\uDD25")
        assertEquals(
            listOf(
                TeamDotReaction("\uD83D\uDC4D", count = 1, mine = true),
                TeamDotReaction("\uD83D\uDD25", count = 1, mine = false),
            ),
            afterOther,
        )
    }
}
