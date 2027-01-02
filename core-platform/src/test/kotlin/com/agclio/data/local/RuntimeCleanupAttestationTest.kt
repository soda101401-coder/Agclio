package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RuntimeCleanupAttestationTest {
    private val record = PersistedRuntimeExecution("execution", RuntimeExecutionPhase.EXITED,
        3, 130, "stdio-v1", cleanupConfirmed = true, leaseInactive = true)

    @Test fun highExitCodeDoesNotInvalidateAttestedCleanup() {
        for (code in listOf(0, 1, 127, 128, 130, 137, 143, 255)) {
            assertTrue(record.copy(exitCode = code).confirmsCleanup(record.id, code, true))
        }
    }

    @Test fun ambiguousOrUnattestedExitCannotReleaseEnvironment() {
        val failed = record.copy(phase = RuntimeExecutionPhase.FAILED, exitCode = 125)
        assertTrue(failed.confirmsCleanup(record.id, 125, true))
        assertFalse(failed.copy(cleanupConfirmed = false).confirmsCleanup(record.id, 125, true))
        assertFalse(record.copy(cleanupConfirmed = false).confirmsCleanup(record.id, 130, true))
        assertFalse(record.copy(leaseInactive = false).confirmsCleanup(record.id, 130, true))
        assertFalse(record.copy(revision = 2).confirmsCleanup(record.id, 130, true))
        assertFalse(record.confirmsCleanup("other", 130, true))
        assertFalse(record.confirmsCleanup(record.id, 137, true))
        assertFalse(record.confirmsCleanup(record.id, 130, false))
        assertFalse(record.copy(phase = RuntimeExecutionPhase.CANCELLED).confirmsCleanup(record.id, 130, true))
        assertTrue(record.copy(phase = RuntimeExecutionPhase.CANCELLED, exitCode = 143)
            .confirmsCleanup(record.id, 143, true))
    }

    private class OuterProcess(@Volatile var exit: Int?) : Process() {
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = exitValue()
        override fun exitValue() = exit ?: throw IllegalThreadStateException()
        override fun destroy() { exit = 143 }
    }

    private fun owned(process: OuterProcess, id: String? = record.id, runtime: String = "first") =
        RuntimeExecutionHandle(UUID.randomUUID(), object : RuntimeStdioProcess {
            override val process = process
            override fun terminateTree() = process.destroy()
        }, id, runtime)

    @Test fun concurrentLeaseAndHostConsumersShareOneNativeAttestation() {
        val execution = owned(OuterProcess(130))
        val calls = AtomicInteger()
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondConsumer = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val lease = pool.submit<PersistedRuntimeExecution?> {
                execution.confirmedStdioCompletion(130) { id ->
                    assertEquals(record.id, id)
                    calls.incrementAndGet()
                    firstRead.countDown()
                    assertTrue(release.await(3, TimeUnit.SECONDS))
                    record
                }
            }
            assertTrue(firstRead.await(3, TimeUnit.SECONDS))
            val host = pool.submit<PersistedRuntimeExecution?> {
                secondConsumer.countDown()
                execution.confirmedStdioCompletion(130) { calls.incrementAndGet(); record }
            }
            assertTrue(secondConsumer.await(3, TimeUnit.SECONDS))
            release.countDown()
            assertEquals(record, lease.get(3, TimeUnit.SECONDS))
            assertEquals(record, host.get(3, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun unsuccessfulOrWrongNativeReceiptsAreNotShared() {
        val wrong = listOf(null, record.copy(id = "other"), record.copy(transport = "pty-v1"),
            record.copy(exitCode = 137), record.copy(revision = 2), record.copy(cleanupConfirmed = false),
            record.copy(leaseInactive = false), record.copy(phase = RuntimeExecutionPhase.RUNNING),
            record.copy(phase = RuntimeExecutionPhase.LOST), record.copy(phase = RuntimeExecutionPhase.CANCELLED))
        for (receipt in wrong) {
            val execution = owned(OuterProcess(130))
            val calls = AtomicInteger()
            assertNull(execution.confirmedStdioCompletion(130) { calls.incrementAndGet(); receipt })
            assertEquals(record, execution.confirmedStdioCompletion(130) { calls.incrementAndGet(); record })
            assertEquals(record, execution.confirmedStdioCompletion(130) { error("valid proof should be shared") })
            assertEquals(2, calls.get())
        }
        val execution = owned(OuterProcess(130))
        assertNull(execution.confirmedStdioCompletion(130) { throw IOException("native query unavailable") })
        assertEquals(record, execution.confirmedStdioCompletion(130) { record })
    }

    @Test fun liveOuterSupervisorOrWrongExitCannotAuthorizeCleanup() {
        val outer = OuterProcess(null)
        val execution = owned(outer)
        val calls = AtomicInteger()
        assertNull(execution.confirmedStdioCompletion(130) { calls.incrementAndGet(); record })
        outer.exit = 130
        assertEquals(record, execution.confirmedStdioCompletion(130) { calls.incrementAndGet(); record })
        assertNull(execution.confirmedStdioCompletion(137) { calls.incrementAndGet(); record.copy(exitCode = 137) })
        assertEquals(3, calls.get())
    }

    @Test fun attestationIsScopedToOneExecutionHandleAndHonestCancellation() {
        val first = owned(OuterProcess(130), runtime = "one")
        assertEquals(record, first.confirmedStdioCompletion(130) { record })
        val next = owned(OuterProcess(130), runtime = "two")
        assertNull(next.confirmedStdioCompletion(130) { null })
        val unregistered = owned(OuterProcess(130), null)
        assertNull(unregistered.confirmedStdioCompletion(130) { error("no native identity") })
        val cancelled = record.copy(phase = RuntimeExecutionPhase.CANCELLED, exitCode = 143)
        val cancel = owned(OuterProcess(143))
        assertEquals(cancelled, cancel.confirmedStdioCompletion(143) { cancelled })
        assertEquals(cancelled, cancel.confirmedStdioCompletion(143) { error("valid proof should be shared") })
        val failed = record.copy(phase = RuntimeExecutionPhase.FAILED, exitCode = 125)
        assertEquals(failed, owned(OuterProcess(125)).confirmedStdioCompletion(125) { failed })
    }

}
