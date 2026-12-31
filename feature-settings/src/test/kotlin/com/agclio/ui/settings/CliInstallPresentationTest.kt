package com.agclio.ui.settings

import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.SharedToolInventory
import com.agclio.data.local.SharedToolRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CliInstallPresentationTest {
    @Test fun offlineReuseOnlyOffersExistingRepositoryReleases() {
        val inventory = mapOf(
            "codex" to SharedToolInventory(null, listOf(SharedToolRelease("1.2.3", 42))),
            "agy" to SharedToolInventory(null, emptyList()),
            "dsh" to SharedToolInventory("unknown", emptyList()),
        )
        assertEquals(setOf("codex"), cachedCliToolIds(inventory))
        assertEquals(emptySet<String>(), cachedCliToolIds(emptyMap()))
    }

    @Test fun failedCliInstallIsDisplayedOnlyForItsEnvironment() {
        val failed = LocalCliJobs.JobState(kind = "install", running = false, exitCode = 1,
            log = "native failed", runtimeId = "app:linux:debian", id = "fixture")
        assertEquals("native failed", cliJobFailure(failed, "app:linux:debian"))
        assertNull(cliJobFailure(failed, "app:linux:ubuntu"))
        assertNull(cliJobFailure(failed.copy(exitCode = 0), "app:linux:debian"))
        assertNull(cliJobFailure(failed.copy(running = true), "app:linux:debian"))
        assertNull(cliJobFailure(failed.copy(exitCode = null), "app:linux:debian"))
        assertEquals("exit 9", cliJobFailure(failed.copy(exitCode = 9, log = ""), "app:linux:debian"))
    }
}
