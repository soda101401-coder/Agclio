package com.agclio.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagedCliProjectionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sharedBundleKeepsResourcesAndReusesItsLink() {
        val store = temp.newFolder("store").canonicalFile
        val source = File(store, "node/linux-arm64/v1").apply { mkdirs() }
        val executable = File(source, "bin/node").apply {
            parentFile!!.mkdirs()
            writeText("original")
            assertTrue(setExecutable(true))
        }
        File(source, ".agclio-source-sha256").writeText("a".repeat(64) + "\n")
        File(source, "lib/npm.js").apply { parentFile!!.mkdirs(); writeText("npm") }
        Files.createSymbolicLink(File(source, "bin/npm").toPath(), File("../lib/npm.js").toPath())
        val root = temp.newFolder("guest").canonicalFile
        val target = File(root, "opt/agclio/node/v1")
        repeat(2) { ManagedCliProjection.linkRelease(root, store, source, target, "bin/node") }
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertEquals("/opt/agclio/components/node/linux-arm64/v1", Files.readSymbolicLink(target.toPath()).toString())
        assertEquals("npm", File(source, "bin/npm").readText())
        assertEquals("original", executable.readText())
        assertEquals(listOf("v1"), target.parentFile!!.list()!!.toList())
    }

    @Test fun unverifiedOrExternalReleaseIsRejectedWithoutPublishingLink() {
        val store = temp.newFolder("store").canonicalFile
        val source = File(store, "tool/linux-arm64/v1").apply { mkdirs() }
        File(source, "tool").apply { writeText("tool"); assertTrue(setExecutable(true)) }
        val root = temp.newFolder("guest").canonicalFile
        val target = File(root, "opt/agclio/tool/v1")
        assertTrue(runCatching { ManagedCliProjection.linkRelease(root, store, source, target, "tool") }.isFailure)
        assertFalse(Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        val outside = temp.newFolder("external").canonicalFile
        File(outside, ".agclio-source-sha256").writeText("b".repeat(64))
        File(outside, "tool").apply { writeText("tool"); assertTrue(setExecutable(true)) }
        assertTrue(runCatching { ManagedCliProjection.linkRelease(root, store, outside, target, "tool") }.isFailure)
        assertFalse(Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }
}
