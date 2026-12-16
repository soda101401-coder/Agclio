package ai.antigem.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FixedTermuxActivationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun importIsUsableOnlyAfterTheShellCheckReturns() { runBlocking {
        val prefix = File(temporary.root, "usr")
        val staged = prepare()
        var checked = false
        FixedTermuxArchive.activateVerifiedPrefix(staged.toPath(), prefix.toPath()) {
            assertTrue(File(prefix, "bin/bash").canExecute())
            assertFalse(FixedTermuxArchive.installedIn(temporary.root))
            checked = true
        }
        assertTrue(checked)
        assertTrue(FixedTermuxArchive.installedIn(temporary.root))
        assertFalse(staged.exists())
    } }

    @Test fun failedShellCheckRollsTheNewPrefixBackWithoutTouchingHome() { runBlocking {
        val prefix = File(temporary.root, "usr")
        val staged = prepare()
        val userFile = File(temporary.newFolder("home"), "my-project").also { it.writeText("user data") }
        val failure = runCatching {
            FixedTermuxArchive.activateVerifiedPrefix(staged.toPath(), prefix.toPath()) {
                throw IOException("bash not executable")
            }
        }.exceptionOrNull()
        assertEquals("bash not executable", failure?.message)
        assertFalse(prefix.exists())
        assertTrue(File(staged, "bin/bash").canExecute())
        assertEquals("user data", userFile.readText())
    } }

    @Test fun existingPrefixIsNeverProbedOrReplaced() { runBlocking {
        val prefix = temporary.newFolder("usr")
        val existing = File(prefix, "my-install").also { it.writeText("keep me") }
        val staged = prepare()
        var called = false
        assertTrue(runCatching {
            FixedTermuxArchive.activateVerifiedPrefix(staged.toPath(), prefix.toPath()) { called = true }
        }.isFailure)
        assertFalse(called)
        assertEquals("keep me", existing.readText())
        assertTrue(staged.exists())
    } }

    @Test fun cancellationRollsBackWithoutReportingSuccess() { runBlocking {
        val prefix = File(temporary.root, "usr")
        val staged = prepare()
        val cause = CancellationException("left the page")
        assertSame(cause, runCatching {
            FixedTermuxArchive.activateVerifiedPrefix(staged.toPath(), prefix.toPath()) { throw cause }
        }.exceptionOrNull())
        assertFalse(prefix.exists())
        assertTrue(staged.exists())
    } }

    @Test fun anUnconfirmedProcessKeepsTheNewPrefixUnusable() { runBlocking {
        val prefix = File(temporary.root, "usr")
        val staged = prepare()
        assertTrue(runCatching {
            FixedTermuxArchive.activateVerifiedPrefix(staged.toPath(), prefix.toPath()) {
                throw FixedTermuxArchive.StartupCheckFailed(cleanupUnconfirmed = true)
            }
        }.isFailure)
        assertTrue(prefix.isDirectory)
        assertFalse(FixedTermuxArchive.installedIn(temporary.root))
        assertFalse(staged.exists())
    } }

    @Test fun outputAloneDoesNotConfirmSuccess() {
        val expected = "AGCLIO_TERMUX_BASH_READY\n"
        assertTrue(TermuxBootstrapHealth.ready(0, expected))
        assertFalse(TermuxBootstrapHealth.ready(126, expected))
        assertFalse(TermuxBootstrapHealth.ready(0, "permission denied\n"))
        assertFalse(TermuxBootstrapHealth.ready(0, expected + "unexpected output\n"))
    }

    private fun prepare(): File = temporary.newFolder("staged").also { dir ->
        val binary = File(dir, "bin/bash")
        assertTrue(binary.parentFile!!.mkdirs())
        binary.writeText("fixture, never executed")
        assertTrue(binary.setExecutable(true))
    }
}
