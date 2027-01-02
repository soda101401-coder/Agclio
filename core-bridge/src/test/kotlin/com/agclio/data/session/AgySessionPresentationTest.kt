package com.agclio.data.session

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgySessionPresentationTest {
    private val summaryMeta = CanonicalSummaryMeta(
        stepCount = 12,
        runStatus = "CASCADE_RUN_STATUS_IDLE",
        pinned = true,
        hasUnread = true,
        notFullyIdle = true,
        parentConversationId = "root",
        waitingStepCount = 3,
    )

    @Test fun rustDirectoryFieldsReachTheExistingHistoryPresentation() {
        val row = SessionSummary(
            SessionKey("profile", ProviderId.AGY, "child"),
            "Child",
            canonicalMeta = SessionCanonicalMeta(summaryMeta = summaryMeta),
        ).toConversation()
        assertEquals(12, row.stepCount)
        assertEquals("root", row.parentConversationId)
        assertTrue(row.pinned)
        assertTrue(row.hasUnread)
        assertTrue(row.notFullyIdle)
        assertTrue(row.awaitingApproval)
        assertEquals(3, row.waitingStepCount)
        assertEquals("CASCADE_RUN_STATUS_IDLE", row.runStatus)
    }

    @Test fun agySpecificFieldsDoNotLeakIntoAnotherProvider() {
        val row = SessionSummary(
            SessionKey("profile", ProviderId.CODEX, "child"),
            "Other",
            canonicalMeta = SessionCanonicalMeta(summaryMeta = summaryMeta),
        ).toConversation()
        assertEquals(0, row.stepCount)
        assertFalse(row.hasUnread)
        assertFalse(row.notFullyIdle)
        assertEquals(0, row.waitingStepCount)
    }

    @Test fun backgroundBusyRequiresCanonicalProviderPresentationOnIdleAgySession() {
        fun snapshot(
            provider: ProviderId = ProviderId.AGY,
            phase: RunPhase = RunPhase.IDLE,
            backgroundActivity: Boolean? = null,
            payload: String = "{}",
        ) = SessionSnapshot(
            key = SessionKey("profile", provider, "chat"),
            runState = RunState(phase),
            canonicalMeta = SessionCanonicalMeta(
                providerPresentation = backgroundActivity?.let { SessionProviderPresentation(backgroundActivity = it) },
            ),
            nativeExt = Json.parseToJsonElement(payload),
        )
        assertTrue(snapshot(backgroundActivity = true).agyHasBackgroundActivity())
        assertFalse(snapshot(backgroundActivity = false, payload = """{"fullyIdle":false}""").agyHasBackgroundActivity())
        assertFalse(snapshot(backgroundActivity = null, payload = """{"fullyIdle":false}""").agyHasBackgroundActivity())
        assertFalse(snapshot(phase = RunPhase.RUNNING, backgroundActivity = true).agyHasBackgroundActivity())
        assertFalse(snapshot(ProviderId.OPENCODE, backgroundActivity = true).agyHasBackgroundActivity())
    }
}
