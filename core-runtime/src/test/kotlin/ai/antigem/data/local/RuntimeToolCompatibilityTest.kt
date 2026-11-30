package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeToolCompatibilityTest {
    private val runtime = RuntimeEnvironmentIdentity("test:linux", RuntimeEnvironmentType.INDEPENDENT_LINUX)
    private fun output() = RuntimeToolCompatibility.checkNames.joinToString("\n") {
        "agclio-tool:$it=" + when (it) {
            "bwrap" -> "present"
            "unshare", "ripgrep" -> "missing"
            else -> "passed"
        }
    } + "\nagclio-tool:complete"

    @Test fun toolEvidenceDoesNotClaimSandboxIsolation() {
        val report = RuntimeToolCompatibility.parse(runtime, output(), 0)
        assertTrue(report.complete)
        assertEquals(ToolProbeState.PASSED, report.checks["git-worktree"])
        assertEquals(ToolProbeState.MISSING, report.checks["ripgrep"])
        assertEquals(ToolProbeState.PRESENT, report.checks["bwrap"])
        assertEquals(ToolProbeState.UNKNOWN, report.sandboxIsolation)
    }

    @Test fun failedAndIncompleteAreDifferent() {
        val failure = RuntimeToolCompatibility.parse(runtime, output().replace("shell=passed", "shell=failed"), 0)
        assertTrue(failure.complete)
        assertEquals(ToolProbeState.FAILED, failure.checks["shell"])
        assertFalse(RuntimeToolCompatibility.parse(runtime, output(), 124).complete)
        val partial = RuntimeToolCompatibility.parse(runtime, "agclio-tool:shell=passed", 0)
        assertFalse(partial.complete)
        assertEquals(ToolProbeState.UNKNOWN, partial.checks["cwd"])
    }

    @Test fun duplicatesAndUnexpectedHelperClaimsAreNotAccepted() {
        assertFalse(RuntimeToolCompatibility.parse(runtime, output() + "\nagclio-tool:shell=failed", 0).complete)
        assertFalse(RuntimeToolCompatibility.parse(runtime, output().replace("bwrap=present", "bwrap=passed"), 0).complete)
    }
}
