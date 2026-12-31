package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshNpmInstallTest {
    @Test fun npmOptionsEnforceThePackageEngineEvenWithAnExistingForceSetting() {
        assertEquals(listOf("--engine-strict", "--force=false", "--color=false"), DshNpmInstall.engineOptions)
    }

    @Test fun reportsTheActualNpmEngineFailureDetails() {
        val output = """
            npm error code EBADENGINE
            npm error engine Unsupported engine
            npm error notsup Required: {"node":"^24.22.3 || >=26.13.1"}
            npm error notsup Actual:   {"npm":"10.9.2","node":"v22.14.0"}
            npm error A complete log can be found in: /unrelated/log
        """.trimIndent()
        assertEquals(
            """Required: {"node":"^24.22.3 || >=26.13.1"}""" + "\n" +
                """Actual:   {"npm":"10.9.2","node":"v22.14.0"}""",
            DshNpmInstall.engineMismatchDetails(output),
        )
    }

    @Test fun legacyNpmEngineErrorsCanOmitTheNodeVersion() {
        val output = "npm ERR! code EBADENGINE\nnpm ERR! notsup Actual: {\"npm\":\"9.2.0\"}"
        assertEquals("Actual: {\"npm\":\"9.2.0\"}", DshNpmInstall.engineMismatchDetails(output))
        assertEquals("", DshNpmInstall.engineMismatchDetails("npm ERR! code EBADENGINE"))
    }

    @Test fun warningsAndRegistryErrorsAreNotReportedAsEngineFailures() {
        assertNull(DshNpmInstall.engineMismatchDetails("npm warn EBADENGINE Unsupported engine"))
        assertNull(DshNpmInstall.engineMismatchDetails("npm error code E404\nregistry page mentions EBADENGINE"))
    }

    private fun outcome(success: Boolean = true, verified: Boolean = true, missing: Boolean = false,
        runtime: String = "runtime-a", version: String? = "1.2.3", path: String? = "/root/.local/bin/dsh") =
        SharedTools.ImportOutcome("dsh", runtime, runtime, success, version = version,
            missingInStore = missing, executablePath = path, executionVerified = verified)

    @Test fun managedImportNeedsRealVerificationAndTheSameEnvironment() {
        assertEquals("/root/.local/bin/dsh", DshNpmInstall.verifiedImportPath(outcome(), "runtime-a"))
        for (unverified in listOf(outcome(verified = false), outcome(runtime = "runtime-b"),
            outcome(version = null), outcome(path = null), outcome(success = false))) {
            assertTrue(runCatching { DshNpmInstall.verifiedImportPath(unverified, "runtime-a") }.isFailure)
        }
    }

    @Test fun onlyAnExplicitMissingStoreReceiptAllowsDownloadingAgain() {
        assertNull(DshNpmInstall.verifiedImportPath(outcome(success = false, missing = true,
            verified = false, version = null, path = null), "runtime-a"))
        assertTrue(runCatching { DshNpmInstall.verifiedImportPath(outcome(success = false,
            missing = true, runtime = "runtime-b"), "runtime-a") }.isFailure)
    }
}
