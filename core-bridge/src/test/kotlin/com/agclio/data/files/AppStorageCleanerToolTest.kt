package com.agclio.data.files

import com.agclio.data.files.AppStorageCleaner.RedundantToolItem
import com.agclio.data.files.AppStorageCleaner.RedundantToolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppStorageCleanerToolTest {
    private fun item(kind: RedundantToolKind, target: File) = RedundantToolItem(
        "fixture", kind, "fixture", "fixture", target.length(), listOf(target),
    )

    @Test fun staleSharedStoreItemsCannotReachRawDeletion() {
        val base = Files.createTempDirectory("storage-cleaner-test").toFile()
        try {
            val release = File(base, "components/codex/linux-arm64/1.0/bin/codex")
            release.parentFile!!.mkdirs()
            release.writeText("still selected by an environment")
            for (kind in listOf(RedundantToolKind.OLD_RELEASE, RedundantToolKind.DISABLED_AGENT_TOOL)) {
                val result = runCatching {
                    AppStorageCleaner.deleteRedundantTool(item(kind, release), { error("unexpected managed deletion") }) {
                        AppStorageCleaner.safeDeleteFileOrDir(it)
                    }
                }
                assertTrue(result.isFailure)
                assertEquals("still selected by an environment", release.readText())
            }
        } finally { base.deleteRecursively() }
    }

    @Test fun missingGenerationReceiptCannotFallThroughToRawDeletion() {
        val file = Files.createTempFile("storage-cleaner-test", ".bin").toFile()
        try {
            file.writeText("preserve")
            val result = runCatching {
                AppStorageCleaner.deleteRedundantTool(item(RedundantToolKind.INACTIVE_ENVIRONMENT_CLI, file),
                    { error("unexpected managed deletion") }, AppStorageCleaner::safeDeleteFileOrDir)
            }
            assertTrue(result.isFailure)
            assertEquals("preserve", file.readText())
        } finally { file.delete() }
    }

    @Test fun explicitRetiredRuntimeCleanupRemainsAvailable() {
        val file = Files.createTempFile("storage-cleaner-test", ".bin").toFile()
        try {
            file.writeText("old")
            val bytes = AppStorageCleaner.deleteRedundantTool(item(RedundantToolKind.RETIRED_LOCAL_RUNTIME, file),
                { error("unexpected managed deletion") }, AppStorageCleaner::safeDeleteFileOrDir)
            assertEquals(3L, bytes)
            assertTrue(!file.exists())
        } finally { file.delete() }
    }
}
