package ai.antigem.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputContractTest {

    @Test
    fun draftStore_debouncedWriteAfterClearIsRejected() {
        val store = ChatDraftStore()
        val key = "conv-1"

        val versionBeforeSend = store.versionOf(key)
        store.save(key, TextFieldValue("hello world", TextRange(11)))
        assertEquals("hello world", store.get(key).text)

        // Send completes and clears draft, bumping the version
        store.clear(key)
        assertEquals("", store.get(key).text)

        // A stale 180ms debounced save captured before clear must NOT resurrect the draft
        val written = store.saveIfVersionMatches(
            conversationId = key,
            value = TextFieldValue("hello world", TextRange(11)),
            expectedVersion = versionBeforeSend
        )
        assertFalse(written)
        assertEquals("", store.get(key).text)

        // Subsequent new typing at the new version saves normally
        val versionAfterClear = store.versionOf(key)
        assertTrue(
            store.saveIfVersionMatches(
                conversationId = key,
                value = TextFieldValue("next message", TextRange(12)),
                expectedVersion = versionAfterClear
            )
        )
        assertEquals("next message", store.get(key).text)
    }

    @Test
    fun draftStore_isolatesConversationsAndHandlesPromoteAndEmptyClear() {
        val store = ChatDraftStore()
        store.save("conv-a", TextFieldValue("draft A"))
        store.save("conv-b", TextFieldValue("draft B"))

        assertEquals("draft A", store.get("conv-a").text)
        assertEquals("draft B", store.get("conv-b").text)

        // Promoting a temporary draft moves it atomically and clears the source key
        store.promote("paseo-draft:1", "paseo-formal:99") // non-existent source is a no-op
        assertEquals("", store.get("paseo-formal:99").text)

        store.save("paseo-draft:1", TextFieldValue("paseo text"))
        val staleDraftVersion = store.versionOf("paseo-draft:1")
        store.promote("paseo-draft:1", "paseo-formal:99")
        assertEquals("", store.get("paseo-draft:1").text)
        assertEquals("paseo text", store.get("paseo-formal:99").text)
        assertFalse(store.saveIfVersionMatches("paseo-draft:1", TextFieldValue("stale"), staleDraftVersion))

        // Saving empty text removes the draft entry cleanly
        store.save("conv-a", TextFieldValue(""))
        assertEquals("", store.get("conv-a").text)
    }

    @Test
    fun sendOriginSnapshot_detectsConversationAgentAndHostSwitches() {
        val origin = SendOriginSnapshot(
            conversationId = "conv-1",
            agentName = "AGY",
            paseo = false,
            hostKey = "false:http://127.0.0.1:8080"
        )
        assertTrue(origin.matchesDestination(origin.copy()))
        assertFalse(origin.matchesDestination(origin.copy(conversationId = "conv-2")))
        assertFalse(origin.matchesDestination(origin.copy(agentName = "CODEX")))
        assertFalse(origin.matchesDestination(origin.copy(paseo = true)))
        assertFalse(origin.matchesDestination(origin.copy(hostKey = "true:https://remote.example")))
        assertFalse(origin.matchesDestination(origin.copy(hostKey = origin.hostKey + ":linux:ubuntu")))
        assertFalse(origin.matchesDestination(origin.copy(workspaceUri = "file:///workspace")))
        assertFalse(origin.matchesDestination(origin.copy(acpProvider = "agy")))
        assertFalse(origin.matchesDestination(origin.copy(cloud = true)))
        assertFalse(origin.matchesDestination(origin.copy(terminalBoundary = 1)))
        assertFalse(origin.matchesDestination(origin.copy(attachmentIds = setOf("new-file"))))
    }

    @Test
    fun submittedDraftPreservesNewEditsAndRejectsEarlierDebouncedWrites() {
        val store = ChatDraftStore()
        val key = "conv-1"
        store.save(key, TextFieldValue("sent"))
        val oldVersion = store.versionOf(key)
        assertFalse(store.finishSubmission(key, "sent", TextFieldValue("next", TextRange(4))))
        assertFalse(store.saveIfVersionMatches(key, TextFieldValue("sent"), oldVersion))
        assertEquals(TextFieldValue("next", TextRange(4)), store.get(key))
        assertTrue(store.finishSubmission(key, "next", TextFieldValue("next", TextRange(4))))
        assertEquals("", store.get(key).text)
    }

    @Test
    fun submittedDraftClearsOriginalWhitespaceButPreservesLaterEdits() {
        val store = ChatDraftStore()
        val raw = "  hello world \n"
        val editor = TextFieldValue(raw, TextRange(raw.length))
        store.save("new", editor)
        assertTrue(store.finishSubmission("new", raw, editor))
        assertEquals("", store.get("new").text)

        val edited = TextFieldValue(raw + "\n")
        assertFalse(store.finishSubmission("new", raw, edited))
        assertEquals(edited, store.get("new"))
        assertEquals(edited, store.restoreFailedSubmission("new", raw.trim(), edited))
    }

    @Test
    fun submittedNewDraftDoesNotEraseAnIdenticalDraftInAnotherChat() {
        val store = ChatDraftStore()
        val draft = TextFieldValue("first message ")
        store.save("new", draft)
        store.save("other", draft)
        assertFalse(store.finishSubmission("new", draft.text, null))
        assertEquals("", store.get("new").text)
        assertEquals(draft, store.get("other"))
    }

    @Test
    fun submittedDraftDoesNotEraseNewerOffscreenDraft() {
        val store = ChatDraftStore()
        store.save("origin", TextFieldValue("next draft"))
        store.save("other", TextFieldValue("other draft"))
        assertFalse(store.finishSubmission("origin", "sent", null))
        assertEquals("next draft", store.get("origin").text)
        assertEquals("other draft", store.get("other").text)
        assertFalse(store.finishSubmission("origin", "next draft", null))
        assertEquals("", store.get("origin").text)
    }

    @Test
    fun failedSubmissionRestoresTextWithoutErasingNewEdits() {
        val store = ChatDraftStore()
        val key = "conv-1"
        val oldVersion = store.versionOf(key)
        assertEquals("unsent", store.restoreFailedSubmission(key, "unsent", TextFieldValue("")).text)
        assertFalse(store.saveIfVersionMatches(key, TextFieldValue(""), oldVersion))
        assertEquals("unsent", store.restoreFailedSubmission(key, "unsent", null).text)
        assertEquals("unsent\n\nnext", store.restoreFailedSubmission(key, "unsent", TextFieldValue("next")).text)
        assertEquals("", store.get("conv-2").text)
    }

    @Test
    fun sendOutcomeContract_onlySubmittedClearsDraft() {
        val store = ChatDraftStore()
        val originKey = "conv-1"
        store.save(originKey, TextFieldValue("pending message"))

        fun applyOutcome(result: SendMessageResult, activeKey: String, editorText: String): String {
            if (result == SendMessageResult.SUBMITTED) {
                store.clear(originKey)
                if (activeKey == originKey && editorText == "pending message") {
                    return ""
                }
            }
            return editorText
        }

        // Rejected or cancelled or still queued -> preserve both draft and editor text
        assertEquals("pending message", applyOutcome(SendMessageResult.REJECTED, originKey, "pending message"))
        assertEquals("pending message", store.get(originKey).text)

        assertEquals("pending message", applyOutcome(SendMessageResult.CANCELLED_ORIGIN_CHANGED, "conv-2", "pending message"))
        assertEquals("pending message", store.get(originKey).text)

        assertEquals("pending message", applyOutcome(SendMessageResult.QUEUED_FOR_UPLOAD, originKey, "pending message"))
        assertEquals("pending message", applyOutcome(SendMessageResult.QUEUED_FOR_CONNECTION, originKey, "pending message"))
        assertEquals("pending message", store.get(originKey).text)

        // Submitted on same conversation -> clears draft and editor
        assertEquals("", applyOutcome(SendMessageResult.SUBMITTED, originKey, "pending message"))
        assertEquals("", store.get(originKey).text)
    }
}
