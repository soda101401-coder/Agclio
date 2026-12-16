package ai.antigem.ui.settings

import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxInstallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BuildDiagnosticTextTest {
    @Test
    fun emitsOnlyTheAllowlistedFieldsForTheSelectedPhoneEnvironment() {
        assertEquals(
            "Agclio 2.0.2 (164)\nSource baseline: f0123456789a\n" +
                "Phone executor preference: BURROW\nPhone Linux install stage: VERIFYING",
            formatBuildDiagnostic("2.0.2", 164, "f0123456789a",
                LinuxExecutorPreference.BURROW, LinuxInstallPhase.VERIFYING),
        )
    }

    @Test
    fun malformedIdentifiersAndUnavailableStateNeverLeakRawValues() {
        val report = formatBuildDiagnostic("2.0\naccount=secret", 164,
            "https://user:secret@example.com/private", null, null)
        assertEquals(
            "Agclio not recorded (164)\nSource baseline: not recorded\n" +
                "Phone executor preference: not recorded\nPhone Linux install stage: not recorded",
            report,
        )
        assertFalse(report.contains("secret"))
    }
}
