package ai.antigem.data.session

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class TurnOutboxTest {
    private fun fixture(block:(TurnOutbox,java.io.File,QueuedNativeTurn)->Unit) {
        val root=Files.createTempDirectory("native-outbox-test").toFile()
        val key=SessionKey("work",ProviderId.CODEX,"thread")
        val row=QueuedNativeTurn("intent-1",key,outboxDigest(listOf("host","work","codex","thread")),"runtime-a",
            buildJsonObject{put("command","send");put("provider",key.provider.wire);put("conversationId",key.conversationId);put("clientTxnId","intent-1");put("input","test text");put("model","frozen")},createdAtMs=1,displayText="test text")
        try{block(TurnOutbox(root),root,row)}finally{root.deleteRecursively()}
    }
    @Test fun persistsIntentAndScopeThroughAppRestart()=fixture{store,root,row->
        store.insert(row)
        val restarted=TurnOutbox(root); restarted.recoverInterrupted()
        assertEquals(listOf(row.summary()),restarted.list(row.key,row.routeDigest))
        assertTrue(restarted.list(row.key.copy(profile="other"),row.routeDigest).isEmpty())
        assertTrue(restarted.list(row.key.copy(provider=ProviderId.CLAUDE),row.routeDigest).isEmpty())
        assertTrue(restarted.list(row.key.copy(conversationId="other"),row.routeDigest).isEmpty())
        assertTrue(restarted.list(row.key,outboxDigest(listOf("endpoint changed"))).isEmpty())
        assertEquals(row,restarted.insert(row.copy(createdAtMs=2)))
        assertTrue(runCatching{restarted.insert(row.copy(body=buildJsonObject{put("input","different")}))}.isFailure)
    }
    @Test fun interruptedDeliveryIsUnknownAndCannotRetryOrDelete()=fixture{store,root,row->
        store.insert(row);assertNotNull(store.claim(row.intentId,row.key,row.routeDigest))
        val restarted=TurnOutbox(root);restarted.recoverInterrupted()
        val unknown=restarted.find(row.intentId,row.key,row.routeDigest)!!
        assertEquals(OutboxPhase.UNKNOWN,unknown.phase)
        assertNull(restarted.claim(row.intentId,row.key,row.routeDigest))
        assertNull(restarted.transition(unknown,OutboxPhase.PENDING))
        assertFalse(restarted.remove(unknown))
        assertEquals(OutboxPhase.ACCEPTED,restarted.transition(unknown,OutboxPhase.ACCEPTED)?.phase)
    }
    @Test fun concurrentClaimOnlyOneWinsAndConfirmedRejectionAllowsRetry()=fixture{store,root,row->
        store.insert(row)
        val pool=Executors.newFixedThreadPool(8)
        val claims=try{pool.invokeAll(List(32){Callable{TurnOutbox(root).claim(row.intentId,row.key,row.routeDigest)}}).map{it.get()}.filterNotNull()}finally{pool.shutdownNow()}
        assertEquals(1,claims.size)
        val rejected=store.transition(claims.single(),OutboxPhase.REJECTED)!!
        assertNotNull(store.transition(rejected,OutboxPhase.PENDING))
        assertNotNull(store.claim(row.intentId,row.key,row.routeDigest))
    }
    @Test fun totalBudgetRejectsNewIntentButKeepsOldAndAllowsStateTransition()=fixture{_,root,row->
        val store=TurnOutbox(root,maxTotalBytes=32*1024L)
        val first=row.copy(body=kotlinx.serialization.json.JsonObject(row.body+("input" to kotlinx.serialization.json.JsonPrimitive("x".repeat(20*1024)))))
        store.insert(first)
        assertTrue(runCatching{store.insert(first.copy(intentId="intent-2",body=kotlinx.serialization.json.JsonObject(first.body+("clientTxnId" to kotlinx.serialization.json.JsonPrimitive("intent-2")))))}.isFailure)
        assertEquals(listOf(first.summary()),store.list(first.key,first.routeDigest))
        val claim=store.claim(first.intentId,first.key,first.routeDigest)!!
        assertNotNull(store.transition(claim,OutboxPhase.UNKNOWN))
        assertEquals(OutboxPhase.UNKNOWN,store.list(first.key,first.routeDigest).single().phase)
    }
    @Test fun interruptedEditorTransferCannotDispatchOrRetarget()=fixture{store,root,row->
        val queued=row.copy(awaitingEditorTransfer=true,resourceTxn="outbox-intent-1",
            resourceKeys=listOf("app-blob:fixture"),attachmentCount=1)
        store.insert(queued)
        val reopened=TurnOutbox(root);reopened.recoverInterrupted()
        assertTrue(reopened.list(row.key,row.routeDigest).single().awaitingEditorTransfer)
        assertNull(reopened.claim(row.intentId,row.key,row.routeDigest))
        assertFalse(reopened.acknowledgeEditorTransfer(row.intentId,row.key.copy(profile="other"),row.routeDigest))
        assertFalse(reopened.acknowledgeEditorTransfer(row.intentId,row.key,outboxDigest(listOf("other host"))))
        assertTrue(reopened.acknowledgeEditorTransfer(row.intentId,row.key,row.routeDigest))
        assertTrue(reopened.acknowledgeEditorTransfer(row.intentId,row.key,row.routeDigest))
        val claimed=reopened.claim(row.intentId,row.key,row.routeDigest)!!
        assertFalse(claimed.awaitingEditorTransfer)
        assertEquals(queued.resourceKeys,claimed.resourceKeys)
        assertNull(reopened.claim(row.intentId,row.key,row.routeDigest))
    }
    @Test fun acceptedBodyIsCompactedButPhysicalOwnerKeysRemain()=fixture{store,root,row->
        val held=row.copy(resourceTxn="outbox-intent-1",resourceKeys=listOf("app-blob:fixture"),attachmentCount=1)
        store.insert(held)
        val claimed=store.claim(held.intentId,held.key,held.routeDigest)!!
        val accepted=store.transition(claimed,OutboxPhase.ACCEPTED,"Awaiting file owner")!!
        assertTrue(accepted.body.isEmpty())
        assertEquals(listOf("app-blob:fixture"),accepted.resourceKeys)
        assertEquals(1,TurnOutbox(root).list(held.key,held.routeDigest).single().attachmentCount)
        assertNull(store.claim(held.intentId,held.key,held.routeDigest))
    }
}
