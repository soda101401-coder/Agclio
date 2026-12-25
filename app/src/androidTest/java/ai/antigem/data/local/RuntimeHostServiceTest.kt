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

    /** Explicit device acceptance: requires an installed, idle Ubuntu test
     * environment and opt-in instrumentation argument. Never install or reset. */
    @Test fun independentLinuxOwnersCanCoexistAcrossAndroidProcesses() = kotlinx.coroutines.runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        org.junit.Assume.assumeTrue("Explicit Linux concurrency acceptance only",
            InstrumentationRegistry.getArguments().getString("agclioLinuxConcurrency") == "true")
        val context = instrumentation.targetContext
        val distro = LinuxTerminalRuntime.UBUNTU
        val policy = LinuxExecPolicy.KERNEL_EXEC
        org.junit.Assume.assumeTrue(LinuxEnvironmentManager.installed(context, distro))
        org.junit.Assume.assumeTrue(LinuxEnvironmentManager.canExecute(context, policy))
        org.junit.Assume.assumeTrue(LinuxEnvironmentManager.inspectEnvironment(context, distro).admission == "IDLE")
        val runtime = RuntimeEnvironments.independentLinux(context, distro, policy)
        val observed = RuntimeHostClient.connect(context)
        org.junit.Assume.assumeTrue(observed.activeCount == 0)
        assertNotEquals(android.os.Process.myPid(), observed.servicePid)
        var main: RuntimeExecutionHandle? = null
        var serviceId: String? = null
        try {
            // Fixed finite fixture, no user commands and no provider/model call.
            val handle = runtime.start(RuntimeLaunchRequest(listOf("/bin/sh", "-c", "sleep 180"),
                runtime.homePath, redirectErrorStream = true))
            main = handle
            assertTrue(handle.process.isAlive)
            val id = RuntimeHostClient.start(context, "sleep 120", distro, policy)
            serviceId = id
            val running = kotlinx.coroutines.withTimeout(90_000) {
                var session = RuntimeHostClient.inspect(context, id)
                while (session == null || session.phase == RuntimeHostPhase.STARTING) {
                    kotlinx.coroutines.delay(200)
                    session = RuntimeHostClient.inspect(context, id)
                }
                checkNotNull(session)
            }
            assertEquals(RuntimeHostPhase.RUNNING, running.phase)
            assertTrue(handle.process.isAlive)
            assertEquals("IN_USE", LinuxEnvironmentManager.inspectEnvironment(context, distro).admission)
            RuntimeHostClient.stop(context, id, observed.generation)
            val ended = kotlinx.coroutines.withTimeout(15_000) {
                var session = RuntimeHostClient.inspect(context, id)
                while (session == null || session.phase.active) {
                    kotlinx.coroutines.delay(100)
                    session = RuntimeHostClient.inspect(context, id)
                }
                checkNotNull(session)
            }
            assertEquals(RuntimeHostPhase.CANCELLED, ended.phase)
            assertTrue("Stopping service task must not kill the other owner", handle.process.isAlive)
        } finally {
            serviceId?.let { runCatching { RuntimeHostClient.stop(context, it, observed.generation) } }
            main?.let { handle ->
                runCatching { handle.terminateTree(); handle.process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) }
            }
            RuntimeHostClient.disconnect()
        }
    }

    /** Uses the real packaged Bridge binary in the private service. No Agent
     * command, account data, nor replacement of an existing production owner. */
    @Test fun sharedBridgeOwnerSurvivesClientDetachAndReattaches() = kotlinx.coroutines.runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue("Use only an isolated dev installation",
            InstrumentationRegistry.getArguments().getString("agclioBridgeOwnerAcceptance") == "true")
        org.junit.Assume.assumeTrue(RustLocalBridge.packaged(context))
        org.junit.Assume.assumeTrue(LocalServerManager.rustHostConnection().generation == null)
        val service = RuntimeHostClient.connect(context)
        org.junit.Assume.assumeTrue(service.activeCount == 0)
        var request: String? = null
        try {
            request = RuntimeHostClient.startSharedBridgeOwner(context, service.generation)
            val ready = kotlinx.coroutines.withTimeout(35_000) {
                while (true) {
                    val state = RuntimeHostClient.sharedBridgeOwner(context)
                    if (state.ownerRequest == request && state.phase == RuntimeSharedBridgePhase.FAILED) error(state.error.orEmpty())
                    if (state.ownerRequest == request && state.baseUrl != null) return@withTimeout state
                    kotlinx.coroutines.delay(100)
                }
                error("No Bridge owner")
            }
            assertNotEquals(android.os.Process.myPid(), service.servicePid)
            val ownerGeneration = ready.bridgeGeneration
            RuntimeHostClient.disconnect()
            val reconnected = RuntimeHostClient.connect(context)
            val still = RuntimeHostClient.sharedBridgeOwner(context)
            assertEquals(service.servicePid, reconnected.servicePid)
            assertEquals(ownerGeneration, still.bridgeGeneration)
            assertEquals(ready.baseUrl, still.baseUrl)
            assertEquals(RuntimeSharedBridgePhase.RUNNING, still.phase)
            val native = (java.net.URL(checkNotNull(still.baseUrl) + "/api/status")
                .openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection)
            try {
                native.connectTimeout = 5_000
                native.readTimeout = 5_000
                native.setRequestProperty(checkNotNull(still.authHeaderName), "1")
                assertEquals(200, native.responseCode)
                val status = native.inputStream.bufferedReader().use { org.json.JSONObject(it.readText()) }
                assertEquals("ok", status.getString("status"))
                assertNotEquals(service.servicePid, status.getInt("pid"))
            } finally { native.disconnect() }

            RuntimeHostClient.stopSharedBridgeOwner(context, still)
            kotlinx.coroutines.withTimeout(25_000) {
                while (true) {
                    val state = RuntimeHostClient.sharedBridgeOwner(context)
                    check(state.phase != RuntimeSharedBridgePhase.FAILED) { state.error.orEmpty() }
                    if (state.phase == RuntimeSharedBridgePhase.IDLE) {
                        assertNull(state.baseUrl)
                        assertNull(state.authHeaderName)
                        break
                    }
                    kotlinx.coroutines.delay(100)
                }
            }
        } finally {
            if (request != null) runCatching {
                val owner = RuntimeHostClient.sharedBridgeOwner(context)
                if (owner.ownerRequest == request) RuntimeHostClient.stopSharedBridgeOwner(context, owner)
            }
            RuntimeHostClient.disconnect()
        }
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
