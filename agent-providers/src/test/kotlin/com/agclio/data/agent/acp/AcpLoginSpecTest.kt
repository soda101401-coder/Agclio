package com.agclio.data.agent.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AcpLoginSpecTest {

    @Test
    fun geminiAcpStripsAcpFlagAndUsesInteractiveCli() {
        val provider = AcpProvider(
            id = "provider:gemini",
            name = "Gemini CLI",
            command = listOf("gemini", "--acp"),
            registryId = "gemini",
        )
        val plan = AcpLoginSpec.resolveTerminalLoginPlan(provider)
        assertEquals("gemini", plan.executable)
        assertEquals(emptyList<String>(), plan.args)
        assertEquals("gemini", plan.displayCommand)
        assertEquals(listOf("GEMINI_API_KEY", "GOOGLE_API_KEY"), plan.expectedEnvKeys)
    }

    @Test
    fun claudeAndCodexAdaptersMapToNativeLoginCommands() {
        val claudeAdapter = AcpProvider(
            id = "provider:claude-acp",
            name = "Claude Code",
            command = listOf("npx", "-y", "@zed-industries/claude-agent-acp"),
            registryId = "claude-acp",
        )
        val codexAdapter = AcpProvider(
            id = "provider:codex-acp",
            name = "Codex CLI",
            command = listOf("/usr/local/bin/codex-acp"),
            registryId = "codex-acp",
        )

        assertEquals("claude auth login", AcpLoginSpec.resolveTerminalLoginPlan(claudeAdapter).displayCommand)
        assertEquals("codex login", AcpLoginSpec.resolveTerminalLoginPlan(codexAdapter).displayCommand)
    }

    @Test
    fun npxGeminiStripsAcpFlagsWhilePreservingPackageRunner() {
        val provider = AcpProvider(
            id = "provider:gemini-npx",
            name = "Gemini CLI",
            command = listOf("npx", "-y", "@google/gemini-cli", "--experimental-acp"),
            registryId = "gemini-cli",
        )
        val plan = AcpLoginSpec.resolveTerminalLoginPlan(provider)
        assertEquals("npx", plan.executable)
        assertEquals(listOf("-y", "@google/gemini-cli"), plan.args)
        assertFalse(plan.displayCommand.contains("acp"))
        assertEquals(true, plan.automatic)
        assertEquals(listOf("GEMINI_API_KEY", "GOOGLE_API_KEY"), plan.expectedEnvKeys)
    }

    @Test
    fun customProviderNeverLaunchesHeadlessAcpStdioServer() {
        val provider = AcpProvider(
            id = "custom",
            name = "My Custom Agent",
            command = listOf("/opt/my-agent/bin/agent", "--acp", "--transport", "stdio", "--profile", "dev"),
        )
        val plan = AcpLoginSpec.resolveTerminalLoginPlan(provider)
        assertEquals("/opt/my-agent/bin/agent", plan.executable)
        assertEquals(listOf("--profile", "dev"), plan.args)
        assertFalse(plan.automatic)
        assertEquals("", plan.displayCommand)
    }

    @Test
    fun manualSigninShellUsesTheResolvedInstalledCliDirectoryWithoutLaunchingIt() {
        val provider = AcpProvider(
            id = "fixture",
            name = "Registry CLI",
            command = listOf("/opt/agclio/acp/fixture/v1/node_modules/.bin/fixture-cli", "--acp"),
        )
        val plan = AcpLoginSpec.resolveTerminalLoginPlan(provider)
        assertFalse(plan.automatic)
        val shell = AcpLoginSpec.manualTerminalCommand(plan.executable)
        assertEquals("""login_shell=${'$'}(command -v sh) || exit; export PATH=/opt/agclio/acp/fixture/v1/node_modules/.bin:"${'$'}PATH"; exec "${'$'}login_shell" -i""", shell)
        assertFalse(shell.contains("--acp"))
        assertFalse(shell.contains("fixture-cli"))
        assertEquals("exec sh -i", AcpLoginSpec.manualTerminalCommand(null))
        assertEquals("exec sh -i", AcpLoginSpec.manualTerminalCommand("relative/fixture-cli"))
    }

    @Test
    fun unrelatedPackageAndExtraCommandArgsRemainManual() {
        val p=AcpProvider(id="custom",name="Custom",command=listOf("npx","-y","@other/gemini-cli","--acp"))
        assertFalse(AcpLoginSpec.resolveTerminalLoginPlan(p).automatic)
        assertFalse(AcpLoginSpec.resolveTerminalLoginPlan(p.copy(command=listOf("npx","-y","@google/gemini-cli","--acp","--prompt","unexpected"))).automatic)
        assertFalse(AcpLoginSpec.resolveTerminalLoginPlan(p.copy(command=listOf("npx","-y","@google/gemini-cli@https://other.invalid/package.tgz","--acp"))).automatic)
    }
    @Test
    fun detectsConfiguredAuthEnvironmentVariables() {
        val provider = AcpProvider(
            id = "provider:gemini",
            name = "Gemini CLI",
            command = listOf("gemini", "--acp"),
            environment = mapOf(
                "GEMINI_API_KEY" to "AIza-test",
                "EMPTY_KEY" to "   ",
                "CUSTOM_FLAG" to "1",
                "GITHUB_TOKEN" to "ghp_123",
            ),
        )
        assertEquals(listOf("GEMINI_API_KEY", "GITHUB_TOKEN"), AcpLoginSpec.configuredAuthEnvKeys(provider))
    }
}
