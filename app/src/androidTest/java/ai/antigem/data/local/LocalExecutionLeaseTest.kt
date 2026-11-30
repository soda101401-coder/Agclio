package ai.antigem.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalExecutionLeaseTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun termuxCanLaunchAgainAfterSupervisorExit() = runBlocking {
        verifyRepeatedLaunch(RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.appRuntime(context)))
    }

    @Test fun crestCanLaunchAgainAfterSupervisorExit() = runBlocking {
        verifyRepeatedLaunch(RuntimeEnvironments.independentLinux(context, LinuxTerminalRuntime.UBUNTU,
            LinuxExecutorPreference.CREST))
    }

    @Test fun prootCanLaunchAgainAfterSupervisorExit() = runBlocking {
        verifyRepeatedLaunch(RuntimeEnvironments.independentLinux(context, LinuxTerminalRuntime.UBUNTU,
            LinuxExecutorPreference.PROOT))
    }

    private suspend fun verifyRepeatedLaunch(runtime: RuntimeEnvironment) {
        assumeTrue(runtime.isInstalled)
        val first = runtime.executeArgv(listOf(runtime.shell, "-c", "exit 23"), timeoutSeconds = 30)
        assertEquals(first.output, 23, first.exitCode)
        val second = runtime.executeArgv(listOf(runtime.shell, "-c", "printf lease-ready"), timeoutSeconds = 30)
        assertEquals(second.output, 0, second.exitCode)
        assertEquals("lease-ready", second.output)
    }
}
