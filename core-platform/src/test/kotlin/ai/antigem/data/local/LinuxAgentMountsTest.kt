package ai.antigem.data.local

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class LinuxAgentMountsTest {
    private val data = AgentPersistentStorage.GUEST_AGENT_DATA
    private val failure = IOException("injected storage failure")
    private val shell = RuntimeLaunchRequest(listOf("/bin/sh"), "/root")

    @Test fun explicitSharedHomesCannotFallThroughToRootfs() {
        for ((name, path) in mapOf(
            "DSH_HOME" to "$data/profiles/default/dsh",
            "CODEX_HOME" to "$data/profiles/demo/codex",
            "PASEO_HOME" to "$data/profiles/demo/paseo",
            "OPENCODE_CONFIG" to "$data/profiles/demo/xdg/config/opencode-agclio/opencode.json",
            "CLAUDE_CONFIG_DIR" to "$data/profiles/demo/claude",
            "CODEBUDDY_CONFIG_DIR" to "$data/profiles/demo/codebuddy",
            "XDG_CONFIG_HOME" to "$data/profiles/demo/xdg/config",
            "XDG_DATA_HOME" to "$data/profiles/demo/xdg/data",
            "XDG_STATE_HOME" to "$data/profiles/demo/xdg/state",
        )) {
            val request = shell.copy(environment = mapOf(name to path))
            val error = assertThrows(IOException::class.java) {
                request.resolveLinuxAgentMounts({ fail("unexpected fallback: $name") }) { throw failure }
            }
            assertSame(failure, error.cause)
        }
    }

    @Test fun maintenanceAndUnrelatedPathsRemainUsable() {
        for (request in listOf(
            shell,
            shell.copy(environment = mapOf("PATH" to "/bin:/usr/bin")),
            shell.copy(environment = mapOf("XDG_CACHE_HOME" to "/opt/agclio/agent-cache")),
            shell.copy(environment = mapOf("DSH_HOME" to "$data-backup/dsh")),
            shell.copy(environment = mapOf("LABEL" to "$data/profiles/default")),
        )) {
            var warning: Exception? = null
            val mounts = request.resolveLinuxAgentMounts({ warning = it }) { throw failure }
            assertTrue(mounts.isEmpty())
            assertSame(failure, warning)
        }
    }

    @Test fun successfulMountPreparationIsNotRepeatedOrChanged() {
        val request = shell.copy(environment = mapOf("DSH_HOME" to "$data/profiles/default/dsh"))
        val mounts = listOf("/host/agent-data" to data)
        var calls = 0
        assertSame(mounts, request.resolveLinuxAgentMounts({ fail() }) { calls++; mounts })
        assertEquals(1, calls)
    }

    @Test fun cancellationAndErrorsAreNotRecoverableMountFailures() {
        for (failure in listOf(CancellationException(), AssertionError())) {
            val error = runCatching {
                shell.resolveLinuxAgentMounts({ fail("unexpected fallback") }) { throw failure }
            }.exceptionOrNull()
            assertSame(failure, error)
        }
    }
}
