package com.agclio.data.local

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class GitRuntimeBindingMemoTest {
    @Test fun concurrentRequestsShareOneAcknowledgedBinding() = runBlocking {
        val memo = GitRuntimeBindingMemo()
        var installs = 0
        val observed = (1..20).map {
            async {
                memo.resolve("host-a", "launch-plan-a") {
                    delay(10)
                    "generation-${++installs}"
                }
            }
        }.awaitAll()
        assertEquals(List(20) { "generation-1" }, observed)
        assertEquals(1, installs)
    }

    @Test fun hostOrPlanChangeRebindsAndOldConflictsCannotEvictNewOwner() = runBlocking {
        val memo = GitRuntimeBindingMemo()
        var installs = 0
        suspend fun bind(host: String, plan: String) =
            memo.resolve(host, plan) { "generation-${++installs}" }
        assertEquals("generation-1", bind("host-a", "plan-a"))
        assertEquals("generation-2", bind("host-a", "plan-b"))
        memo.invalidate("host-a", "generation-1")
        assertEquals("generation-2", bind("host-a", "plan-b"))
        assertEquals("generation-3", bind("host-b", "plan-b"))
        memo.invalidate("host-a", "generation-2")
        assertEquals("generation-3", bind("host-b", "plan-b"))
        memo.invalidate("host-b", "generation-3")
        assertEquals("generation-4", bind("host-b", "plan-b"))
    }

    @Test fun lostBindAcknowledgementDoesNotReusePriorPlan() = runBlocking {
        val memo = GitRuntimeBindingMemo()
        assertEquals("generation-1", memo.resolve("host-a", "plan-a") { "generation-1" })
        runCatching {
            memo.resolve("host-a", "plan-b") { error("lost acknowledgement") }
        }
        assertEquals("generation-3", memo.resolve("host-a", "plan-a") { "generation-3" })
    }
}
