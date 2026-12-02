package ai.antigem.data.remote

import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeModuleTest {
    @Test
    fun rustRemoteIsDefaultAndQuotesLaunchArguments() {
        assertTrue(RemoteServerManager.defaultBridgeBin(".antigem") == "~/.antigem/agclio-local-bridge")
        assertTrue(RemoteServerManager.resolveBridgeBin("  ", "custom") == "~/custom/agclio-local-bridge")
        assertTrue(RemoteServerManager.resolveBridgeBin("~/.antigem/agy_ide_bridge", ".antigem") == "~/.antigem/agy_ide_bridge")
        assertTrue(RemoteServerManager.isRustBridgePath("~/.antigem/agclio-local-bridge"))
        assertTrue(!RemoteServerManager.isRustBridgePath("~/.antigem/agy_ide_bridge"))
        val command = RemoteServerManager.rustLaunchCommand(
            "/home/user's dir/agclio-local-bridge", "/home/user's dir",
            "/home/user's dir/agclio-runtime-core", "/usr/bin/codex",
            "/home/user's dir/bridge.token", 1234
        )
        assertTrue(command.startsWith("exec "))
        assertTrue(command.contains("--server-managed --port 1234 --token-file "))
        assertTrue(command.contains(RemoteServerManager.q("/home/user's dir/bridge.token")))
        assertTrue(command.contains("--codex-stdio "))
    }

    @Test
    fun rustRemoteCanUseOpenCodeWithoutCodexAndDoesNotPassPasswordValue() {
        val command = RemoteServerManager.rustLaunchCommand(
            "/home/user/agclio-local-bridge", "/home/user", "/home/user/agclio-runtime-core",
            null, "/home/user/bridge.token", 1234, 4096, "/home/user/opencode.password"
        )
        assertTrue(command.contains("--opencode-port 4096 --opencode-password-file "))
        assertTrue(command.contains(RemoteServerManager.q("/home/user/opencode.password")))
        assertTrue(!command.contains("--codex-stdio"))
    }

    @Test
    fun rustRemoteCanStartClaudeWithoutCodex() {
        val command = RemoteServerManager.rustLaunchCommand(
            "/home/user/agclio-local-bridge", "/home/user", "/home/user/agclio-runtime-core",
            null, "/home/user/bridge.token", 1234, claude = "/home/user's dir/claude"
        )
        assertTrue(command.contains("--claude-stdio "))
        assertTrue(command.contains(RemoteServerManager.q("/home/user's dir/claude")))
        assertTrue(!command.contains("--codex-stdio"))
    }

    @Test
    fun rustRemoteOwnsOpenCodeThroughExistingRuntime() {
        val command = RemoteServerManager.rustLaunchCommand(
            "/home/user/agclio-local-bridge", "/home/user", "/home/user/agclio-runtime-core",
            null, "/home/user/bridge.token", 1234, opencode = "/home/user/bin/opencode"
        )
        assertTrue(command.contains("--opencode-stdio "))
        assertTrue(!command.contains("--opencode-password-file"))
    }

    @Test
    fun rustRemoteLaunchesFixedAgyHubWithoutPhonePlan() {
        val command = RemoteServerManager.rustLaunchCommand(
            "/home/user/agclio-local-bridge", "/home/user", "/home/user/agclio-runtime-core",
            null, "/home/user/bridge.token", 1234, agy = "/home/user/bin/agy", hubPort = 1235
        )
        assertTrue(command.contains("--agy-hub "))
        assertTrue(command.contains(RemoteServerManager.q("/home/user/bin/agy") + " 1235"))
    }

    @Test
    fun rustTokenUsesStdinAndAtomicNoClobberPublication() {
        val command = RemoteServerManager.rustTokenInstallCommand("/home/user's dir/bridge.token")
        assertTrue(command.contains(RemoteServerManager.q("/home/user's dir/bridge.token")))
        assertTrue(command.contains("umask 077"))
        assertTrue(command.contains("mktemp "))
        assertTrue(command.contains("ln -T --"))
        assertTrue(command.contains("cmp -s --"))
        assertTrue(!command.contains("--token "))
    }

    @Test
    fun slashCommandsCache_startsWithoutUnnegotiatedCommands() {
        SlashCommandsCache.clearCache()
        assertTrue(SlashCommandsCache.snapshot.value.items.isEmpty())
    }
}
