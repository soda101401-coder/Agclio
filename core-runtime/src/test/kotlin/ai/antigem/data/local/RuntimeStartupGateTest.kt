package ai.antigem.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

class RuntimeStartupGateTest {
    @Test
    fun slowOrFailedEnvironmentDoesNotBlockAnotherGate() = runBlocking {
        withTimeout(5_000L) {
            val slow = RuntimeStartupGate()
            val independent = RuntimeStartupGate()
            val release = CompletableDeferred<Unit>()
            val failure = IllegalStateException("startup failed")
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { slow.start(false) { release.await(); throw failure } }
            }
            check(!first.isCompleted)
            check(independent.start(false) { "ready" } == "ready")
            release.complete(Unit)
            check(first.await().exceptionOrNull() === failure)
            check(independent.start(false) { "still ready" } == "still ready")
        }
    }

    @Test
    fun queuedCallersShareFailureButLaterRequestCanRetry() = runBlocking {
        withTimeout(5_000L) {
            val gate = RuntimeStartupGate()
            val release = CompletableDeferred<Unit>()
            val failure = IllegalStateException("missing CLI")
            var attempts = 0
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    gate.start(false) {
                        attempts++
                        release.await()
                        throw failure
                    }
                }
            }
            val queued = List(3) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { gate.start(false) { attempts++; "unexpected retry" } }
                }
            }
            check(attempts == 1)
            check(queued.none { it.isCompleted })
            release.complete(Unit)
            check(first.await().exceptionOrNull() === failure)
            queued.forEach { check(it.await().exceptionOrNull() === failure) }
            check(attempts == 1)
            check(gate.start(false) { attempts++; "recovered" } == "recovered")
            check(attempts == 2)
        }
    }

    @Test
    fun explicitRestartQueuedBehindFailureStillRuns() = runBlocking {
        withTimeout(5_000L) {
            val gate = RuntimeStartupGate()
            val release = CompletableDeferred<Unit>()
            val failure = IllegalStateException("startup failed")
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { gate.start(false) { release.await(); throw failure } }
            }
            val restart = async(start = CoroutineStart.UNDISPATCHED) {
                gate.start(true) { "restarted" }
            }
            check(!restart.isCompleted)
            release.complete(Unit)
            check(first.await().exceptionOrNull() === failure)
            check(restart.await() == "restarted")
        }
    }

    @Test
    fun cancelledStartupReleasesGateForQueuedCaller() = runBlocking {
        withTimeout(5_000L) {
            val gate = RuntimeStartupGate()
            val blocked = CompletableDeferred<Unit>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.start(false) { blocked.await() }
            }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                gate.start(false) { "ready" }
            }
            check(!queued.isCompleted)
            first.cancelAndJoin()
            check(queued.await() == "ready")
            check(gate.start(false) { "ready again" } == "ready again")
        }
    }
}
