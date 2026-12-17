package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
