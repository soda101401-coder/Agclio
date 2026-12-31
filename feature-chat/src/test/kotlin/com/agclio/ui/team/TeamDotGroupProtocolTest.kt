package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamDotGroupProtocolTest {
    @Test
    fun autonomousRoundReadsOnePublicSnapshotAndNewUserSupersedesOptionalRound() {
        val user = TeamDotThreadItem.UserBubble(id = "user", timestampMs = 1L, text = "What do you think?")
        val peer = TeamDotThreadItem.DotBubble(id = "peer", timestampMs = 2L, text = "Different idea",
            groupMemberId = "member", groupStatus = GroupBubbleStatus.COMPLETED)
        val timeline = mutableListOf<TeamDotThreadItem>(user, peer)
        val captured = RustTeamDotContext.autonomousRoundSnapshot(timeline, user.id, 1)!!
        timeline += peer.copy(id = "same-round", text = "Not in the earlier snapshot")
        val wire = RustTeamDotContext.toWire(captured, group = true)
        assertEquals(2, wire.length())
        assertEquals("Different idea", wire.getJSONObject(1).getString("text"))
        timeline += user.copy(id = "newer")
        assertNull(RustTeamDotContext.autonomousRoundSnapshot(timeline, user.id, 1))
        assertNull(RustTeamDotContext.autonomousRoundSnapshot(listOf(peer), user.id, 1))
        assertEquals(2, captured.size)
        assertTrue(RustTeamDotContext.autonomousRoundSnapshot(timeline, user.id, 0) != null)
    }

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
    fun pureChatHeaderDoesNotBorrowSoloDotIdentityOrForceProgressReport() {
        val member = GroupMemberConfig("member", com.agclio.domain.model.AgentKind.CODEX, "m", "Straight", "straight")
        val config = TeamDotConfig(dotWorkProfile = DotWorkProfile.PURE_CHAT)
        val initial = buildDotGroupSystemHeader(config, member, "", GroupRoutingPolicy.AUTONOMOUS, false)
        assertFalse(initial.contains("You are Dot"))
        assertFalse(initial.contains("Never duplicate work"))
        assertFalse(initial.contains("ONLY [PASS]"))
        val custom = buildDotGroupSystemHeader(config.copy(dotBuiltInTemplate = "用户要求自然直接"),
            member, "", GroupRoutingPolicy.AUTONOMOUS, false)
        assertTrue(custom.contains("用户要求自然直接"))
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
    fun workRoleDefaultsUseExplicitHandoffAndKeepUserCustomPersonas() {
        val legacyNovel = NOVEL_UPSTREAM_PERSONA
            .replace("实际执行设定与章纲校验时必须调用 novel-memory-v1（/api/mcp/novel-memory）确认阶段锚点与剧透边界；普通讨论无需调用。", "所有设定与章纲校验必须调用 novel-memory-v1（/api/mcp/novel-memory）确认阶段锚点与剧透边界。")
            .replace("作者放行后公开说明 Story Package ID 与待办范围，停止本次执行，在终态使用 [handoff:@下游主控] 控制标记（按当前群实际 handle 替换）提出交接；普通 @ 不是任务转交。", "作者放行后立即 @下游主控 交接。")
        assertEquals(NOVEL_UPSTREAM_PERSONA, effectiveGroupPresetPersona(TeamDotGroupPreset.NOVEL_TEAM.id, legacyNovel))
        assertTrue(NOVEL_UPSTREAM_PERSONA.contains("[handoff:@下游主控]"))
        val custom = "$legacyNovel 这是作者自定义的职责"
        assertEquals(custom, effectiveGroupPresetPersona(TeamDotGroupPreset.NOVEL_TEAM.id, custom))
        assertEquals(legacyNovel, effectiveGroupPresetPersona(TeamDotGroupPreset.GENERAL.id, legacyNovel))
        assertTrue(VIDEO_REVIEW_HELPER_PERSONA.contains("自行判断"))
        assertTrue(VIDEO_REVIEW_HELPER_PERSONA.contains("不要每轮都调用工具"))
        assertTrue(VIDEO_REVIEW_HELPER_PERSONA.contains("不要直接写入或修改 video_plan"))
        assertFalse(videoTeamRuntimeContractBlock().contains("stays silent unless"))
        val legacyAnnouncement = VIDEO_TEAM_DEFAULT_ANNOUNCEMENT.replace(
            "外援自主判断是否需对原声、关键帧或导出视觉做有价值的独立核查；导演也可 @外援 提出审阅问题。外援只读不改时间线。",
            "仅在需要听原声、挑画面帧或导出视觉质检时 @外援 协助，外援只读不改时间线。",
        )
        assertEquals(VIDEO_TEAM_DEFAULT_ANNOUNCEMENT, effectiveGroupPresetAnnouncement(TeamDotGroupPreset.VIDEO_TEAM.id, legacyAnnouncement))
        assertEquals("$legacyAnnouncement 自定义", effectiveGroupPresetAnnouncement(TeamDotGroupPreset.VIDEO_TEAM.id, "$legacyAnnouncement 自定义"))
    }

    @Test
    fun groupHeaderDoesNotDuplicateCurrentMemberRoleButPreservesGlobalCustomInstructions() {
        val member = GroupMemberConfig("member", com.agclio.domain.model.AgentKind.CODEX, "model", "Sol", "sol",
            roleTitle = "查证职责", persona = "每轮由Rust投射本人新角色")
        for (profile in listOf(DotWorkProfile.WORK, DotWorkProfile.PURE_CHAT)) {
            val config = TeamDotConfig(dotWorkProfile = profile, dotCustomInstructions = "用户群全局自定义")
            val header = buildDotGroupSystemHeader(config, member, "", GroupRoutingPolicy.AUTONOMOUS, false)
            assertFalse(header.contains(member.persona))
            assertFalse(header.contains(member.roleTitle))
            assertTrue(header.contains("用户群全局自定义"))
        }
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
