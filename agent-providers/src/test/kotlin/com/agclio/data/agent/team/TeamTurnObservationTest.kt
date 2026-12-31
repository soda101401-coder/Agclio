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
}

