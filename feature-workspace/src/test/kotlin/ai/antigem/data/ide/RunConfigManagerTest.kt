package ai.antigem.data.ide

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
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
            }
            folder.resolve(RunConfigManager.PROJECT_FILE).writeText("{")
            assertNull(RunConfigManager.loadProject(folder.path))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun ideAppendUsesRunPanelFileAndPreservesOtherCommands() = runBlocking {
        val folder = Files.createTempDirectory("run-config-append").toFile()
        try {
            val existing = listOf(
                RunConfiguration(name = "build", command = "old"),
                RunConfiguration(name = "lint", command = "lint"),
            )
            val legacy = folder.resolve(RunConfigManager.LEGACY_FILE).apply {
                parentFile.mkdirs()
                writeText(RunConfigManager.encodeConfigurations(existing))
            }
            val replacement = RunConfiguration(name = "Build", command = "new")
            assertTrue(RunConfigManager.addConfiguration(folder.path, replacement))
            assertEquals(listOf(existing[1], replacement), RunConfigManager.loadProject(folder.path))
            assertEquals(existing, RunConfigManager.parseConfigurations(legacy.readText()))
            val canonical = folder.resolve(RunConfigManager.PROJECT_FILE)
            canonical.writeText("{")
            assertFalse(RunConfigManager.addConfiguration(folder.path, replacement))
            assertEquals("{", canonical.readText())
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
    fun relativeWorkingDirectoryIsWorkspaceRelativeInBothRunEntries() {
        val workspace = "/work/demo"
        val activeFile = "$workspace/src/main.py"
        for (file in listOf(null, activeFile)) {
            assertEquals("$workspace/backend", RunConfigManager.resolveWorkingDir("backend", file, workspace))
            assertEquals("$workspace/backend", RunConfigManager.resolveWorkingDir(" ./backend ", file, "$workspace/"))
            assertEquals("/opt/tools", RunConfigManager.resolveWorkingDir("/opt/tools", file, workspace))
            assertEquals("$workspace/backend", RunConfigManager.resolveWorkingDir("\${workspaceFolder}/backend", file, workspace))
        }
        assertEquals("$workspace/src", RunConfigManager.resolveWorkingDir("\${fileDirname}", activeFile, workspace))
        assertEquals("$workspace/src", RunConfigManager.resolveWorkingDir(null, activeFile, workspace))
        assertEquals(workspace, RunConfigManager.resolveWorkingDir(null, null, workspace))
        assertEquals("backend", RunConfigManager.resolveWorkingDir("backend", null, null))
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
