package ai.antigem.ui.team

import ai.antigem.data.automation.AutomationEngine
import ai.antigem.data.automation.AutomationScheduleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class TeamDotSchedulingTest {
    private val now = Instant.parse("2026-12-21T08:00:00Z").toEpochMilli()
    private val context = DotScheduleContext("runtime", "account", "/home", AutomationEngine.CODEX,
        ZoneId.of("UTC"), "turn-id")

    @Test
    fun recurringDraftUsesLocalDirectoryAndCanQueueFirstRun() {
        val draft = checkNotNull(parseDotScheduleReply(reply(
            """"type":"daily","time":"09:30","run_now":true"""
        ), context, now))
        assertEquals(AutomationScheduleType.DAILY, draft.task.scheduleType)
        assertEquals(9, draft.task.dailyHour)
        assertEquals(30, draft.task.dailyMinute)
        assertEquals("/home", draft.task.workingDir)
        assertTrue(draft.runImmediately)
    }

    @Test
    fun acceptsOnlyAnExactProposalFromTheCurrentTurn() {
        val reply = reply(""""type":"interval","minutes":15""")
        assertNull(parseDotScheduleReply("For example:\n$reply", context, now))
        assertNull(parseDotScheduleReply(reply, context.copy(nonce = "other-turn"), now))
        assertNull(parseDotScheduleReply(reply.replace("15", "1"), context, now))
        assertTrue(isDotScheduleReply("```agclio-sch", streaming = true))
        assertFalse(isDotScheduleReply("I can schedule that.", streaming = true))
    }

    @Test
    fun oneTimeDraftRequiresAFutureLocalTimeWithAnUnambiguousOffset() {
        val draft = checkNotNull(parseDotScheduleReply(reply(
            """"type":"once","at":"2026-12-21T09:30""""
        ), context, now))
        assertEquals(Instant.parse("2026-12-21T09:30:00Z").toEpochMilli(), draft.task.onceAtMs)
        assertNull(parseDotScheduleReply(reply(""""type":"once","at":"2026-12-21T07:00""""), context, now))
        assertNull(parseDotScheduleReply(
            reply(""""type":"once","at":"2027-11-07T01:30""""),
            context.copy(zone = ZoneId.of("America/New_York")), now
        ))
    }

    private fun reply(fields: String): String =
        "```agclio-schedule\n" +
            """{"request":"turn-id","name":"Digest","prompt":"Summarize notes",$fields}""" + "\n```"
}
