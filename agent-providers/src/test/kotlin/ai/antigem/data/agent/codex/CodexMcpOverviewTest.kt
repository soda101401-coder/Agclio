package ai.antigem.data.agent.codex

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class CodexMcpOverviewTest {
    @Test fun dormantLocalCodexDoesNotDispatchARead() = runBlocking {
        var reads = 0
        val names = readCodexMcpOverview<Any>(remote = false, existingLocalBinding = { null }) {
            reads++
            setOf("unexpected")
        }
        assertEquals(emptySet<String>(), names)
        assertEquals(0, reads)
    }

    @Test fun activeLocalCodexReadsOnlyTheCapturedBinding() = runBlocking {
        val binding = Any()
        var reads = 0
        val names = readCodexMcpOverview(remote = false, existingLocalBinding = { binding }) {
            assertSame(binding, it)
            reads++
            setOf("docs")
        }
        assertEquals(setOf("docs"), names)
        assertEquals(1, reads)
    }

    @Test fun remoteCodexDoesNotLookUpLocalBindings() = runBlocking {
        val names = readCodexMcpOverview<Any>(remote = true, existingLocalBinding = { error("unexpected local lookup") }) {
            assertNull(it)
            setOf("tools")
        }
        assertEquals(setOf("tools"), names)
    }
}
