package com.agclio.ui.chat

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class PendingComposerInputTest {
    @Test fun durableRecoveryAndReceiptIsolation() {
        val disk = mutableMapOf<String,String>()
        fun reopen() = ChatDraftStore({ disk.toMap() }, { id, raw -> if (raw == null) disk.remove(id) else disk[id] = raw; true })
        val first = reopen()
        val txn = first.stagePending("profile-A/provider/session", "original")
        val empty = TextFieldValue("")
        assertEquals("", first.recoverPending("profile-A/provider/session", empty).text)
        val restored = reopen()
        assertEquals("", restored.recoverPending("profile-B/provider/session", empty).text)
        assertEquals("original", restored.recoverPending("profile-A/provider/session", empty).text)
        val rewritten = restored.stagePending("profile-A/provider/session", "edited explicitly")
        assertFalse(disk.containsKey(txn))
        restored.releasePending(rewritten)
        assertEquals("edited explicitly", reopen().recoverPending("profile-A/provider/session", empty).text)
        restored.bindPending(rewritten, "native-A")
        assertEquals("", reopen().recoverPending("profile-A/provider/session", empty).text)
        assertEquals("edited explicitly", reopen().recoverPending("native-A", empty).text)
        restored.confirmPending(rewritten)
        assertTrue(disk.isEmpty())
    }

    @Test fun offlineTransferCommitsOnlyExactPendingScopeAndRecoversAfterFailure() {
        val disk=mutableMapOf<String,String>()
        var failDelete=false
        fun reopen()=ChatDraftStore({disk.toMap()},{id,raw->
            if(raw==null && failDelete) false else {
                if(raw==null) disk.remove(id) else disk[id]=raw
                true
            }
        })
        val id=reopen().stagePending("owner-A","hello offline")
        val restored=reopen()
        assertEquals("hello offline",restored.recoverPending("owner-A",TextFieldValue("")).text)
        assertEquals(id, restored.stagePending("owner-A","hello offline"))
        restored.releasePending(id)
        assertFalse(restored.transferPendingToOutbox(id,"owner-B"))
        failDelete=true
        assertFalse(restored.transferPendingToOutbox(id,"owner-A"))
        assertEquals("hello offline",reopen().recoverPending("owner-A",TextFieldValue("")).text)
        failDelete=false
        assertTrue(restored.transferPendingToOutbox(id,"owner-A"))
        assertTrue(reopen().transferPendingToOutbox(id,"owner-A"))
        assertEquals("",reopen().recoverPending("owner-A",TextFieldValue("")).text)
    }

    @Test fun optimisticClearPreservesNewTypingAndFencesOldWrites() {
        val store = ChatDraftStore()
        store.save("scope", TextFieldValue("old"))
        val oldVersion = store.versionOf("scope")
        store.settleOptimisticClear("scope", TextFieldValue("new typing"))
        store.saveIfVersionMatches("scope", TextFieldValue("old"), oldVersion)
        assertEquals("new typing", store.get("scope").text)
    }

    @Test fun failedDurabilityNeverAdmitsSubmission() {
        val store = ChatDraftStore(persistPending = { _,_ -> false })
        assertTrue(runCatching { store.stagePending("scope", "must retain editor") }.isFailure)
    }

    @Test fun conversationRestoreIsSilentAndOnlyExactEchoSettlesOriginal() {
        val disk = mutableMapOf<String, String>()
        fun reopen() = ChatDraftStore({ disk.toMap() }, { id, raw ->
            if (raw == null) disk.remove(id) else disk[id] = raw
            true
        })
        val source = reopen()
        val file = com.agclio.domain.model.ChatAttachment(id = "file", name = "video", path = "/fixture/video")
        val confirmed = source.stagePending("profile-A/session", "same", listOf(file))
        assertTrue(source.markDispatching(confirmed, listOf(file)))
        source.unsettlePending(confirmed)
        val unknown = source.stagePending("profile-A/session", "same")
        assertTrue(source.markDispatching(unknown, emptyList()))
        source.unsettlePending(unknown)
        val knownUnsent = source.stagePending("profile-A/session", "editing")
        source.releasePending(knownUnsent)
        val restored = reopen()
        var settlementCalls = 0
        val observed = mutableListOf<String>()
        var nativeEcho: String? = null
        fun restore(scope: String) = restored.restoreUnconfirmedDeliveries(scope, { pending ->
            observed += pending.id
            if (pending.id == confirmed) assertEquals(listOf(file), pending.attachments)
            pending.id == nativeEcho
        }) { id ->
            settlementCalls++
            assertTrue(restored.confirmEchoed(id, scope))
        }
        repeat(2) { restore("profile-A/session"); restore("profile-B/session") }
        assertEquals(0, settlementCalls)
        assertEquals(setOf(confirmed, unknown), observed.toSet())
        assertTrue(disk.keys.containsAll(listOf(confirmed, unknown, knownUnsent)))
        assertEquals("editing", restored.recoverPending("profile-A/session", TextFieldValue("")).text)
        nativeEcho = confirmed
        restore("profile-B/session")
        assertEquals(0, settlementCalls)
        restore("profile-A/session")
        restore("profile-B/session")
        restore("profile-A/session")
        assertEquals(1, settlementCalls)
        assertFalse(disk.containsKey(confirmed))
        assertTrue(disk.containsKey(unknown))
        assertTrue(disk.containsKey(knownUnsent))
    }
}
