package com.agclio.data.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeOutboxPresenceProbeTest {
    @Test fun onlyLatestFocusCanUseDiskPresenceAndRepeatedRequestsCoalesce() = runBlocking {
        withTimeout(5_000) {
            data class Owner(val conversation: String, val nativeFocus: Any, val runtime: String, val epoch: Long)
            val reads = Channel<CompletableDeferred<Boolean>>(Channel.UNLIMITED)
            val published = mutableListOf<Owner>()
            val probe = NativeOutboxPresenceProbe<Owner>(this, scan = {
                val result = CompletableDeferred<Boolean>()
                reads.send(result)
                result.await()
            }, onPresent = { published.add(it) })
            val a = Owner("A", Any(), "runtime", 1)
            probe.request(a)
            val first = reads.receive()
            repeat(20) { probe.request(a) }
            probe.clear()
            probe.request(Owner("B", Any(), "runtime", 1))
            val freshA = Owner("A", Any(), "runtime", 2)
            probe.clear()
            probe.request(freshA)
            first.complete(true)
            val second = reads.receive()
            assertTrue(published.isEmpty())
            repeat(20) { probe.request(freshA) }
            second.complete(true)
            yield()
            assertEquals(listOf(freshA), published)
            assertTrue(reads.tryReceive().isFailure)
        }
    }

    @Test fun clearInvalidatesEvenAnIdenticalSubsequentOwnerAndEmptyDiskDoesNotPublish() = runBlocking {
        withTimeout(5_000) {
            val reads = Channel<CompletableDeferred<Boolean>>(Channel.UNLIMITED)
            val published = mutableListOf<String>()
            val probe = NativeOutboxPresenceProbe<String>(this, scan = {
                val result = CompletableDeferred<Boolean>(); reads.send(result); result.await()
            }, onPresent = { published.add(it) })
            probe.request("A")
            val first = reads.receive()
            probe.clear()
            probe.request("A")
            first.complete(true)
            val second = reads.receive()
            assertTrue(published.isEmpty())
            second.complete(false)
            yield()
            assertTrue(published.isEmpty())
        }
    }
}
