package ai.antigem.data.local

import ai.antigem.TerminalActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires an isolated device with the packaged Rust runtime. Never run against user sessions. */
@RunWith(AndroidJUnit4::class)
class RuntimeHostPtyReconnectTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            assertTrue("Timed out waiting for PTY state", android.os.SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(100)
        }
    }

    @Test fun nativePtyReattachesWithoutChangingExecution() {
        assumeTrue(AndroidHostRuntime.rustAvailable(context))
        ActivityScenario.launch(TerminalActivity::class.java).use { scenario ->
            val before = LocalTerminalManager.sessions.value.map { it.id }.toSet()
            scenario.onActivity { LocalTerminalManager.openAndroidTerminal(it) }
            var selected: LocalPtySession? = null
            awaitCondition {
                selected = LocalTerminalManager.sessions.value.firstOrNull { it.serviceOwned && it.id !in before }
                selected != null
            }
            val tab = checkNotNull(selected)
            val request = tab.id.removePrefix("hosted-")
            try {
                awaitCondition { RuntimeHostClient.inspect(context, request)?.phase == RuntimeHostPhase.RUNNING }
                val first = checkNotNull(RuntimeHostClient.inspect(context, request))
                assertNotNull(first.executionId)
                scenario.recreate()
                RuntimeHostClient.disconnect()
                awaitCondition { RuntimeHostClient.connect(context).sessions.any { it.requestId == request && it.phase.active } }
                val after = checkNotNull(RuntimeHostClient.inspect(context, request))
                assertEquals(first.generation, after.generation)
                assertEquals(first.executionId, after.executionId)
                assertEquals(first.servicePid, after.servicePid)
                awaitCondition { tab.hostStatus.value == null }
                instrumentation.runOnMainSync { tab.write("printf 'AGCLIO_PTY_%s\\n' 'RECONNECTED'\n") }
                awaitCondition {
                    var screen = ""
                    instrumentation.runOnMainSync {
                        screen = tab.terminalSession.emulator?.screen?.transcriptText.orEmpty()
                    }
                    "AGCLIO_PTY_RECONNECTED" in screen
                }
                instrumentation.runOnMainSync { tab.writeBytes(byteArrayOf(4)) }
                awaitCondition { RuntimeHostClient.inspect(context, request)?.phase?.active == false }
            } finally {
                runCatching { RuntimeHostClient.stop(context, request) }
                instrumentation.runOnMainSync { LocalTerminalManager.closeSession(tab.id) }
            }
        }
    }
    @Test fun newLocalTabSendsInputToTheSelectedRuntimeAndRendersRustPtyOutput() {
        assumeTrue(AndroidHostRuntime.rustAvailable(context))
        assumeTrue(!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint())
        val runtime = RuntimeEnvironments.current(context)
        assumeTrue(runtime.isInstalled)
        val expectedKind = when (runtime.identity.type) {
            RuntimeEnvironmentType.TERMUX -> RuntimeHostKind.TERMUX_PTY
            RuntimeEnvironmentType.INDEPENDENT_LINUX -> RuntimeHostKind.LINUX_PTY
            RuntimeEnvironmentType.ANDROID_NATIVE -> RuntimeHostKind.ANDROID_PTY
            RuntimeEnvironmentType.UBUNTU_CHROOT -> return
        }
        ActivityScenario.launch(TerminalActivity::class.java).use { scenario ->
            val title = "Runtime PTY acceptance"
            scenario.onActivity { LocalTerminalManager.createNewSession(it, sessionTitle = title) }
            awaitCondition { LocalTerminalManager.sessions.value.any { it.name == title } }
            val tab = LocalTerminalManager.sessions.value.first { it.name == title }
            try {
                assertTrue(tab.serviceOwned)
                val request = tab.id.removePrefix("hosted-")
                awaitCondition { RuntimeHostClient.inspect(context, request)?.phase == RuntimeHostPhase.RUNNING }
                assertEquals(expectedKind, RuntimeHostClient.inspect(context, request)?.kind)
                awaitCondition { tab.executionId != null && tab.hostStatus.value == null }
                instrumentation.runOnMainSync { tab.write("printf 'AGCLIO_LOCAL_%s\\n' 'READY'\n") }
                awaitCondition {
                    var screen = ""
                    instrumentation.runOnMainSync {
                        screen = tab.terminalSession.emulator?.screen?.transcriptText.orEmpty()
                    }
                    "AGCLIO_LOCAL_READY" in screen
                }
            } finally {
                instrumentation.runOnMainSync { LocalTerminalManager.closeSession(tab.id) }
            }
        }
    }

}
