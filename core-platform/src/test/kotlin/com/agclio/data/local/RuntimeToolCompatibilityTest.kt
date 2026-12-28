package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class RuntimeToolCompatibilityTest {
    private val runtime = RuntimeEnvironmentIdentity("test:linux", RuntimeEnvironmentType.INDEPENDENT_LINUX)
    private fun output() = RuntimeToolCompatibility.checkNames.joinToString("\n") {
        "agclio-tool:$it=" + when (it) {
            "bwrap", "npm", "npx", "socat" -> "present"
            "unshare", "ripgrep", "pnpm", "bun-stdio", "userns-launch" -> "missing"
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
        assertEquals(ToolProbeState.PRESENT, report.checks["npm"])
        assertEquals(ToolProbeState.PASSED, report.checks["shell-streams"])
        assertEquals(ToolProbeState.PASSED, report.checks["mcp-legacy-stdio"])
        assertEquals(ToolProbeState.PASSED, report.checks["bwrap-readonly"])
        assertEquals(ToolProbeState.UNKNOWN, report.sandboxIsolation)
    }

    @Test fun guestRunnerContractDoesNotDeclareAnIndependentAndroidExecutor() {
        val passed = RuntimeToolCompatibility.parse(runtime, output(), 0)
        assertTrue(passed.complete)
        assertEquals(ToolProbeState.PASSED, passed.checks["native-runner-guest-contract"])
        assertEquals(ToolProbeState.UNKNOWN, passed.sandboxIsolation)
        val failed = RuntimeToolCompatibility.parse(runtime,
            output().replace("native-runner-guest-contract=passed", "native-runner-guest-contract=failed"), 0)
        assertTrue(failed.complete)
        assertEquals(ToolProbeState.FAILED, failed.checks["native-runner-guest-contract"])
        assertEquals(ToolProbeState.UNKNOWN, failed.sandboxIsolation)
        val missing = RuntimeToolCompatibility.parse(runtime,
            output().replace("native-runner-guest-contract=passed", "native-runner-guest-contract=missing"), 0)
        assertTrue(missing.complete)
        assertEquals(ToolProbeState.MISSING, missing.checks["native-runner-guest-contract"])
        assertEquals(ToolProbeState.UNKNOWN, missing.sandboxIsolation)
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

    @Test fun dependencyFailureIsNotAReadOnlyResult() {
        val report = RuntimeToolCompatibility.parse(runtime, output().replace("bwrap-launch=passed", "bwrap-launch=failed").replace("bwrap-readonly=passed", "bwrap-readonly=skipped"), 0)
        assertTrue(report.complete)
        assertEquals(ToolProbeState.SKIPPED, report.checks["bwrap-readonly"])
        assertEquals(ToolProbeState.UNKNOWN, report.sandboxIsolation)
    }

    @Test fun duplicatesAndUnexpectedHelperClaimsAreNotAccepted() {
        assertFalse(RuntimeToolCompatibility.parse(runtime, output() + "\nagclio-tool:shell=failed", 0).complete)
        assertFalse(RuntimeToolCompatibility.parse(runtime, output().replace("bwrap=present", "bwrap=passed"), 0).complete)
        assertFalse(RuntimeToolCompatibility.parse(runtime, output().replace("cwd=passed", "cwd=missing"), 0).complete)
    }
}
