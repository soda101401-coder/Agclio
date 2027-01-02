package com.agclio.data.agent.team

import com.agclio.data.session.ProviderId
import com.agclio.data.session.ApprovalItem
import com.agclio.data.session.RunPhase
import com.agclio.data.session.RunState
import com.agclio.data.session.CanonicalAcpUnconfirmedOutcome
import com.agclio.data.session.CanonicalTerminalReceipt
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.SessionSnapshot
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamTurnObservationTest {
    private val longReply = "answer:" + "x".repeat(9000)

    private fun snapshot(provider: ProviderId, messages: List<SessionMessage>, receipt: String? = null,
        receiptGeneration: String = "9", status: String = "COMPLETED"): SessionSnapshot =
        SessionSnapshot(key = SessionKey("p", provider, "thread"), bridgeEpoch = 2, revision = 8,
            messages = messages, canonicalMeta = SessionCanonicalMeta(
                runtimeId = "runtime",
                ownerGeneration = "9",
                terminalReceipt = receipt?.takeIf { receiptGeneration == "9" }?.let {
                    CanonicalTerminalReceipt(
                        identity = "7:runtime|1:$receiptGeneration|0:|${it.length}:$it",
                        turnId = it,
                        phase = if (status == "CANCELLED") "CANCELED" else status,
                        summary = "truncated",
                    )
                },
            ))

    @Test fun agyRequiresScopedRealTerminalAndReadsUntruncatedTurnMessages() {
        val owner = TeamNativeOwner("p", "agy", "thread", "runtime", "9")
        fun msg(index: Int, role: String, text: String, id: String? = null) = SessionMessage(
            id = "step:$index", role = role, text = text, meta = buildJsonObject {
                put("stepIndex", index); id?.let { put("clientMessageId", it) }
            })
        val baseline = snapshot(ProviderId.AGY, listOf(msg(0,"user","old","old"),msg(1,"assistant","old answer")))
        val rows = baseline.messages + listOf(msg(2,"user","question","turn-1"),msg(3,"assistant","prefix"),
            msg(4,"assistant",longReply),msg(5,"user","later","turn-2"),msg(6,"assistant","must not leak"))
        assertNull(owner.nativeTeamReceipt(snapshot(ProviderId.AGY, rows)))
        assertEquals("prefix", teamObservedText(snapshot(ProviderId.AGY, rows.take(4)), baseline, "turn-1", false))
        assertNull(owner.nativeTeamReceipt(snapshot(ProviderId.AGY, rows,"turn-1",receiptGeneration="8")))
        val terminal = snapshot(ProviderId.AGY, rows,"turn-1")
        assertEquals("turn-1" to TeamSessionStatus.COMPLETED, owner.nativeTeamReceipt(terminal))
        assertEquals("prefix\n\n$longReply", teamObservedText(terminal,baseline,"turn-1",true))
        assertEquals("turn-1" to TeamSessionStatus.CANCELLED, owner.nativeTeamReceipt(snapshot(ProviderId.AGY,rows,"turn-1",status="CANCELLED")))
    }

    @Test fun agyNativeSteerDoesNotCutOffFurtherPublicRepliesInSameTurn() {
        fun msg(index: Int, role: String, text: String, id: String? = null, steer: Boolean = false) =
            SessionMessage(id = "step:$index", role = role, text = text, meta = buildJsonObject {
                put("stepIndex", index); id?.let { put("clientMessageId", it) }
                if (steer) put("tags", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("agclio:steer")) })
            })
        val baseline = snapshot(ProviderId.AGY, emptyList())
        val rows = listOf(msg(0,"user","start","root"),msg(1,"assistant","working"),
            msg(2,"user","change direction","steer",true),msg(3,"assistant","understood"),
            msg(4,"user","new task","next"),msg(5,"assistant","must not leak"))
        assertEquals("working\n\nunderstood", teamObservedText(snapshot(ProviderId.AGY,rows),baseline,"root",true))
    }

    @Test fun codexFinalAnswerIsExactAndCommentaryDoesNotBecomeFinalReply() {
        val owner = TeamNativeOwner("p", "codex", "thread", "runtime", "9")
        fun msg(id: String, turn: String, text: String, phase: String, streaming: Boolean = false) =
            SessionMessage(id=id, role="assistant",text=text,turnId=turn,streaming=streaming,
                meta=buildJsonObject { put("phase",phase) })
        val old = snapshot(ProviderId.CODEX,listOf(msg("old","old","old reply","final_answer")))
        val rows = old.messages + listOf(msg("1","turn-1","progress","commentary"),
            msg("2","turn-1",longReply,"final_answer"),msg("3","turn-1","later commentary","commentary"),
            msg("4","turn-2","another turn","final_answer"))
        val terminal = snapshot(ProviderId.CODEX,rows,"turn-1")
        assertEquals("turn-1" to TeamSessionStatus.COMPLETED,owner.nativeTeamReceipt(terminal))
        assertEquals("progress", teamObservedText(terminal.copy(messages = rows.take(2)), old, "turn-1", false))
        assertEquals("progress\n\n$longReply\n\nlater commentary",teamObservedText(terminal,old,"turn-1",false))
        assertEquals(longReply,teamObservedText(terminal,old,"turn-1",true))
        assertEquals("",teamObservedText(terminal.copy(messages=rows.filterNot { it.id=="2" }),old,"turn-1",true))
        assertNull(owner.nativeTeamReceipt(terminal.copy(key=terminal.key.copy(profile="other"))))
        assertEquals("turn-1" to TeamSessionStatus.FAILED,owner.nativeTeamReceipt(snapshot(ProviderId.CODEX,rows,"turn-1",status="FAILED")))
    }

    @Test fun acpLiveTextAndExactTerminalDoNotDependOnTheOriginalHttpResponse() {
        val owner = TeamNativeOwner("p", "acp", "thread", "runtime", executionId = "execution")
        val first = SessionMessage(id = "first", role = "assistant", text = "I heard you.", turnId = "native-turn", streaming = true)
        val later = SessionMessage(id = "second", role = "assistant", text = longReply, turnId = "native-turn", streaming = false)
        val unrelated = SessionMessage(id = "other", role = "assistant", text = "previous", turnId = "old")
        fun snapshot(active: Boolean, receiptExecution: String = "execution", failure: Boolean = false): SessionSnapshot =
            SessionSnapshot(key = SessionKey("p", ProviderId.ACP, "thread"), bridgeEpoch = 2, revision = 10,
                runState = if (active) RunState(RunPhase.RUNNING, activeTurnId = "native-turn") else RunState(RunPhase.IDLE),
                messages = listOf(unrelated, first.copy(streaming = active), later),
                canonicalMeta = SessionCanonicalMeta(
                    runtimeId = "runtime",
                    executionId = "execution",
                    terminalReceipt = if (!failure && receiptExecution == "execution") {
                        CanonicalTerminalReceipt(
                            identity = "7:runtime|0:|9:execution|11:native-turn",
                            turnId = "native-turn",
                            phase = "COMPLETED",
                        )
                    } else null,
                    acpUnconfirmedOutcome = if (failure && !active && receiptExecution == "execution") {
                        CanonicalAcpUnconfirmedOutcome(turnId = "native-turn", message = "disconnected")
                    } else null,
                ))
        val active = snapshot(true)
        assertEquals("I heard you.\n$longReply", teamObservedText(active, active.copy(messages=emptyList()), "native-turn", false))
        assertNull(owner.nativeTeamReceipt(active))
        assertNull(owner.nativeTeamReceipt(snapshot(false, receiptExecution = "wrong")))
        val finished = snapshot(false)
        assertEquals("native-turn" to TeamSessionStatus.COMPLETED, owner.nativeTeamReceipt(finished))
        assertEquals("I heard you.\n$longReply", teamObservedText(finished, active.copy(messages=emptyList()), "native-turn", true))
        assertNull(owner.acpUnconfirmedOutcome(snapshot(true, failure = true), "native-turn"))
        assertNull(owner.acpUnconfirmedOutcome(snapshot(false, "wrong", failure = true), "native-turn"))
        assertEquals("disconnected", owner.acpUnconfirmedOutcome(snapshot(false, failure = true), "native-turn"))
    }

    @Test fun realRequestKindsAndNativeWaitingFlagRemainVisible() {
        val agy = snapshot(ProviderId.AGY,emptyList()).copy(runState=RunState(RunPhase.WAITING_APPROVAL),
            pendingApprovals=listOf(ApprovalItem(requestId="step:2",kind="ask_question",title="Question")))
        assertEquals(TeamSessionStatus.WAITING_INPUT,teamObservedPhase(agy))
        val codex = snapshot(ProviderId.CODEX,emptyList()).copy(runState=RunState(RunPhase.WAITING_APPROVAL),
            pendingApprovals=listOf(ApprovalItem(requestId="9",kind="item/commandExecution/requestApproval",title="Run command")))
        assertEquals(TeamSessionStatus.WAITING_APPROVAL,teamObservedPhase(codex))
        assertEquals(TeamSessionStatus.WAITING_INPUT,teamObservedPhase(codex.copy(
            runState=RunState(RunPhase.WAITING_APPROVAL,statusText="waitingOnUserInput"),pendingApprovals=emptyList())))
        assertNull(teamObservedPhase(codex.copy(runState=RunState(RunPhase.IDLE),pendingApprovals=emptyList())))
    }
    @Test fun codexNativeItemsKeepIdentityAcrossChunksInterjectionAndReconnect() {
        fun item(id: String, turn: String, text: String, phase: String, streaming: Boolean = false) = SessionMessage(
            id = id, role = "assistant", turnId = turn, text = text, streaming = streaming,
            meta = buildJsonObject { put("phase", phase) })
        val old = item("old", "previous", "old", "final_answer")
        val a = item("a", "t", "checking", "commentary", true)
        val b = item("b", "t", "checking", "commentary") // Different native item, same text.
        val final = item("c", "t", "done", "final_answer")
        val user = SessionMessage(id = "interjection", role = "user", text = "progress?", turnId = "t")
        val tool = SessionMessage(id = "tool", role = "tool", text = "internal shell log", turnId = "t")
        val plan = SessionMessage(id = "plan", role = "assistant", text = "internal plan", turnId = "t",
            meta = buildJsonObject { put("itemType", "plan") })
        fun frame(rev: Long, vararg rows: SessionMessage) = snapshot(ProviderId.CODEX, rows.toList()).copy(revision = rev)
        val observed = DotNativeAssistantObservations()
        assertEquals(listOf("a"), observed.changes(frame(10, old, a), "t", false).map { it.itemId })
        assertEquals(emptyList<DotNativeAssistantMessage>(), observed.changes(frame(10, old, a), "t", false))
        val completedA = a.copy(streaming = false)
        val progress = observed.changes(frame(11, old, completedA, user, tool, plan, b), "t", false)
        assertEquals(listOf("a", "b"), progress.map { it.itemId })
        assertEquals(listOf(true, true), progress.map { it.publicIntermediate })
        assertEquals(emptyList<DotNativeAssistantMessage>(), observed.changes(frame(10, old, a), "t", false))
        val finalCandidate = observed.changes(frame(12, old, completedA, user, tool, plan, b, final), "t", false).single()
        assertEquals("c", finalCandidate.itemId)
        assertEquals(false, finalCandidate.publicIntermediate)
        val settled = observed.changes(frame(13, old, completedA, user, tool, plan, b, final), "t", true).single()
        assertEquals("c", settled.itemId)
        assertEquals(true, settled.terminalReply)
        assertEquals(emptyList<DotNativeAssistantMessage>(), observed.changes(frame(13, old, completedA, user, tool, plan, b, final), "t", true))
    }
    @Test fun peersUseOnlyNativeMessageBoundariesAndKeepMissingIdFallback() {
        fun msg(id: String, turn: String?, text: String, meta: kotlinx.serialization.json.JsonObject = buildJsonObject {}, streaming: Boolean = false) =
            SessionMessage(id = id, turnId = turn, role = "assistant", text = text, meta = meta, streaming = streaming)
        fun frame(provider: ProviderId, revision: Long, vararg rows: SessionMessage) =
            snapshot(provider, rows.toList()).copy(revision = revision)
        val acp = DotNativeAssistantObservations()
        val a = msg("native-a", "t", "progress")
        val fallback = msg("acp-live-t", "t", "unidentified text")
        val c = msg("native-c", "t", "answer")
        val ap = acp.project(frame(ProviderId.ACP, 1, a, fallback), listOf(a, fallback), false, "progress\nunknown")
        assertEquals(listOf("native-a"), ap.changes.map { it.itemId })
        assertEquals(false, ap.changes.single().publicIntermediate)
        assertEquals("unidentified text", ap.fallback)
        val done = acp.project(frame(ProviderId.ACP, 2, a, fallback, c), listOf(a, fallback, c), true, "all")
        assertEquals("answer", done.summary)
        assertEquals(true, done.changes.single().terminalReply)
        assertEquals("unidentified text", done.fallback)
        val agy = DotNativeAssistantObservations()
        val planner = msg("step:2", "step:2", "planner text", buildJsonObject { put("stepIndex", 2) })
        val notify = msg("step:3", "step:3", "real notice", buildJsonObject { put("stepIndex", 3); put("notifyUser", true) })
        val gp = agy.project(frame(ProviderId.AGY, 1, planner, notify), listOf(planner, notify), true, "all")
        assertEquals(listOf("step:3"), gp.changes.map { it.itemId })
        assertEquals(true, gp.changes.single().publicIntermediate)
        assertEquals("planner text", gp.fallback)
        assertEquals("real notice", gp.summary)
        val opencode = DotNativeAssistantObservations()
        val part = msg("part-id", null, "part text")
        val native = msg("msg-id", null, "native", buildJsonObject { put("nativeMessageId", "msg-id") })
        val op = opencode.project(frame(ProviderId.OPENCODE, 1, part, native), listOf(part, native), true, "all")
        assertEquals(listOf("msg-id"), op.changes.map { it.itemId })
        assertEquals(false, op.changes.single().publicIntermediate)
        assertEquals("part text", op.fallback)
        assertEquals("native", op.summary)
    }

    @Test fun claudeNativeMessagesSplitSameTurnButTransportFramesAndChildrenDoNot() {
        val obs = DotNativeAssistantObservations()
        fun native(id: String, text: String, intermediate: Boolean = false) =
            SessionMessage(id = id, role = "assistant", text = text, meta = buildJsonObject {
                put("claudeNativeAssistant", true); put("nativeMessageId", id); put("nativeTurnId", "turn")
                if (intermediate) put("claudePublicIntermediate", true)
            })
        val old = native("old", "old answer")
        val a = native("a", "checking files", true)
        val b = native("b", "I saw your correction", true)
        val c = native("c", "finished")
        val token = SessionMessage(id = "stream-event-uuid", role = "assistant", text = "partial token", streaming = true)
        val child = native("child", "private child", true).copy(meta = buildJsonObject {
            put("claudeNativeAssistant", true); put("nativeMessageId", "child"); put("parentToolUseId", "tool")
        })
        fun project(revision: Long, terminal: Boolean, vararg extra: SessionMessage): DotNativeTextProjection {
            val snap = snapshot(ProviderId.CLAUDE, listOf(old, token, child) + extra).copy(revision = revision)
            val rows = claudePublicAssistantRows(snap, mapOf("old" to old.text))
            return obs.project(snap, rows, terminal, rows.joinToString("\n") { it.text })
        }
        assertEquals(listOf("a"), project(1, false, a).changes.map { it.itemId })
        val second = project(2, false, a, b)
        assertEquals(listOf("b"), second.changes.map { it.itemId })
        assertTrue(second.changes.single().publicIntermediate)
        assertEquals("", second.fallback)
        val finished = project(3, true, a, b, c)
        assertEquals(listOf("c"), finished.changes.map { it.itemId })
        assertTrue(finished.changes.single().terminalReply)
        assertEquals("finished", finished.summary)
        assertEquals(emptyList<DotNativeAssistantMessage>(), project(3, true, a, b, c).changes)
    }

    @Test fun dshOnlyWithdrawsAbandonedLiveAttemptAndKeepsCommittedIdentity() {
        val obs = DotNativeAssistantObservations()
        val attempt = SessionMessage(id = "dsh-reply-1-2", role = "assistant", turnId = "1", text = "draft", streaming = true,
            meta = buildJsonObject { put("dshAttempt", "attempt") })
        fun frame(rev: Long, rows: List<SessionMessage>) = snapshot(ProviderId.DSH, rows).copy(revision = rev)
        val first = obs.project(frame(1, listOf(attempt)), listOf(attempt), false, "draft")
        assertEquals("dsh-reply-1-2", first.changes.single().itemId)
        val abandoned = obs.project(frame(2, emptyList()), emptyList(), false, "")
        assertEquals(true, abandoned.changes.single().withdrawn)
        val committed = attempt.copy(text = "done", streaming = false, meta = buildJsonObject { put("type", "assistant/message") })
        val terminal = obs.project(frame(3, listOf(committed)), listOf(committed), true, "done")
        assertEquals(first.changes.single().itemId, terminal.changes.single().itemId)
        assertEquals(true, terminal.changes.single().terminalReply)
        assertEquals(false, terminal.changes.single().publicIntermediate)
        assertEquals("done", terminal.summary)
        assertEquals(emptyList<DotNativeAssistantMessage>(), obs.project(frame(4, emptyList()), emptyList(), false, "").changes)
    }
}

