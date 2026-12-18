package ai.antigem.data.ide

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun runPanelUsesSameProjectCommandPriorityAsIde() = runBlocking {
        val folder = Files.createTempDirectory("run-config-order").toFile()
        try {
            for (path in listOf(RunConfigManager.LEGACY_FILE, RunConfigManager.LEGACY_ANTIGEM_FILE, RunConfigManager.PROJECT_FILE)) {
                val config = listOf(RunConfiguration(name = path, command = "echo test"))
                folder.resolve(path).apply { parentFile.mkdirs(); writeText(RunConfigManager.encodeConfigurations(config)) }
                assertEquals(config, RunConfigManager.loadProject(folder.path))
                assertEquals(config, RunConfigManager.loadConfigurations(folder.path))
            }
            folder.resolve(RunConfigManager.PROJECT_FILE).writeText("{")
            assertNull(RunConfigManager.loadProject(folder.path))
        } finally {
            folder.deleteRecursively()
        }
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

    @Test
    fun commandOptionsPreserveLiteralArgumentsAndEnvironment() {
        assertEquals("echo", RunConfigManager.commandWithOptions("echo", null, null))
        assertEquals(
            "export MODE='a b'\nrun 'two words' 'it'\\''s' ''",
            RunConfigManager.commandWithOptions("run", listOf("two words", "it's", ""), mapOf("MODE" to "a b"))
        )
    }
}
