package com.agclio.data.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class NativeInventoryStreamRecoveryTest {
    @Test fun normalEofAndFailureRecoverOnlyAfterNativeReady() = runBlocking {
        var opens = 0
        var catchups = 0
        val waits = mutableListOf<Int>()
        val result = recoverNativeInventoryStream(
            current = { true },
            connect = {
                when (++opens) {
                    1 -> flowOf(NativeInventorySignal.Ready, NativeInventorySignal.Invalidated("before"))
                    2 -> flow { throw IOException("network dropped before ready") }
                    else -> flowOf(NativeInventorySignal.Ready, NativeInventorySignal.Ready,
                        NativeInventorySignal.Invalidated("after"), NativeInventorySignal.Stop)
                }
            },
            resync = { catchups++; "catchup" },
            backoff = { waits += it },
        ).toList()
        assertEquals(listOf("catchup","before","catchup","after"), result)
        assertEquals(3, opens)
        assertEquals(2, catchups)
        assertEquals(listOf(0,1), waits)
    }

    @Test fun ownerChangeDuringBackoffAndNativeStopDoNotOpenAgain() = runBlocking {
        var current = true
        var opens = 0
        val result = recoverNativeInventoryStream<String>(
            current={current},
            connect={ opens++; flowOf(NativeInventorySignal.Ready) },
            resync={"initial"},
            backoff={current=false},
        ).toList()
        assertEquals(listOf("initial"),result)
        assertEquals(1,opens)
        val stopped = recoverNativeInventoryStream<String>(
            current={true},
            connect={ opens++; flowOf(NativeInventorySignal.Stop) },
            resync={error("provider stopped")},
            backoff={error("provider stopped must not reconnect")},
        ).toList()
        assertEquals(emptyList<String>(),stopped)
        assertEquals(2,opens)
    }

    @Test fun downstreamCancellationDoesNotRetry() = runBlocking {
        var opens = 0
        val source = recoverNativeInventoryStream(
            current={true},
            connect={opens++;flowOf(NativeInventorySignal.Ready,NativeInventorySignal.Invalidated("one"))},
            resync={"catchup"},
            backoff={error("closed collector must not reconnect")},
        )
        assertEquals(listOf("catchup"),source.take(1).toList())
        assertEquals(1,opens)
    }

    @Test fun busyWindowCoalescesOnlyMatchingEventsAndKeepsLatest() = runBlocking {
        val waiting=CompletableDeferred<Unit>()
        val queued=CompletableDeferred<Unit>()
        val idle=CompletableDeferred<Unit>()
        val consumed=CompletableDeferred<String>()
        val source=flow {
            emit("first")
            waiting.await()
            emit("latest")
            emit("foreign")
            queued.complete(Unit)
            awaitCancellation()
        }
        val job=launch {
            source.collectConflatedInventoryChanges(
                matches={it!="foreign"},
                awaitIdle={waiting.complete(Unit);idle.await()},
                consume={consumed.complete(it)},
            )
        }
        queued.await()
        check(!consumed.isCompleted)
        idle.complete(Unit)
        assertEquals("latest",consumed.await())
        job.cancelAndJoin()
    }

    @Test fun leavingWhileBusyCancelsSourceAndPendingRead()=runBlocking {
        val waiting=CompletableDeferred<Unit>()
        val sourceClosed=CompletableDeferred<Unit>()
        val source=flow {
            try { emit("ready");awaitCancellation() }
            finally { sourceClosed.complete(Unit) }
        }
        val job=launch {
            source.collectConflatedInventoryChanges(
                matches={true},
                awaitIdle={waiting.complete(Unit);awaitCancellation()},
                consume={error("closed page must not read")},
            )
        }
        waiting.await()
        job.cancelAndJoin();sourceClosed.await()
    }
}
