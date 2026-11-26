package ai.antigem.data.remote

import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeModuleTest {
    @Test
    fun slashCommandsCache_hasBuiltInCommands() {
        assertTrue(SlashCommandsCache.BUILTIN_COMMANDS.isNotEmpty())
    }
}
