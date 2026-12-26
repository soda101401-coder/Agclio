package ai.antigem.ui.chat

import ai.antigem.data.session.ApprovalItem
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.domain.model.AgentRunPhase
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPendingRequestsTest {
    @Test fun nativeFormattingCannotKeepANoLongerPendingCardOnAnyProvider() {
        for (provider in ProviderId.entries) {
            val original = ApprovalItem("same-request", "permission", provider.wire)
            val publication = ComposerPendingRequests(SessionKey("a", provider, "thread"), listOf(original))
            assertTrue(publication.samePublication(ComposerPendingRequests(publication.key, listOf(original))))
            assertFalse(publication.samePublication(ComposerPendingRequests(publication.key, listOf(original.copy()))))
            assertFalse(publication.samePublication(ComposerPendingRequests(publication.key.copy(profile = "b"), listOf(original))))
            assertEquals(listOf("same-request"), mapOf(original.requestId to original)
                .onlyPublished(listOf("old-card", "same-request")) { it })
            assertTrue(emptyMap<String, ApprovalItem>().onlyPublished(listOf("same-request")) { it }.isEmpty())
        }
    }

    @Test fun onlyBlockingRustRequestsDetermineWaitingState() {
        val question = ApprovalItem("q", "question", "question")
        val optional = question.copy(payload = buildJsonObject { put("isBlocking", false) })
        val permission = ApprovalItem("p", "permission", "allow")
        val isPermission: (ApprovalItem) -> Boolean = { it.kind == "permission" }
        assertNull(composerRequestPhase(emptyList(), isPermission))
        assertNull(composerRequestPhase(listOf(optional), isPermission))
        assertEquals(AgentRunPhase.WAITING_INPUT, composerRequestPhase(listOf(question), isPermission))
        assertEquals(AgentRunPhase.WAITING_APPROVAL, composerRequestPhase(listOf(question, permission), isPermission))
    }

    @Test fun agyReplyCanBeSentForPendingRequestBeforeTranscriptArrives() {
        val approved = agyComposerApprovalReply(true, "PERMISSION_SCOPE_CONVERSATION", "ignored")
        assertEquals(JsonPrimitive(true), approved["allow"])
        assertEquals(JsonPrimitive("PERMISSION_SCOPE_CONVERSATION"), approved["scope"])
        assertNull(approved["proposedCommandLine"])
        assertNull(approved["userDenyInstruction"])
        val declined = agyComposerApprovalReply(false, "PERMISSION_SCOPE_GLOBAL", "请换一种方式")
        assertEquals(JsonPrimitive(false), declined["allow"])
        assertEquals(JsonPrimitive("请换一种方式"), declined["userDenyInstruction"])
        assertNull(declined["scope"])
    }
}
