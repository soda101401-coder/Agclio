package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class LocalCliSandboxFlagStoreTest {
    @Test fun runtimeReadsLatestOwnerIntentWithoutReopeningPreferences() {
        val dir = Files.createTempDirectory("sandbox-intent").toFile()
        try {
            val ui = LocalCliSandboxFlagStore(dir)
            val runtime = LocalCliSandboxFlagStore(dir)
            val agent = LocalCliSandboxAgent.CODEX
            assertFalse(runtime.read(agent) { false })
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            ui.write(agent, true)
            assertTrue(runtime.read(agent) { false })
            ui.write(agent, false)
            assertFalse(runtime.read(agent) { true })
            assertTrue(runtime.read(LocalCliSandboxAgent.CLAUDE) { true })
        } finally { dir.deleteRecursively() }
    }
}
