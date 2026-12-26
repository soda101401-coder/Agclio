package ai.antigem.data.local

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class LocalProviderWakeCoordinatorTest {

    @Before
    fun setUp() {
        LocalProviderWakeCoordinator.resetForTests()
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
    fun repeatedFailuresTripBreakerUntilExplicitBypass() = runBlocking {
        val key = LocalProviderWakeCoordinator.WakeKey("default", "app:linux:debian", "agy")

        // First call fails twice (initial + transient retry = 2 failures recorded).
        try {
            LocalProviderWakeCoordinator.ensureReadyInternal(key = key, transientDelayMs = 1L) {
                throw IllegalStateException("offline-1")
            }
            fail("Expected failure")
        } catch (_: IllegalStateException) {
            // expected
        }

        // Second call records 3rd failure and trips the breaker.
        try {
            LocalProviderWakeCoordinator.ensureReadyInternal(key = key, transientDelayMs = 1L) {
                throw IllegalStateException("offline-2")
            }
            fail("Expected failure")
        } catch (_: IllegalStateException) {
            // expected
        }

        assertTrue(CliLaunchCircuitBreaker.isTripped("agy"))

        // Automatic wake fails fast without invoking launcher.
        val skippedCalls = AtomicInteger(0)
        try {
            LocalProviderWakeCoordinator.ensureReadyInternal(key = key) {
                skippedCalls.incrementAndGet()
                "should-not-run"
            }
            fail("Expected circuit-breaker rejection")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, skippedCalls.get())

        // Explicit user reconnect bypasses and resets the breaker.
        val recovered = LocalProviderWakeCoordinator.ensureReadyInternal(
            key = key,
            allowBypassBreaker = true,
        ) {
            "recovered"
        }
        assertEquals("recovered", recovered)
    }
}
