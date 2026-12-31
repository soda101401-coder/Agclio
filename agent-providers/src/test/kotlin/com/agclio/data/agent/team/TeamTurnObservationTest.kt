package com.agclio.data.agent.team

import com.agclio.data.session.ProviderId
import com.agclio.data.session.ApprovalItem
import com.agclio.data.session.RunPhase
import com.agclio.data.session.RunState
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.SessionSnapshot
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeamTurnObservationTest {
    private val longReply = "answer:" + "x".repeat(9000)

    private fun snapshot(provider: ProviderId, messages: List<SessionMessage>, receipt: String? = null,
        receiptGeneration: String = "9", status: String = "COMPLETED"): SessionSnapshot =
        SessionSnapshot(key = SessionKey("p", provider, "thread"), bridgeEpoch = 2, revision = 8,
            messages = messages, nativeExt = buildJsonObject {
                put(if (provider == ProviderId.AGY) "agyHub" else "codexOwner", buildJsonObject {
                    put("runtimeId", "runtime"); put("generation", 9)
                })
                receipt?.let {
                    put("teamTurnReceipt", buildJsonObject {
                        put("turnId", it); put("runtimeId", "runtime"); put("generation", receiptGeneration)
                        put("status", status); put("summary", "truncated")
                    })
                }
            })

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
                nativeExt = buildJsonObject {
                    put("runtimeId", "runtime"); put("executionId", "execution")
                    if (failure) put("lastPromptFailure", buildJsonObject {
                        put("turnId","native-turn"); put("executionId", receiptExecution); put("message", "disconnected")
                    }) else put("teamTurnReceipt", buildJsonObject {
                        put("turnId","native-turn"); put("runtimeId","runtime"); put("executionId", receiptExecution); put("status","COMPLETED")
                    })
                })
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
        assertEquals(listOf("a", "b"), observed.changes(frame(11, old, completedA, user, tool, plan, b), "t", false).map { it.itemId })
        assertEquals(emptyList<DotNativeAssistantMessage>(), observed.changes(frame(10, old, a), "t", false))
        assertEquals(listOf("c"), observed.changes(frame(12, old, completedA, user, tool, plan, b, final), "t", false).map { it.itemId })
        val settled = observed.changes(frame(13, old, completedA, user, tool, plan, b, final), "t", true).single()
        assertEquals("c", settled.itemId)
        assertEquals(true, settled.terminalReply)
        assertEquals(emptyList<DotNativeAssistantMessage>(), observed.changes(frame(13, old, completedA, user, tool, plan, b, final), "t", true))
    }
}

