package ai.antigem.data.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class RunConfigManagerTest {
    @Test
    fun encodeAndParseConfigurations_roundTripsCorrectly() {
        val configs = listOf(
            RunConfiguration(
                name = "Build",
                type = "terminal",
                command = "./gradlew test",
                cwd = "\${workspaceFolder}",
                isDefault = true
            )
        )
        val encoded = RunConfigManager.encodeConfigurations(configs)
        val decoded = RunConfigManager.parseConfigurations(encoded)
        assertEquals(configs, decoded)
    }

    @Test
    fun resolveVariables_substitutesWorkspaceAndFileTokens() {
        val resolved = RunConfigManager.resolveVariables(
            template = "cd \${workspaceFolder} && run \${file}",
            activeFilePath = "/work/demo/src/main.py",
            projectPath = "/work/demo"
        )
        assertEquals("cd /work/demo && run /work/demo/src/main.py", resolved)
    }
}
