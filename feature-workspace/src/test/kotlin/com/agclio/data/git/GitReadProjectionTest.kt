package com.agclio.data.git

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.Assert.*
import org.junit.Test

class GitReadProjectionTest {
    @Test fun sameOwnerRetainsSnapshotWhileRefreshRunsAndOnReadError() = runBlocking {
        val projection = GitReadProjection<String, String>(this)
        assertTrue(projection.states.value.isEmpty())
        projection.refresh("workspace") { Result.success("old") }
        val waiting = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val refresh = async {
            projection.refresh("workspace") {
                entered.complete(Unit)
                waiting.await()
                Result.success("new")
            }
        }
        entered.await()
        assertEquals(GitReadState("old", refreshing = true), projection.states.value["workspace"])
        waiting.complete(Unit)
        refresh.await()
        assertEquals(GitReadState("new"), projection.states.value["workspace"])
        val error = IllegalStateException("read failed")
        projection.refresh("workspace") { Result.failure(error) }
        assertEquals(GitReadState("new", error = error), projection.states.value["workspace"])
    }

    @Test fun concurrentReadsShareOneRequestAndDifferentOwnersStaySeparate() = runBlocking {
        val projection = GitReadProjection<GitProjectionOwner, String>(this)
        val a = GitProjectionOwner("scope", "runtime", "a")
        val b = a.copy(path = "b")
        val entered = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        var reads = 0
        val first = async {
            projection.refresh(a) {
                reads++
                entered.complete(Unit)
                waiting.await()
                Result.success("a result")
            }
        }
        entered.await()
        val second = async { projection.refresh(a) { reads++; Result.success("duplicate") } }
        yield()
        assertEquals(1, reads)
        assertNull(projection.states.value[b])
        projection.refresh(b) { Result.success("b result") }
        waiting.complete(Unit)
        assertEquals("a result", first.await().getOrThrow())
        assertEquals("a result", second.await().getOrThrow())
        assertEquals("b result", projection.states.value[b]?.snapshot)
    }

    @Test fun leavingAViewDoesNotCancelSharedReadAndMutationRefreshSupersedesOldRequest() = runBlocking {
        val projection = GitReadProjection<String, String>(this)
        val entered = CompletableDeferred<Unit>()
        lateinit var resumeOld: Continuation<Unit>
        val caller = async {
            projection.refresh("workspace") {
                suspendCoroutine<Unit> { continuation ->
                    resumeOld = continuation
                    entered.complete(Unit)
                }
                Result.success("old")
            }
        }
        entered.await()
        caller.cancelAndJoin()
        assertTrue(projection.states.value["workspace"]?.refreshing == true)
        projection.refresh("workspace", force = true) { Result.success("receipt refresh") }
        resumeOld.resume(Unit)
        yield()
        assertEquals(GitReadState("receipt refresh"), projection.states.value["workspace"])
    }
}
