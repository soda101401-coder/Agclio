package com.agclio.data.session

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class TurnOutboxTest {
    private fun fixture(block:(TurnOutbox,java.io.File,QueuedNativeTurn)->Unit) {
        val root=File(ApplicationProvider.getApplicationContext<Context>().cacheDir,"native-outbox-test-${java.util.UUID.randomUUID()}")
        check(root.mkdirs())
        val key=SessionKey("work",ProviderId.CODEX,"thread")
        val row=QueuedNativeTurn("intent-1",key,outboxDigest(listOf("host","work","codex","thread")),"runtime-a",
            buildJsonObject{put("command","send");put("provider",key.provider.wire);put("conversationId",key.conversationId);put("clientTxnId","intent-1");put("input","test text");put("model","frozen")},createdAtMs=1,displayText="test text")
        try{TurnOutbox(root).use { block(it,root,row) }}finally{root.deleteRecursively()}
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
        restarted.close()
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
        restarted.close()
    }
    @Test fun concurrentClaimOnlyOneWinsAndConfirmedRejectionAllowsRetry()=fixture{store,root,row->
        store.insert(row)
        val pool=Executors.newFixedThreadPool(8)
        val claims=try{pool.invokeAll(List(32){Callable{TurnOutbox(root).use { it.claim(row.intentId,row.key,row.routeDigest) }}}).map{it.get()}.filterNotNull()}finally{pool.shutdownNow()}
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
        store.close()
    }
    @Test fun interruptedEditorTransferCannotDispatchOrRetarget()=fixture{store,root,row->
        val queued=row.copy(awaitingEditorTransfer=true,resourceTxn="outbox-intent-1",
            resourceKeys=listOf("app-blob:fixture"),attachmentCount=1)
        store.insert(queued)
        val reopened=TurnOutbox(root);reopened.recoverInterrupted()
        assertTrue(reopened.list(row.key,row.routeDigest).single().awaitingEditorTransfer)
        assertNull(reopened.claim(row.intentId,row.key,row.routeDigest))
        reopened.close()
        assertFalse(reopened.acknowledgeEditorTransfer(row.intentId,row.key.copy(profile="other"),row.routeDigest))
        assertFalse(reopened.acknowledgeEditorTransfer(row.intentId,row.key,outboxDigest(listOf("other host"))))
        assertTrue(reopened.acknowledgeEditorTransfer(row.intentId,row.key,row.routeDigest))
        assertTrue(reopened.acknowledgeEditorTransfer(row.intentId,row.key,row.routeDigest))
        val claimed=reopened.claim(row.intentId,row.key,row.routeDigest)!!
        assertFalse(claimed.awaitingEditorTransfer)
        assertEquals(queued.resourceKeys,claimed.resourceKeys)
        assertNull(reopened.claim(row.intentId,row.key,row.routeDigest))
        reopened.close()
    }
    @Test fun staleAttemptCannotSettleNewClaim()=fixture{store,root,row->
        store.insert(row)
        val first=store.claim(row.intentId,row.key,row.routeDigest)!!
        assertNotNull(store.transition(first,OutboxPhase.PENDING))
        val second=store.claim(row.intentId,row.key,row.routeDigest)!!
        assertNull(store.transition(first,OutboxPhase.ACCEPTED))
        assertNotNull(store.transition(second,OutboxPhase.ACCEPTED))
    }
    @Test fun legacyInterruptedLargeBodyMigratesOnceWithoutResurrection()=fixture{store,root,row->
        val large=row.copy(body=kotlinx.serialization.json.JsonObject(row.body+("input" to kotlinx.serialization.json.JsonPrimitive("x".repeat(2*1024*1024+1)))),phase=OutboxPhase.DISPATCHING)
        val legacy=java.io.File(root,"intent-1.json")
        legacy.writeText(SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(),large))
        store.recoverInterrupted()
        val unknown=store.find(row.intentId,row.key,row.routeDigest)!!
        assertEquals(OutboxPhase.UNKNOWN,unknown.phase)
        assertEquals(large.body,unknown.body)
        assertFalse(legacy.exists())
        val accepted=store.transition(unknown,OutboxPhase.ACCEPTED)!!
        assertTrue(store.remove(accepted))
        legacy.writeText(SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(),large))
        val reopened=TurnOutbox(root);reopened.recoverInterrupted()
        assertTrue(reopened.list(row.key,row.routeDigest).isEmpty())
        reopened.close()
    }
    @Test fun missingDatabaseAfterCutoverNeverReimportsLegacy()=fixture{store,root,row->
        store.insert(row)
        store.close()
        java.io.File(root,"outbox.sqlite3").delete()
        java.io.File(root,"intent-1.json").writeText(SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(),row))
        assertTrue(TurnOutbox.hasRows(root))
        assertTrue(runCatching { TurnOutbox(root).use { it.list(row.key,row.routeDigest) } }.isFailure)
    }
    @Test fun missingTableAfterCutoverFailsClosed()=fixture{store,root,row->
        store.insert(row)
        store.close()
        SQLiteDatabase.openDatabase(java.io.File(root,"outbox.sqlite3"),SQLiteDatabase.OpenParams.Builder().build()).use {
            it.execSQL("DROP TABLE outbox_rows")
        }
        assertTrue(TurnOutbox.hasRows(root))
        assertTrue(runCatching { TurnOutbox(root).use { it.list(row.key,row.routeDigest) } }.isFailure)
    }
    @Test fun invalidLegacyRollsBackTheEntireMigration()=fixture{store,root,row->
        val legacy=java.io.File(root,"intent-1.json").apply{writeText(SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(),row))}
        val broken=java.io.File(root,"intent-2.json").apply{writeText("{")}
        assertTrue(runCatching { store.recoverInterrupted() }.isFailure)
        assertTrue(legacy.exists())
        assertFalse(java.io.File(root,"sqlite-ready").exists())
        assertTrue(broken.delete())
        store.recoverInterrupted()
        assertEquals(row,store.find(row.intentId,row.key,row.routeDigest))
    }
    @Test fun metadataListDoesNotLoadLargeBodyAndClaimFailsOnCorruption()=fixture{store,root,row->
        val large=row.copy(body=kotlinx.serialization.json.JsonObject(row.body+("input" to kotlinx.serialization.json.JsonPrimitive("x".repeat(2*1024*1024+1)))))
        store.insert(large)
        store.close()
        SQLiteDatabase.openDatabase(java.io.File(root,"outbox.sqlite3"),SQLiteDatabase.OpenParams.Builder().build()).use {
            it.execSQL("DELETE FROM outbox_chunks WHERE part=1 AND ordinal=1")
        }
        TurnOutbox(root).use {
            assertEquals(listOf(large.summary()),it.list(row.key,row.routeDigest))
            assertEquals(large.summary(),it.next(row.key,row.routeDigest))
            assertTrue(runCatching { it.claim(row.intentId,row.key,row.routeDigest) }.isFailure)
            assertEquals(OutboxPhase.PENDING,it.list(row.key,row.routeDigest).single().phase)
        }
    }
    @Test fun presenceDoesNotCreateStorageAndTracksCommittedRows()=fixture{store,root,row->
        assertFalse(TurnOutbox.hasRows(root))
        assertFalse(File(root,"outbox.sqlite3").exists())
        store.insert(row)
        assertTrue(TurnOutbox.hasRows(root))
        assertEquals(row.summary(),store.next(row.key,row.routeDigest))
        val accepted=store.transition(store.claim(row.intentId,row.key,row.routeDigest)!!,OutboxPhase.ACCEPTED)!!
        assertTrue(store.remove(accepted))
        assertFalse(TurnOutbox.hasRows(root))
    }
    @Test fun interruptedCutoverWithCommittedDatabaseNeverReimports()=fixture{store,root,row->
        store.insert(row)
        val claim=store.claim(row.intentId,row.key,row.routeDigest)!!
        assertNotNull(store.transition(claim,OutboxPhase.UNKNOWN))
        store.close()
        assertTrue(File(root,"sqlite-ready").delete())
        File(root,"intent-1.json").writeText(SessionRuntimeJson.encodeToString(QueuedNativeTurn.serializer(),row))
        TurnOutbox(root).use { reopened ->
            reopened.recoverInterrupted()
            val unknown=reopened.find(row.intentId,row.key,row.routeDigest)!!
            assertEquals(OutboxPhase.UNKNOWN,unknown.phase)
            assertTrue(File(root,"sqlite-ready").exists())
            assertNull(reopened.claim(row.intentId,row.key,row.routeDigest))
        }
    }
    @Test fun acceptedBodyIsCompactedButPhysicalOwnerKeysRemain()=fixture{store,root,row->
        val held=row.copy(resourceTxn="outbox-intent-1",resourceKeys=listOf("app-blob:fixture"),attachmentCount=1)
        store.insert(held)
        val claimed=store.claim(held.intentId,held.key,held.routeDigest)!!
        val accepted=store.transition(claimed,OutboxPhase.ACCEPTED,"Awaiting file owner")!!
        assertTrue(accepted.body.isEmpty())
        assertEquals(listOf("app-blob:fixture"),accepted.resourceKeys)
        assertEquals(1,TurnOutbox(root).use { it.list(held.key,held.routeDigest).single().attachmentCount })
        assertNull(store.claim(held.intentId,held.key,held.routeDigest))
    }
}
