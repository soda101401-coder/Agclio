package ai.antigem.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeStartupBehaviorTest {
    @Test fun queuedRequestsShareFailureButNextIndependentRequestCanRetry() = runBlocking {
        val gate = RuntimeStartupGate()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var starts = 0
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                gate.start(false) {
                    starts++
                    entered.complete(Unit)
                    release.await()
                    error("startup failed")
                }
            }
        }
        entered.await()
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { gate.start(false) { starts++; "unexpected retry" } }
        }
        release.complete(Unit)
        assertEquals("startup failed", first.await().exceptionOrNull()?.message)
        assertEquals("startup failed", queued.await().exceptionOrNull()?.message)
        assertEquals(1, starts)
        assertEquals("ready", gate.start(false) { starts++; "ready" })
        assertEquals(2, starts)
    }

    @Test fun startupFeedbackReportsOnlyFixedLabelsAndHandlesFinalUnterminatedLine() {
        val feedback = CliStartupFeedback()
        feedback.drain("unrelated secret-token\nerror while loading shared libraries: private-path".byteInputStream())
        assertEquals("动态加载器或共享库不可用", feedback.summary())
        feedback.drain(("x".repeat(17000) + "permission denied\n").byteInputStream())
        assertEquals("动态加载器或共享库不可用", feedback.summary())
        feedback.drain("lookup private.example: no such host\n".byteInputStream())
        assertEquals("DNS 域名解析失败", feedback.summary())
    }
}
