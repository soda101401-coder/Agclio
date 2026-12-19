package ai.antigem.data.agent.team

import ai.antigem.data.local.RoomRoutingPolicy
import ai.antigem.data.local.TeamRoomMember
import ai.antigem.data.local.TeamRoomMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class TeamGroupChatCoordinatorTest {

    private val memberCodex = TeamRoomMember(
        memberId = "codex-arch",
        profileId = "codex-arch",
        agentKind = "CODEX",
        modelId = "gpt-5.4",
        displayName = "Codex Architect",
    )
    private val memberClaude = TeamRoomMember(
        memberId = "claude-rev",
        profileId = "claude-rev",
        agentKind = "CLAUDE",
        modelId = "claude-sonnet",
        displayName = "Claude Reviewer",
    )
    private val memberAgy = TeamRoomMember(
        memberId = "agy-pm",
        profileId = "agy-pm",
        agentKind = "AGY",
        modelId = "gemini-pro",
        displayName = "AGY Planner",
    )

    private class FakeDriver(
        private val handler: suspend (roomId: String, member: TeamRoomMember, prompt: String) -> GroupChatTurnOutcome,
    ) : GroupChatMemberDriver {
        val prompts = CopyOnWriteArrayList<Pair<String, String>>()
        val cancelled = CopyOnWriteArrayList<String>()
        val closedRooms = CopyOnWriteArrayList<String>()

        override suspend fun runMemberTurn(
            roomId: String,
            member: TeamRoomMember,
            prompt: String,
            workspace: String,
            cwd: String,
            onPhase: suspend (TeamSessionStatus) -> Unit,
        ): GroupChatTurnOutcome {
            prompts.add(member.memberId to prompt)
            onPhase(TeamSessionStatus.RUNNING)
            val outcome = handler(roomId, member, prompt)
            onPhase(outcome.status)
            return outcome
        }

        override suspend fun cancelMember(roomId: String, memberId: String): Boolean {
            cancelled.add(memberId)
            return true
        }

        override suspend fun closeRoom(roomId: String) {
            closedRooms.add(roomId)
        }
    }

    @Test
    fun extractMentionsResolvesHandlesKindsAndAllExcludingMuted() {
        val members = listOf(memberCodex, memberClaude, memberAgy.copy(muted = true))

        assertEquals(
            listOf("codex-arch", "claude-rev"),
            GroupChatRouter.extractMentions("Hey @codex-arch and @CLAUDE please weigh in", members),
        )
        assertEquals(
            listOf("codex-arch", "claude-rev"),
            GroupChatRouter.extractMentions("@所有人 一起讨论一下", members),
        )
        // Muted AGY is excluded even if explicitly mentioned
        assertEquals(
            emptyList<String>(),
            GroupChatRouter.extractMentions("@agy-pm what do you think?", members),
        )
    }

    @Test
    fun roundRobinCollectsAllMemberOpinionsWithIncrementalProjection() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val driver = FakeDriver { _, member, _ ->
                when (member.memberId) {
                    "codex-arch" -> GroupChatTurnOutcome(TeamSessionStatus.COMPLETED, "Use Rust SSOT.", "sess-codex")
                    "claude-rev" -> GroupChatTurnOutcome(TeamSessionStatus.COMPLETED, "Agree, plus add crash tests.", "sess-claude")
                    else -> GroupChatTurnOutcome(TeamSessionStatus.COMPLETED, "[PASS]", "sess-agy")
                }
            }
            val coordinator = TeamGroupChatCoordinator(
                store = InMemoryGroupChatStore(),
                driver = driver,
                scope = scope,
            )
            coordinator.configureRoom(
                roomId = "room-1",
                title = "Architecture Review",
                members = listOf(memberCodex, memberClaude, memberAgy),
                routingPolicy = RoomRoutingPolicy.ROUND_ROBIN,
                maxAutoRounds = 6,
                mode = TeamRoomMode.GROUP_CHAT,
            )

            val (_, job1) = coordinator.sendUserMessage("room-1", "How should we design group chat?", "/ws")
            job1.join()

            val state = coordinator.rooms.value["room-1"]!!
            assertFalse(state.isRunning)
            // User + Codex + Claude; AGY returned [PASS] so no junk message posted
            assertEquals(3, state.messages.size)
            assertEquals(listOf("user", "codex-arch", "claude-rev"), state.messages.map { it.senderId })

            // Claude's prompt saw both User and Codex's message
            val claudePrompt = driver.prompts.first { it.first == "claude-rev" }.second
            assertTrue(claudePrompt.contains("How should we design group chat?"))
            assertTrue(claudePrompt.contains("Use Rust SSOT."))
            assertTrue(claudePrompt.contains("Round #2"))

            // Second user message: Codex should only receive incremental delta (Claude + User #2), not User #1 again
            val (_, job2) = coordinator.sendUserMessage("room-1", "How should we design group chat?", "/ws")
            job2.join()

            val codexSecondPrompt = driver.prompts.last { it.first == "codex-arch" }.second
            assertTrue(codexSecondPrompt.contains("Agree, plus add crash tests."))
            assertTrue(codexSecondPrompt.contains("seq 4"))
            // First-turn framing must not repeat once sessionId & lastSeenSeq are established
            assertFalse(codexSecondPrompt.contains("You are participating as"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun mentionOnlyRoutesStrictlyToMentionedMembers() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val driver = FakeDriver { _, member, _ ->
                GroupChatTurnOutcome(TeamSessionStatus.COMPLETED, "Reply from ${member.memberId}", "s-${member.memberId}")
            }
            val coordinator = TeamGroupChatCoordinator(InMemoryGroupChatStore(), driver, scope)
            coordinator.configureRoom(
                roomId = "room-m",
                title = "Mention Room",
                members = listOf(memberCodex, memberClaude),
                routingPolicy = RoomRoutingPolicy.MENTION_ONLY,
            )

            val (_, noMentionJob) = coordinator.sendUserMessage("room-m", "Just thinking out loud", "/ws")
            noMentionJob.join()
            assertEquals(1, coordinator.rooms.value["room-m"]!!.messages.size)
            assertTrue(driver.prompts.isEmpty())

            val (_, mentionJob) = coordinator.sendUserMessage("room-m", "@claude-rev check this", "/ws")
            mentionJob.join()
            val msgs = coordinator.rooms.value["room-m"]!!.messages
            assertEquals(listOf("user", "user", "claude-rev"), msgs.map { it.senderId })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun autoRelayRespectsMaxAutoRoundsConsecutiveGuardAndTerminate() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var codexCalls = 0
            val driver = FakeDriver { _, member, _ ->
                when (member.memberId) {
                    "codex-arch" -> {
                        codexCalls += 1
                        // Attempts to self-mention AND mention claude-rev
                        GroupChatTurnOutcome(
                            TeamSessionStatus.COMPLETED,
                            "Ping @codex-arch and @claude-rev (call $codexCalls)",
                            "s-codex",
                        )
                    }
                    "claude-rev" -> GroupChatTurnOutcome(
                        TeamSessionStatus.COMPLETED,
                        "Done, @codex-arch looks good [TERMINATE]",
                        "s-claude",
                    )
                    else -> GroupChatTurnOutcome(TeamSessionStatus.COMPLETED, "[PASS]", "s-other")
                }
            }
            val coordinator = TeamGroupChatCoordinator(InMemoryGroupChatStore(), driver, scope)
            coordinator.configureRoom(
                roomId = "room-relay",
                title = "Relay Room",
                members = listOf(memberCodex, memberClaude),
                routingPolicy = RoomRoutingPolicy.AUTO_RELAY,
                maxAutoRounds = 3,
            )

            val (_, job) = coordinator.sendUserMessage("room-relay", "@codex-arch start relay", "/ws")
            job.join()

            val msgs = coordinator.rooms.value["room-relay"]!!.messages
            // User -> Codex -> Claude (with [TERMINATE] stripped, stopping further ping-pong)
            assertEquals(listOf("user", "codex-arch", "claude-rev"), msgs.map { it.senderId })
            assertEquals(1, codexCalls)
            assertFalse(msgs.last().content.contains("[TERMINATE]"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun userInterjectionImmediatelyCancelsActiveSpeaker() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val holdFirst = CompletableDeferred<Unit>()
            var callCount = 0
            val driver = FakeDriver { _, member, _ ->
                callCount += 1
                if (callCount == 1) {
                    firstStarted.complete(Unit)
                    holdFirst.await()
                }
                GroupChatTurnOutcome(TeamSessionStatus.COMPLETED, "Fresh reply from ${member.memberId}", "s-1")
            }
            val coordinator = TeamGroupChatCoordinator(InMemoryGroupChatStore(), driver, scope)
            coordinator.configureRoom(
                roomId = "room-int",
                title = "Interrupt Room",
                members = listOf(memberCodex),
                routingPolicy = RoomRoutingPolicy.ROUND_ROBIN,
            )

            coordinator.sendUserMessage("room-int", "First slow question", "/ws")
            firstStarted.await()

            // User interjects immediately while Codex is mid-turn
            val (_, secondJob) = coordinator.sendUserMessage("room-int", "Wait, switch topic!", "/ws")
            secondJob.join()

            assertTrue(driver.cancelled.contains("codex-arch"))
            val msgs = coordinator.rooms.value["room-int"]!!.messages
            assertEquals("Fresh reply from codex-arch", msgs.last().content)
        } finally {
            scope.cancel()
        }
    }
}
