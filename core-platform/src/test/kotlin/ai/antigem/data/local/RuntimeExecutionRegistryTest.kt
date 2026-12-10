package ai.antigem.data.local

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RuntimeExecutionRegistryTest {
    private class TestProcess : Process() {
        var code: Int? = null
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = code ?: throw IllegalThreadStateException()
        override fun destroy() { code = 143 }
    }

    private class TestHandle : RuntimeStdioProcess {
        override val process = TestProcess()
        var requests = 0
        var fail = false
        override fun terminateTree() {
            requests++
            if (fail) throw IOException("termination unavailable")
        }
    }

    @Test fun ownerMetadataSurvivesExitWithoutRetainingProcess() {
        val registry = RuntimeExecutionRegistry()
        val handle = TestHandle()
        val owner = RuntimeExecutionOwner(RuntimeExecutionRole.ACP_SESSION, RuntimeExecutionAgent.AGY, "conversation")
        val execution = registry.start(null, "app:termux", owner) { handle }
        assertEquals(owner, registry.inspect(execution.id)?.owner)
        handle.process.code = 0
        assertEquals(owner, registry.snapshot().single().owner)
        assertEquals(RuntimeExecutionPhase.EXITED, registry.inspect(execution.id)?.phase)
    }

    @Test fun completedStatusSurvivesInspectionAndLaterLaunch() {
        val registry = RuntimeExecutionRegistry(2)
        val first = TestHandle()
        val execution = registry.start("native-id", "app:linux:ubuntu") { first }
        first.process.code = 23
        val exited = registry.inspect(execution.id)!!
        assertEquals(RuntimeExecutionPhase.EXITED, exited.phase)
        assertEquals(23, exited.exitCode)
        assertEquals("native-id", exited.persistedId)
        assertEquals("app:linux:ubuntu", exited.runtimeId)
        assertNotNull(exited.registeredAt)
        assertNotNull(exited.exitObservedAt)
        assertTrue(exited.exitObservedAt!! >= exited.registeredAt!!)
        registry.start(null, "app:termux") { TestHandle() }
        assertEquals(exited, registry.inspect(execution.id))
        assertTrue(registry.snapshot().contains(exited))
        assertFalse(registry.cancel(execution.id))
    }

    @Test fun completedHistoryIsBoundedWithoutEvictingLiveHandles() {
        val registry = RuntimeExecutionRegistry(2)
        val live = registry.start(null, null) { TestHandle() }
        val completed = (1..3).map {
            val handle = TestHandle()
            registry.start(null, null) { handle }.also { execution ->
                handle.process.code = it
                registry.inspect(execution.id)
            }
        }
        assertNull(registry.inspect(completed.first().id))
        assertEquals(RuntimeExecutionPhase.RUNNING, registry.inspect(live.id)?.phase)
        assertEquals(3, registry.snapshot().size)
    }

    @Test fun stopRequestDoesNotClaimExitAndFailedRequestCanBeRetried() {
        val registry = RuntimeExecutionRegistry()
        val handle = TestHandle()
        val execution = registry.start(null, null) { handle }
        handle.fail = true
        assertTrue(runCatching { registry.cancel(execution.id) }.isFailure)
        assertEquals(RuntimeExecutionPhase.RUNNING, registry.inspect(execution.id)?.phase)
        handle.fail = false
        assertTrue(registry.cancel(execution.id))
        assertEquals(RuntimeExecutionPhase.STOPPING, registry.inspect(execution.id)?.phase)
        assertTrue(registry.cancel(execution.id))
        assertEquals(2, handle.requests)
        handle.process.code = 143
        val status = registry.inspect(execution.id)!!
        assertEquals(RuntimeExecutionPhase.EXITED, status.phase)
        assertTrue(status.stopRequested)
    }

    @Test fun cancelRuntimeDoesNotStopOtherEnvironmentsOrSharedHost() {
        val registry = RuntimeExecutionRegistry()
        val ubuntu = TestHandle()
        val debian = TestHandle()
        val host = TestHandle()
        val target = registry.start(null, "app:linux:ubuntu") { ubuntu }
        registry.start(null, "app:linux:debian") { debian }
        registry.start(null, "app:android") { host }
        registry.cancelRuntime("app:linux:ubuntu") { _, e -> throw e }
        assertEquals(1, ubuntu.requests)
        assertEquals(0, debian.requests)
        assertEquals(0, host.requests)
        assertEquals(RuntimeExecutionPhase.STOPPING, registry.inspect(target.id)?.phase)
    }

    @Test fun shutdownRetainsUnconfirmedLiveExecutionAndRejectsLaunches() {
        val registry = RuntimeExecutionRegistry()
        val handle = TestHandle()
        val execution = registry.start(null, null) { handle }
        registry.shutdown { _, error -> throw error }
        assertEquals(RuntimeExecutionPhase.STOPPING, registry.inspect(execution.id)?.phase)
        assertTrue(runCatching { registry.start(null, null) { error("Must not launch") } }
            .exceptionOrNull() is IOException)
        handle.process.code = 143
        assertEquals(RuntimeExecutionPhase.EXITED, registry.inspect(execution.id)?.phase)
    }
}
