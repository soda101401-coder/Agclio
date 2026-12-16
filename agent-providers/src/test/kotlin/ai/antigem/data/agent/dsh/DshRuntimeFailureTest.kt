package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.RuntimeFailureJournal
import ai.antigem.data.agent.RuntimeFailureStage
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.protocol.dsh.DshProtocol
import org.junit.Assert.*
import org.junit.Test

class DshRuntimeFailureTest {
    private val secret = "/home/private/person/session.v4.jsonl.zstd"
    private val raw = "Bearer abcdef EXDEV: cross-device link not permitted, link '$secret.012345abcdef.tmp' -> '$secret'"
    private val end = """{"seq":4,"type":"turn/end","data":{"reason":{"kind":"error","error":{"code":"UNKNOWN","message":"$raw"}}}}"""
    private val journal = RuntimeFailureJournal()
    private val transcript = DshTranscript("a").apply { liveFailures = journal }

    private fun apply(json: String) = transcript.applyFollowFrame(DshProtocol.json.parseToJsonElement(json))

    @Test fun liveErrorAgreesWithCardAndPhaseButSnapshotAndReplayAreSilent() {
        apply("""{"type":"snapshot","cursor":4,"events":[$end]}""")
        assertTrue(journal.entries.value.isEmpty())
        apply("""{"type":"event","event":$end}""")
        assertTrue(journal.entries.value.isEmpty())
        apply("""{"type":"event","event":${end.replace("\"seq\":4","\"seq\":5")}}""")
        assertEquals(AgentRunPhase.FAILED, transcript.runSnapshot(false, false).phase)
        val detail = transcript.toChatMessages().last().structuredBlocks.single() as StructuredBlock.ErrorDetail
        assertEquals("EXDEV", detail.shortError)
        assertFalse(detail.fullError.orEmpty().contains("abcdef"))
        assertFalse(detail.fullError.orEmpty().contains("private"))
        val notice = journal.entries.value.getValue("a")
        assertEquals(RuntimeFailureStage.SAVE, notice.stage)
        assertEquals("EXDEV", notice.code)
        assertFalse(notice.toString().contains("private"))
        assertFalse(notice.toString().contains("abcdef"))
        assertNull(journal.entries.value["b"])
        assertTrue(journal.claim("a", notice))
        assertFalse(journal.claim("a", notice))
    }

    @Test fun hostAndFollowAreOneNoticePerTurnAndStaleDismissCannotClearNewFailure() {
        journal.recordDshFailure("a", raw, "api-session/error")
        val notice = journal.entries.value.getValue("a")
        apply("""{"type":"event","event":$end}""")
        assertEquals(notice, journal.entries.value["a"])
        apply("""{"type":"event","event":{"seq":5,"type":"turn/start"}}""")
        journal.recordDshFailure("a", raw, "api-session/error")
        journal.dismiss("a", notice)
        assertNotEquals(notice.id, journal.entries.value.getValue("a").id)
        journal.clear()
        assertTrue(journal.entries.value.isEmpty())
    }

    @Test fun successNullsCancellationAndUnrelatedErrorsDoNotBecomeSaveFailures() {
        apply("""{"type":"event","event":{"seq":1,"type":"turn/end","data":{"error":null,"status":"completed"}}}""")
        assertEquals(AgentRunPhase.COMPLETED, transcript.runSnapshot(false, false).phase)
        assertTrue(transcript.toChatMessages().isEmpty())
        apply("""{"type":"event","event":{"seq":2,"type":"turn/end","data":{"status":"cancelled"}}}""")
        assertEquals(AgentRunPhase.CANCELED, transcript.runSnapshot(false, false).phase)
        assertTrue(journal.entries.value.isEmpty())
        apply("""{"type":"event","event":{"seq":3,"type":"turn/error","data":{"error":{"message":"EXDEV git /home/foo"}}}}""")
        assertEquals(RuntimeFailureStage.RUN, journal.entries.value.getValue("a").stage)
        assertFalse(journal.entries.value.getValue("a").toString().contains("foo"))
    }

