package ai.antigem.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RuntimeHostServiceTest {
    @Test fun staleGenerationCannotStopServiceTasks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            val observed = RuntimeHostClient.connect(context)
            val stale = java.util.UUID.randomUUID().toString()
            val result = runCatching { RuntimeHostClient.stopAll(context, stale) }
            assertTrue(result.exceptionOrNull() is java.io.IOException)
            assertEquals(observed.generation, RuntimeHostClient.connect(context).generation)
        } finally { RuntimeHostClient.disconnect() }
    }

    /** Bound-only smoke test. Does not submit or replay any user command. */
    @Test fun boundServiceHasItsOwnProcessAndDoesNotPromoteItself() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            val observed = RuntimeHostClient.connect(context)
            assertNotEquals(android.os.Process.myPid(), observed.servicePid)
            assertTrue(observed.generation.isNotBlank())
            // A test installation must start without unrelated commands.
            assertEquals(0, observed.activeCount)
            assertFalse(observed.foreground)
            assertFalse(observed.wakeHeld)
        } finally { RuntimeHostClient.disconnect() }
    }
}
