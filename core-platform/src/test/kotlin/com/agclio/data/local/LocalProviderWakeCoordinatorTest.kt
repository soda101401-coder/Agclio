package com.agclio.data.local

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalProviderWakeCoordinatorTest {

    @Before
    fun setUp() {
        LocalProviderWakeCoordinator.resetForTests()
    }

    @Test
    fun onlyRuntimeWideRequestsMayShareWakeReceipts() {
        fun prepare(provider: String, intent: JSONObject = JSONObject()) = JSONObject()
            .put("kind", "prepare")
            .put("provider", provider)
            .put("profile", "default")
            .put("runtimeId", "app:linux:debian")
            .put("intent", intent)

        assertTrue(isRuntimeWidePrepare(prepare("codex")))
        assertTrue(isRuntimeWidePrepare(prepare("opencode").put("conversationId", JSONObject.NULL)))
        assertFalse(isRuntimeWidePrepare(prepare("claude").put("conversationId", "session-one")))
        assertFalse(isRuntimeWidePrepare(prepare("acp", JSONObject().put("providerId", "provider:one").put("cwd", "/work/a"))))
        assertFalse(isRuntimeWidePrepare(prepare("acp", JSONObject().put("providerId", "provider:two").put("cwd", "/work/b"))))
        assertFalse(isRuntimeWidePrepare(prepare("acp", JSONObject().put("providerId", "provider:one")).put("conversationId", "session-two")))
        assertFalse(isRuntimeWidePrepare(prepare("codex").put("kind", "authStatus")))
    }

    @Test
    fun concurrentWakesForSameProviderCoalesceIntoSingleLaunch() = runBlocking {
        val launches = AtomicInteger(0)
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "codex")

        val results = listOf(1, 2, 3).map {
            async {
                LocalProviderWakeCoordinator.ensureReadyInternal(key = key) {
                    launches.incrementAndGet()
                    delay(80)
                    "gen-42"
                }
            }
        }.awaitAll()

        assertEquals(1, launches.get())
        assertEquals(listOf("gen-42", "gen-42", "gen-42"), results)
    }

    @Test
    fun transientFailureRetriesOnceAndSucceeds() = runBlocking {
        val attempts = AtomicInteger(0)
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "opencode")

        val result = LocalProviderWakeCoordinator.ensureReadyInternal(
            key = key,
            transientDelayMs = 10L,
        ) {
            if (attempts.incrementAndGet() == 1) {
                throw IllegalStateException("stale socket")
            }
            "ready"
        }

        assertEquals(2, attempts.get())
        assertEquals("ready", result)
    }

    @Test
    fun repeatedFailuresDoNotBlockLaterLaunchOrAnotherOwner() = runBlocking {
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "agy")
        val calls = AtomicInteger(0)
        repeat(3) {
            val failure = runCatching {
                LocalProviderWakeCoordinator.ensureReadyInternal(key = key, transientDelayMs = 1L) {
                    calls.incrementAndGet()
                    throw IllegalStateException("offline")
                }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals("offline", failure?.message)
        }
        assertEquals(6, calls.get())
        val anotherOwner = key.copy(profile = "another", runtimeId = "app:linux:ubuntu")
        assertEquals("other-ready", LocalProviderWakeCoordinator.ensureReadyInternal(anotherOwner) { "other-ready" })
        assertEquals("recovered", LocalProviderWakeCoordinator.ensureReadyInternal(key) { "recovered" })
    }

    @Test
    fun immediatelyFailedFlightDoesNotLeaveAStaleDeferred() = runBlocking {
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "codex")
        repeat(50) {
            val failed = runCatching {
                LocalProviderWakeCoordinator.ensureReadyInternal(key, stillValid = { false }) {
                    throw IllegalStateException("fast-failure")
                }
            }
            assertEquals("fast-failure", failed.exceptionOrNull()?.message)
            val recovered = LocalProviderWakeCoordinator.ensureReadyInternal(key) { "ready-$it" }
            assertEquals("ready-$it", recovered)
        }
    }

    @Test fun losingVisibleOwnerAfterFirstFailureDoesNotRetry() = runBlocking {
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "codex")
        var current = true
        val calls = AtomicInteger()
        val failure = runCatching {
            LocalProviderWakeCoordinator.ensureReadyInternal(key, stillValid = { current }, transientDelayMs = 1L) {
                calls.incrementAndGet()
                current = false
                throw IllegalStateException("owner moved")
            }
        }.exceptionOrNull()
        assertEquals("owner moved", failure?.message)
        assertEquals(1, calls.get())
        assertEquals("ready", LocalProviderWakeCoordinator.ensureReadyInternal(key) { "ready" })
    }

    @Test fun losingSpeculativeFocusDoesNotCancelAJoinedRealPrepare() = runBlocking {
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "codex")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val attempts = AtomicInteger()
        val focus = async {
            LocalProviderWakeCoordinator.ensureReadyInternal(key, stillValid = { current.get() }, transientDelayMs = 1L) {
                if (attempts.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    release.await()
                    throw IllegalStateException("transient")
                }
                "ready"
            }
        }
        entered.await()
        // Register the real waiter before the first launcher fails.
        val real = async(start = CoroutineStart.UNDISPATCHED) {
            LocalProviderWakeCoordinator.ensureReadyInternal<String>(key, stillValid = { true }) { error("duplicate launch") }
        }
        current.set(false)
        release.complete(Unit)
        assertEquals("ready", focus.await())
        assertEquals("ready", real.await())
        assertEquals(2, attempts.get())
    }

}