    @Test fun fallbackRequiresALiveTransitionForTheSameTurnAndNeverCopiesVendorPayloads() {
        val before = ai.antigem.domain.model.AgentRunSnapshot(
            conversationId = "a", phase = AgentRunPhase.GENERATING, startedAtMs = 1L,
        )
        val failed = before.copy(phase = AgentRunPhase.FAILED, notice = "Bearer abcdef ECONNRESET /private")
        journal.observeTransition("ACP:a", null, failed)
        journal.observeTransition("ACP:a", before, failed.copy(conversationId = "b"))
        journal.observeTransition("ACP:a", before, failed.copy(startedAtMs = 2L))
        journal.observeTransition("ACP:a", before, failed.copy(phase = AgentRunPhase.CANCELED))
        assertTrue(journal.entries.value.isEmpty())
        journal.observeTransition("ACP:a", before, failed)
        val notice = journal.entries.value.getValue("ACP:a")
        assertEquals("ECONNRESET", notice.code)
        assertFalse(notice.toString().contains("abcdef"))
        assertFalse(notice.toString().contains("private"))
        journal.observeTransition("ACP:a", failed, failed)
        assertEquals(notice, journal.entries.value.getValue("ACP:a"))
    }

    @Test fun submissionSeparatesDefinitiveFailureMissingReceiptAndSessionSave() {
        journal.recordDshFailure("a", "SESSION_CHANGED", "prepare", stage = RuntimeFailureStage.SEND)
        assertEquals(RuntimeFailureStage.SEND, journal.entries.value.getValue("a").stage)
        journal.recordDshFailure("a", "ECONNRESET", "session/prompt", stage = RuntimeFailureStage.UNKNOWN)
        assertEquals(RuntimeFailureStage.UNKNOWN, journal.entries.value.getValue("a").stage)
        journal.recordDshFailure("a", raw, "session/prompt", stage = RuntimeFailureStage.UNKNOWN)
        assertEquals(RuntimeFailureStage.SAVE, journal.entries.value.getValue("a").stage)
    }
    @Test fun twoAttachmentFailuresBeforeTurnStartEachGetANewNotice() {
        fun failAttachment() = journal.recordDshFailure(
            "a", "ENOENT /project/file", "prepare", stage = RuntimeFailureStage.SEND,
            submissionCheckpoint = journal.submissionCheckpoint(),
        )
        failAttachment()
        val first = journal.entries.value.getValue("a")
        assertTrue(journal.claim("a", first))
        failAttachment()
        val second = journal.entries.value.getValue("a")
        assertNotEquals(first.id, second.id)
        assertTrue(journal.claim("a", second))
        assertEquals(RuntimeFailureStage.SEND, second.stage)
    }

    @Test fun lateTransportFailuresOnSeparateSendsAreNotMerged() {
        fun failTransport() = journal.recordDshFailure(
            "a", "ECONNRESET", "session/prompt", stage = RuntimeFailureStage.UNKNOWN,
            submissionCheckpoint = journal.submissionCheckpoint(),
        )
        failTransport()
        val first = journal.entries.value.getValue("a")
        journal.dismiss("a", first)
        failTransport()
        val second = journal.entries.value.getValue("a")
        assertNotEquals(first.id, second.id)
        assertEquals(RuntimeFailureStage.UNKNOWN, second.stage)
    }

    @Test fun sessionSaveEventsCollapseInEitherOrderButNotAcrossExplicitSendAttempts() {
        fun failSubmission(checkpoint: Long = journal.submissionCheckpoint()) = journal.recordDshFailure(
            "a", raw, "session/prompt", stage = RuntimeFailureStage.UNKNOWN, submissionCheckpoint = checkpoint,
        )
        fun failHostEvent() = journal.recordDshFailure("a", raw, "api-session/error")
        val firstSubmission = journal.submissionCheckpoint()
        failHostEvent()
        val first = journal.entries.value.getValue("a")
        failSubmission(firstSubmission)
        assertEquals(first, journal.entries.value["a"])

        failSubmission()
        val second = journal.entries.value.getValue("a")
        assertNotEquals(first.id, second.id)
        assertEquals(RuntimeFailureStage.SAVE, second.stage)
        failHostEvent()
        apply("""{"type":"event","event":$end}""")
        assertEquals(second, journal.entries.value["a"])
    }

    @Test fun oldAsyncFailureDoesNotSuppressALaterExplicitSaveFailure() {
        journal.recordDshFailure("a", raw, "api-session/error")
        val first = journal.entries.value.getValue("a")
        val checkpoint = journal.submissionCheckpoint()
        journal.recordDshFailure("a", raw, "session/prompt", submissionCheckpoint = checkpoint)
        val second = journal.entries.value.getValue("a")
        assertEquals(RuntimeFailureStage.SAVE, second.stage)
        assertNotEquals(first.id, second.id)
    }
}
