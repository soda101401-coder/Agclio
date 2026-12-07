package ai.antigem.data.agent.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgyAcpCredentialReuseTest {
    private fun writeFile(root: File, rel: String, content: String, mtime: Long? = null): File {
        val file = File(root, rel)
        file.parentFile!!.mkdirs()
        file.writeText(content)
        if (mtime != null) file.setLastModified(mtime)
        return file
    }

    @Test
    fun reusesSameRuntimeHubTokenFirst() {
        val dir = Files.createTempDirectory("agy-cred-test-").toFile()
        try {
            val targetHome = File(dir, "linux-root").apply { mkdirs() }
            val otherHome = File(dir, "termux-home").apply { mkdirs() }
            val hubToken = """{"token":{"access_token":"hub"},"auth_method":"oauth","id_token_email":"a@example.com"}"""
            val otherToken = """{"token":{"access_token":"other"},"auth_method":"oauth","id_token_email":"b@example.com"}"""
            writeFile(targetHome, ".gemini/jetski-standalone-oauth-token", hubToken)
            writeFile(otherHome, ".gemini/antigravity-cli/antigravity-oauth-token", otherToken)

            assertTrue(AgyAcpCredentialReuse.reuseBetweenHomes(targetHome, listOf(otherHome), forceReplace = false))
            assertEquals(hubToken, File(targetHome, ".gemini/antigravity-cli/antigravity-oauth-token").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reusesNewestOtherRuntimeTokenAndSkipsInvalidJson() {
        val dir = Files.createTempDirectory("agy-cred-test-").toFile()
        try {
            val targetHome = File(dir, "linux-root").apply { mkdirs() }
            val olderHome = File(dir, "older-home").apply { mkdirs() }
            val newerHome = File(dir, "newer-home").apply { mkdirs() }
            val brokenHome = File(dir, "broken-home").apply { mkdirs() }

            val olderToken = """{"token":{"access_token":"old"}}"""
            val newerToken = """{"token":{"access_token":"new"}}"""
            writeFile(olderHome, ".gemini/antigravity-cli/antigravity-oauth-token", olderToken, mtime = 1000L)
            writeFile(newerHome, ".gemini/antigravity-cli/antigravity-oauth-token", newerToken, mtime = 2000L)
            writeFile(brokenHome, ".gemini/antigravity-cli/antigravity-oauth-token", "not-json", mtime = 3000L)

            assertTrue(AgyAcpCredentialReuse.reuseBetweenHomes(targetHome, listOf(olderHome, newerHome, brokenHome), forceReplace = false))
            assertEquals(newerToken, File(targetHome, ".gemini/antigravity-cli/antigravity-oauth-token").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun doesNotOverwriteExistingWhenNotForcedAndSkipsIdenticalWhenForced() {
        val dir = Files.createTempDirectory("agy-cred-test-").toFile()
        try {
            val targetHome = File(dir, "linux-root").apply { mkdirs() }
            val otherHome = File(dir, "termux-home").apply { mkdirs() }
            val sameToken = """{"token":{"access_token":"same"}}"""
            val freshToken = """{"token":{"access_token":"fresh"}}"""
            writeFile(targetHome, ".gemini/antigravity-cli/antigravity-oauth-token", sameToken)
            writeFile(otherHome, ".gemini/antigravity-cli/antigravity-oauth-token", sameToken)

            assertFalse(AgyAcpCredentialReuse.reuseBetweenHomes(targetHome, listOf(otherHome), forceReplace = false))
            assertFalse(AgyAcpCredentialReuse.reuseBetweenHomes(targetHome, listOf(otherHome), forceReplace = true))

            writeFile(otherHome, ".gemini/antigravity-cli/antigravity-oauth-token", freshToken)
            assertTrue(AgyAcpCredentialReuse.reuseBetweenHomes(targetHome, listOf(otherHome), forceReplace = true))
            assertEquals(freshToken, File(targetHome, ".gemini/antigravity-cli/antigravity-oauth-token").readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
