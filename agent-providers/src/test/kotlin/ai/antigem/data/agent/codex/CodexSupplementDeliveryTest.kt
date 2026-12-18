package ai.antigem.data.agent.codex

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexSupplementDeliveryTest {
    @Test
    fun showsSupplementWhileWaitingAndReplacesItOnlyOnExactEcho() {
        val transcript = CodexTranscript("chat")
        fun users() = transcript.toChatMessages("chat", emptySet(), null).filter { it.role == MessageRole.USER }
        fun echo(id: String, clientId: String) {
            transcript.apply("item/completed", Json.parseToJsonElement(
                """{"turnId":"turn","item":{"id":"$id","type":"userMessage","clientId":"$clientId","content":[{"type":"text","text":"more"}]}}"""
            ).jsonObject)
        }

        echo("original", "initial")
        transcript.addLocalPrompt("request", "more", emptyList(), startsTurn = false)
        val pending = users().last()
        assertTrue(pending.isSupplement)
        assertEquals(SupplementDelivery.SENDING, pending.supplementDelivery)
        echo("different", "another")
        assertEquals(pending.id, users().last().id)
        echo("native", "request")
        assertEquals(listOf("original", "different", "native"), users().map { it.id })
        assertTrue(users().last().isSupplement)
        assertNull(users().last().supplementDelivery)
    }

    @Test
    fun uncertaintyDoesNotDropTheTextAndRequeueNeedsItsNativeId() {
        val transcript = CodexTranscript("chat")
        transcript.addLocalPrompt("request", "preserve this", emptyList(), startsTurn = false)
        fun message() = transcript.toChatMessages("chat", emptySet(), null).single()
        transcript.updateLocalSupplement("request", SupplementDelivery.UNCONFIRMED)
        assertEquals("preserve this", message().content)
        assertEquals(SupplementDelivery.UNCONFIRMED, message().supplementDelivery)
        assertFalse(transcript.reconcileRequeuedSupplements(setOf("request")))
        transcript.updateLocalSupplement("request", SupplementDelivery.REQUEUED)
        assertFalse(transcript.reconcileRequeuedSupplements(setOf("wrong id")))
        assertEquals(SupplementDelivery.REQUEUED, message().supplementDelivery)
        assertTrue(transcript.reconcileRequeuedSupplements(setOf("request")))
        assertTrue(transcript.toChatMessages("chat", emptySet(), null).isEmpty())
    }

    @Test
    fun stopDropsLocalSupplementsButKeepsAnOpeningPrompt() {
        val transcript = CodexTranscript("chat")
        transcript.addLocalPrompt("request", "more", emptyList(), startsTurn = false)
        assertTrue(transcript.dropPendingSupplements())
        assertTrue(transcript.toChatMessages("chat", emptySet(), null).isEmpty())
        transcript.addLocalPrompt("initial", "hello", emptyList(), startsTurn = true)
        assertFalse(transcript.dropPendingSupplements())
        assertEquals(1, transcript.toChatMessages("chat", emptySet(), null).size)
    }
}
