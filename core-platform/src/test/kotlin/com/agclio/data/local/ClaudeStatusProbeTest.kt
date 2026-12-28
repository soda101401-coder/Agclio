package com.agclio.data.local

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ClaudeStatusProbeTest {
    private fun result(code: Int, text: String) = LocalCommandResult(code, text, 0)

    @Test fun authOnlyDoesNotStartVersionProcess() = runBlocking<Unit> {
        val commands = mutableListOf<Pair<List<String>, Long>>()
        val status = readClaudeAuthStatus("/native/claude", false) { argv, timeout ->
            commands += argv to timeout
            result(1, """{"loggedIn":false}""")
        }
        assertEquals(listOf(listOf("/native/claude", "auth", "status") to 20L), commands)
        assertFalse(status.getJSONObject("auth").getBoolean("loggedIn"))
        assertTrue(status.getBoolean("installed"))
        assertFalse(status.has("version"))
        assertFalse(status.has("version_error"))
    }

    @Test fun explicitStatusReadsRealVersion() = runBlocking<Unit> {
        val commands = mutableListOf<Pair<List<String>, Long>>()
        val status = readClaudeAuthStatus("/native/claude", true) { argv, timeout ->
            commands += argv to timeout
            if ("--version" in argv) result(0, " 2.1.200 (Claude Code)\n")
            else result(0, """{"loggedIn":true}""")
        }
        assertEquals(
            setOf(listOf("/native/claude", "auth", "status") to 20L, listOf("/native/claude", "--version") to 15L),
            commands.toSet()
        )
        assertEquals(2, commands.size)
        assertEquals("2.1.200 (Claude Code)", status.getString("version"))
        assertTrue(status.getJSONObject("auth").getBoolean("loggedIn"))
    }

    @Test fun optionalVersionFailuresDoNotInvalidateNativeAuth() = runBlocking<Unit> {
        val failures = listOf<() -> LocalCommandResult>(
            { result(1, "") },
            { result(0, "x".repeat(513)) },
            { result(0, "  ") },
            { throw IOException("version unavailable") }
        )
        for (failure in failures) {
            val status = readClaudeAuthStatus("/native/claude", true) { argv, _ ->
                if ("--version" in argv) failure() else result(0, """{"loggedIn":true}""")
            }
            assertTrue(status.getJSONObject("auth").getBoolean("loggedIn"))
            assertTrue(status.has("version_error"))
            assertFalse(status.has("version"))
        }
    }

    @Test fun successfulVersionCannotRescueFailedAuth() = runBlocking<Unit> {
        for (auth in listOf(result(2, """{"loggedIn":true}"""), result(0, "invalid"))) {
            val failure = runCatching {
                readClaudeAuthStatus("/native/claude", true) { argv, _ ->
                    if ("--version" in argv) result(0, "2.1.200") else auth
                }
            }
            assertTrue(failure.isFailure)
        }
    }

    @Test fun cancellationIsNeitherVersionErrorNorSuccessfulAuth() = runBlocking<Unit> {
        val versionStarted = CompletableDeferred<Unit>()
        val versionClosed = CompletableDeferred<Unit>()
        val job = async {
            readClaudeAuthStatus("/native/claude", true) { argv, _ ->
                if ("--version" in argv) {
                    versionStarted.complete(Unit)
                    try { awaitCancellation() } finally { versionClosed.complete(Unit) }
                } else result(0, """{"loggedIn":true}""")
            }
        }
        versionStarted.await()
        job.cancelAndJoin()
        assertTrue(versionClosed.isCompleted)
        assertTrue(job.isCancelled)
        val failed = runCatching {
            readClaudeAuthStatus("/native/claude", true) { argv, _ ->
                if ("--version" in argv) throw CancellationException("cancelled")
                else result(0, """{"loggedIn":true}""")
            }
        }
        assertTrue(failed.exceptionOrNull() is CancellationException)
    }
}
