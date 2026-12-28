package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class ManagedCliStorageTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun generation(home: File, version: String, id: Int, managed: Boolean = true): File {
        val dir = File(home, ".local/share/agclio/cli/codex/$version/00000000-0000-0000-0000-${id.toString().padStart(12, '0')}")
        val payload = File(dir, "package/bin/codex")
        check(payload.parentFile!!.mkdirs())
        payload.writeText("CLI")
        check(payload.setExecutable(true))
        if (managed) File(dir, "package/.agclio-source-sha256").writeText("a".repeat(64) + "\n")
        return dir
    }

    private fun link(home: File, name: String, generation: File) {
        val bin = File(home, ".local/bin").apply { mkdirs() }.toPath()
        val guestPath = "/root/" + File(generation, "package/bin/codex").relativeTo(home).invariantSeparatorsPath
        Files.createSymbolicLink(bin.resolve(name), Path.of(guestPath))
    }

    @Test fun listsOnlyUnselectedVerifiedGenerationsIncludingSameVersionCopies() {
        val home = temporary.newFolder().canonicalFile
        val active = generation(home, "v2", 1)
        val duplicate = generation(home, "v2", 2)
        val pinned = generation(home, "v1", 3)
        val legacy = generation(home, "v0", 4)
        generation(home, "external", 5, managed = false)
        link(home, "codex", active)
        link(home, "codex-pinned", pinned)

        val fixture = ManagedCliStorage.Home(home, "agclio-ubuntu-24-04", "Ubuntu 24.04", "fixture")
        val retired = ManagedCliStorage.inactive(fixture, "codex", measure = false)
        assertEquals(setOf(duplicate.name, legacy.name), retired.map { it.generation }.toSet())
    }

    @Test fun cannotSelectCleanupCandidatesWithoutAConfirmedLauncher() {
        val home = temporary.newFolder().canonicalFile
        generation(home, "v1", 1)
        val fixture = ManagedCliStorage.Home(home, "agclio-ubuntu-24-04", "Ubuntu 24.04", "fixture")
        assertTrue(ManagedCliStorage.inactive(fixture, "codex", measure = false).isEmpty())
    }
}
