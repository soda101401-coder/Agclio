package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagedPackageIdentityTest {
    @get:Rule val temp = TemporaryFolder()
    private val marker = ".agclio-source-sha256"

    private fun payload(dir: File, body: String = "tool", origin: String = "a".repeat(64)): File {
        dir.mkdirs()
        File(dir, marker).writeText(origin + "\n")
        File(dir, "tool").apply { writeText(body); setExecutable(true) }
        return dir
    }

    @Test fun onlyExactManagedMigratedCopiesQualify() {
        val store = temp.newFolder("store").canonicalFile
        val share = payload(File(store, "codex/linux-arm64/v2"))
        val old = temp.newFolder("old").canonicalFile
        payload(File(old, "package"))
        val active = temp.newFolder("active").canonicalFile
        Files.createSymbolicLink(File(active, "package").toPath(),
            Path.of("/opt/agclio/components/codex/linux-arm64/v2"))
        assertTrue(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
        File(old, "package/tool").writeText("edited")
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
        File(old, "package/tool").writeText("tool")
        File(old, "package/$marker").writeText("b".repeat(64))
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
        File(old, "package/$marker").delete()
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
        assertTrue(share.exists())
    }

    @Test fun unknownRedirectAndWrongVersionAreNotReclaimed() {
        val store = temp.newFolder("store").canonicalFile
        payload(File(store, "codex/linux-arm64/v2"))
        val old = temp.newFolder("old").canonicalFile
        payload(File(old, "package"))
        val active = temp.newFolder("active").canonicalFile
        val link = File(active, "package").toPath()
        Files.createSymbolicLink(link, Path.of("/opt/agclio/components/codex/linux-arm64/v2"))
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v1", "/opt/agclio/components"))
        assertFalse(legacyDuplicatePackage(old, active, store, "claude", "v2", "/opt/agclio/components"))
        Files.delete(link)
        Files.createSymbolicLink(link, Path.of("/opt/agclio/components/codex/linux-arm64/../v2"))
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
        Files.delete(link)
        Files.createSymbolicLink(link, Path.of("/opt/agclio/components/codex/linux-arm64/missing"))
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
    }

    @Test fun aliasesAreNotPhysicalDuplicatePayloads() {
        val store = temp.newFolder("store").canonicalFile
        payload(File(store, "codex/linux-arm64/v2"))
        val old = temp.newFolder("old").canonicalFile
        val active = temp.newFolder("active").canonicalFile
        val target = Path.of("/opt/agclio/components/codex/linux-arm64/v2")
        for (gen in listOf(old, active)) Files.createSymbolicLink(File(gen, "package").toPath(), target)
        assertFalse(legacyDuplicatePackage(old, active, store, "codex", "v2", "/opt/agclio/components"))
    }
}
