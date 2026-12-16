package ai.antigem.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DshStartupTrimTest {
    @Test fun acceleratedLaunchKeepsHostProvidersRequiredByOfficialPresets() {
        val yaml = dshStartupPatchYaml(headlessFastBoot = true, optionalDisabledRows = emptyList())
        assertFalse("- id: cordis-host-runner\n" in yaml)
        assertFalse("- id: cordis-inspect-providers\n" in yaml)
        assertTrue("- id: cordis-client-runner\n  disabled: true" in yaml)
        assertTrue("- id: ui-cordis\n  disabled: true" in yaml)
    }

    @Test fun fullWebAndOptionalModuleChoicesStillApply() {
        val yaml = dshStartupPatchYaml(headlessFastBoot = false, optionalDisabledRows = listOf("tool-workflow"))
        assertFalse("- id: cordis-client-runner\n" in yaml)
        assertFalse("- id: cordis-host-runner\n" in yaml)
        assertTrue("- id: client-hmr\n  disabled: true" in yaml)
        assertTrue("- id: tool-workflow\n  disabled: true" in yaml)
    }
}
