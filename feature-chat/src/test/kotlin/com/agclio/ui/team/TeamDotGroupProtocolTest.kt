package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamDotGroupProtocolTest {
    @Test
    fun presetAlreadyNamedButWithoutMembersMustStillInitialize() {
        for (preset in listOf(TeamDotGroupPreset.VIDEO_TEAM, TeamDotGroupPreset.NOVEL_TEAM)) {
            assertFalse(isGroupPresetInitialized(preset, preset, 0))
            assertFalse(isGroupPresetInitialized(preset, preset, 1))
            assertTrue(isGroupPresetInitialized(preset, preset, TeamDotPreferences.MIN_GROUP_MEMBERS))
        }
        assertTrue(isGroupPresetInitialized(TeamDotGroupPreset.GENERAL, TeamDotGroupPreset.GENERAL, 0))
        assertFalse(isGroupPresetInitialized(TeamDotGroupPreset.VIDEO_TEAM, TeamDotGroupPreset.NOVEL_TEAM, 2))
    }

    @Test
    fun oldAutomaticallyNamedVideoFallbackKeepsIdentityButShowsActualModel() {
        val old = GroupMemberConfig("member", com.agclio.domain.model.AgentKind.CODEX, "codex-model",
            "Gemini 外援", "Gemini", roleTitle = "多模态看片 · 只读外援", mentionOnly = true, avatarEmoji = "G")
        val projected = projectLegacyVideoReviewMember(TeamDotGroupPreset.VIDEO_TEAM.id, old)
        assertEquals("codex-model 外援", projected.displayName)
        assertEquals(old.memberId, projected.memberId)
        assertEquals(old.mentionHandle, projected.mentionHandle)
        assertEquals(old, projectLegacyVideoReviewMember(TeamDotGroupPreset.GENERAL.id, old))
        val customized = old.copy(displayName = "自定义外援")
        assertEquals(customized, projectLegacyVideoReviewMember(TeamDotGroupPreset.VIDEO_TEAM.id, customized))
    }

    @Test
    fun videoPresetFallbackDisplaysTheActualSelectedModelAndNeutralRole() {
        val codex = TeamDotModelOption(com.agclio.domain.model.AgentKind.CODEX, "codex-model", "Codex")
        val other = TeamDotModelOption(com.agclio.domain.model.AgentKind.OPENCODE, "other-model", "Other model")
        val helper = buildVideoTeamPresetMembers(listOf(codex, other)).last()
        assertEquals("other-model", helper.modelId)
        assertEquals("Other model 外援", helper.displayName)
        assertEquals("外援", helper.mentionHandle)
        assertTrue(helper.mentionOnly)
        assertFalse(videoTeamRuntimeContractBlock().contains("@Gemini"))
        val gemini = TeamDotModelOption(com.agclio.domain.model.AgentKind.AGY, "gemini-model", "Gemini model")
        assertEquals("Gemini model 外援", buildVideoTeamPresetMembers(listOf(codex, gemini)).last().displayName)
    }

    @Test
    fun workGroupDoesNotInheritPureChatPersona() {
        val member = GroupMemberConfig("member", com.agclio.domain.model.AgentKind.CODEX, "model", "Sol", "sol")
        val config = TeamDotConfig()
        val chat = buildDotGroupSystemHeader(config, member, "", GroupRoutingPolicy.ROUND_ROBIN, false)
        val work = buildDotGroupSystemHeader(config.copy(dotWorkProfile = DotWorkProfile.WORK), member, "", GroupRoutingPolicy.ROUND_ROBIN, false)
        assertTrue(chat.contains("isolated from workspace/coding sessions"))
        assertFalse(work.contains("isolated from workspace/coding sessions"))
        assertFalse(work.contains("personal IM companion"))
        assertFalse(work.contains("never mention tools"))
        assertTrue(work.contains("WORK"))
        assertTrue(work.contains("native tools"))
    }

    @Test
    fun streamingKeepsQuoteAndStopMarkersOutOfTheBubble() {
        for (marker in listOf("[reply:#m1]", "[reply:m1]", "[PASS]", "[DONE]", "[SKIP]", "[STOP]")) {
            for (end in 1..marker.length) {
                assertEquals("", TeamDotGroupProtocol.sanitizeStreamingText(marker.take(end)))
            }
        }
        assertEquals("Reply", TeamDotGroupProtocol.sanitizeStreamingText("[reply:#m1] Reply [PASS]"))
    }

    @Test
    fun deliveredMemberCanRemainSilentOrWriteNaturallyInAnyRoutingMode() {
        val empty = TeamDotGroupProtocol.parseFinalReply("", true, emptyMap(), suppressFiller = false)
        assertTrue(empty.silent)
        val pass = TeamDotGroupProtocol.parseFinalReply("[PASS]", true, emptyMap(), suppressFiller = false)
        assertTrue(pass.silent)
        val natural = TeamDotGroupProtocol.parseFinalReply("同意，没补充", true, emptyMap(), suppressFiller = false)
        assertFalse(natural.silent)
        assertEquals("同意，没补充", natural.visibleText)
    }

    @Test
    fun workHandoffRequiresOneTerminalControlAndPublicScope() {
        val marker = "[handoff:@审阅]"
        val scope = "我不能导出；请审阅接手导出。"
        for (end in 1..marker.length) {
            assertEquals(scope, TeamDotGroupProtocol.sanitizeStreamingText("$scope ${marker.take(end)}", workHandoff = true))
        }
        val valid = TeamDotGroupProtocol.parseFinalReply("$scope $marker", true, emptyMap(), workHandoff = true)
        assertEquals(scope, valid.visibleText)
        assertEquals("审阅", valid.handoffTo)
        assertNull(TeamDotGroupProtocol.parseFinalReply(marker, true, emptyMap(), workHandoff = true).handoffTo)
        assertNull(TeamDotGroupProtocol.parseFinalReply("$scope $marker $marker", true, emptyMap(), workHandoff = true).handoffTo)
        assertNull(TeamDotGroupProtocol.parseFinalReply("$scope $marker additional text", true, emptyMap(), workHandoff = true).handoffTo)
        val opinion = TeamDotGroupProtocol.parseFinalReply("@审阅 我有不同的证据", true, emptyMap(), workHandoff = true)
        assertEquals("@审阅 我有不同的证据", opinion.visibleText)
        assertNull(opinion.handoffTo)
        assertNull(TeamDotGroupProtocol.parseFinalReply("$scope $marker", true, emptyMap()).handoffTo)
    }

    @Test
    fun finalReplyResolvesRealQuotesAndCanChooseSilence() {
        val quoted = TeamDotReplyRef("message", "Soda", "Earlier")
        val refs = mapOf("m1" to quoted)
        val reply = TeamDotGroupProtocol.parseFinalReply("[reply:#m1] Reply [DONE]", true, refs)
        assertEquals("Reply", reply.visibleText)
        assertEquals(quoted, reply.replyTo)
        assertTrue(reply.stopRelay)
        assertFalse(reply.silent)

        val pass = TeamDotGroupProtocol.parseFinalReply("[PASS]", true, refs)
        assertTrue(pass.silent)
        assertEquals("", pass.visibleText)
        assertFalse(pass.stopRelay)
        val stop = TeamDotGroupProtocol.parseFinalReply("[STOP]", true, refs)
        assertTrue(stop.silent)
        assertTrue(stop.stopRelay)
        val last = TeamDotGroupProtocol.parseFinalReply("Final point [STOP]", true, refs)
        assertEquals("Final point", last.visibleText)
        assertTrue(last.stopRelay)
        assertNull(TeamDotGroupProtocol.parseFinalReply("[reply:#unknown] Reply", true, refs).replyTo)
    }
}
