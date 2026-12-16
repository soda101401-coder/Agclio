package ai.antigem.data.agent.codex

import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.agent.acp.acpBackgroundTerminal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexBackgroundEvidenceTest {
    private fun obj(json: String) = Json.parseToJsonElement(json) as JsonObject
    private val thread = "local-thread"
    private val key = backgroundTurnKey(thread, "original")

    @Test fun neverUsesTheLatestTurnInPlaceOfTheOriginal() {
        val completed = obj("""{"data":[{"id":"newer","status":"completed"}]}""")
        assertNull(codexBackgroundEvidence(thread, key, null, completed))
        assertNull(codexBackgroundEvidence("other-thread", key, null,
            obj("""{"data":[{"id":"original","status":"completed"}]}""")))
        assertEquals(BackgroundTurnPhase.INTERRUPTED, codexBackgroundEvidence(thread, key, null,
            obj("""{"data":[{"id":"newer","status":"completed"},{"id":"original","status":"interrupted"}]}""")))
        assertNull(codexBackgroundEvidence(thread, key, null,
            obj("""{"data":[{"id":"original","status":"completed"},{"id":"original","status":"failed"}]}""")))
    }

    @Test fun persistedInProgressIsNotProofOfALiveTurn() {
        val turns = obj("""{"data":[{"id":"original","status":"inProgress"}]}""")
        assertNull(codexBackgroundEvidence(thread, key, obj("""{"type":"notLoaded"}"""), turns))
        assertNull(codexBackgroundEvidence(thread, key, obj("""{"type":"idle"}"""), turns))
        assertNull(codexBackgroundEvidence(thread, key, obj("""{"type":"active"}"""),
            obj("""{"data":[{"id":"newer","status":"inProgress"},{"id":"original","status":"inProgress"}]}""")))
        assertEquals(BackgroundTurnPhase.NATIVE_WAITING, codexBackgroundEvidence(thread, key,
            obj("""{"type":"active","activeFlags":["waitingOnApproval"]}"""), turns))
        assertEquals(BackgroundTurnPhase.NATIVE_RUNNING, codexBackgroundEvidence(thread, key,
            obj("""{"type":"active","activeFlags":[]}"""), turns))
    }

    @Test fun acpNeedsAnActualPromptReceipt() {
        assertNull(acpBackgroundTerminal(null))
        assertNull(acpBackgroundTerminal("a_vendored_unknown_value"))
        assertEquals(BackgroundTurnPhase.COMPLETED, acpBackgroundTerminal("end_turn"))
        assertEquals(BackgroundTurnPhase.INTERRUPTED, acpBackgroundTerminal("cancelled"))
    }
}
