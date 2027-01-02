package com.agclio.ui.team

import com.agclio.data.automation.AutomationEngine
import com.agclio.data.automation.AutomationScheduleType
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
    fun pureChatHidesHostDefaultPathWithoutChangingDirectoryContract() {
        val scoped = context.copy(home = "/synthetic/private-home")
        val explicit = "/synthetic/user-created-project"
        val userText = "Schedule my explicit directory $explicit"
        val pure = scoped.prompt(userText, now, DotWorkProfile.PURE_CHAT)
        val work = scoped.prompt(userText, now, DotWorkProfile.WORK)
        assertFalse(pure.contains(scoped.home))
        assertTrue(pure.endsWith(userText))
        val authorizedHome = "Use ${scoped.home} explicitly"
        assertTrue(scoped.prompt(authorizedHome, now, DotWorkProfile.PURE_CHAT).endsWith(authorizedHome))
        assertTrue(pure.contains("Include \"directory\" only for an absolute Linux project path supplied by the user."))
        assertTrue(pure.contains("Agclio asks the user to approve the proposal before saving it."))
        assertTrue(work.contains("Default directory: ${scoped.home}."))
        assertEquals(scoped.prompt(userText, now), work)
        assertEquals(scoped.home, checkNotNull(parseDotScheduleReply(reply(""""type":"interval","minutes":15"""), scoped, now)).task.workingDir)
        assertEquals(explicit, checkNotNull(parseDotScheduleReply(reply(""""type":"interval","minutes":15,"directory":"$explicit""""), scoped, now)).task.workingDir)
        assertNull(parseDotScheduleReply(reply(""""type":"interval","minutes":15,"directory":"relative""""), scoped, now))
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

    @Test
    fun relativeTaskUsesHostClockAndKeepsRequestedConditions() {
        val draft = checkNotNull(parseDotScheduleReply(reply(
            """"type":"once","delay_minutes":10,"require_wifi":true,"require_charging":true,"notify_only_on_issue":true"""
        ), context, now))
        assertEquals(now + 600_000L, draft.task.onceAtMs)
        assertTrue(draft.task.requireWifi)
        assertTrue(draft.task.requireCharging)
        assertTrue(draft.task.notifyOnlyOnIssue)
        assertNull(parseDotScheduleReply(reply(""""type":"once","delay_minutes":0""""), context, now))
        assertNull(parseDotScheduleReply(reply(""""type":"once","delay_minutes":10,"at":"2026-12-21T09:30""""), context, now))
        assertNull(parseDotScheduleReply(reply(""""type":"once","delay_minutes":10,"require_wifi":"true""""), context, now))
    }

    private fun reply(fields: String): String =
        "```agclio-schedule\n" +
            """{"request":"turn-id","name":"Digest","prompt":"Summarize notes",$fields}""" + "\n```"
}
