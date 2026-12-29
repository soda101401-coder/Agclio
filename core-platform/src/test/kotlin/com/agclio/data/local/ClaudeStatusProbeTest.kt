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
        val status = observeClaudeAuthStatus("/native/claude", false) { argv, timeout ->
            commands += argv to timeout
            result(1, """{"loggedIn":false}""")
        }
        assertEquals(listOf(listOf("/native/claude", "auth", "status") to 20L), commands)
        assertEquals(1, status.getJSONObject("authResult").getInt("exitCode"))
        assertEquals("""{"loggedIn":false}""", status.getJSONObject("authResult").getString("output"))
        assertTrue(status.getBoolean("installed"))
        assertFalse(status.has("versionResult"))
        assertFalse(status.has("versionError"))
    }

    @Test fun explicitStatusReadsRealVersion() = runBlocking<Unit> {
        val commands = mutableListOf<Pair<List<String>, Long>>()
        val status = observeClaudeAuthStatus("/native/claude", true) { argv, timeout ->
            commands += argv to timeout
            if ("--version" in argv) result(0, " 2.1.200 (Claude Code)\n")
            else result(0, """{"loggedIn":true}""")
        }
        assertEquals(
            setOf(listOf("/native/claude", "auth", "status") to 20L, listOf("/native/claude", "--version") to 15L),
            commands.toSet()
        )
        assertEquals(2, commands.size)
        assertEquals(" 2.1.200 (Claude Code)\n", status.getJSONObject("versionResult").getString("output"))
        assertEquals("""{"loggedIn":true}""", status.getJSONObject("authResult").getString("output"))
    }

    @Test fun nativeCommandReceiptsAreNotParsedOrJudgedByHost() = runBlocking<Unit> {
        val version = result(1, "native error")
        val auth = result(2, "invalid auth JSON")
        val observed = observeClaudeAuthStatus("/native/claude", true) { argv, _ ->
            if ("--version" in argv) version else auth
        }
        assertEquals(2, observed.getJSONObject("authResult").getInt("exitCode"))
        assertEquals("invalid auth JSON", observed.getJSONObject("authResult").getString("output"))
        assertEquals(1, observed.getJSONObject("versionResult").getInt("exitCode"))
        assertEquals("native error", observed.getJSONObject("versionResult").getString("output"))
    }

    @Test fun physicalVersionFailureIsASeparateReceipt() = runBlocking<Unit> {
        val observed = observeClaudeAuthStatus("/native/claude", true) { argv, _ ->
            if ("--version" in argv) throw IOException("version unavailable")
            else result(0, """{"loggedIn":true}""")
        }
        assertTrue(observed.has("versionError"))
        assertFalse(observed.has("versionResult"))
        assertEquals(0, observed.getJSONObject("authResult").getInt("exitCode"))
    }

    @Test fun cancellationIsNeitherVersionErrorNorSuccessfulAuth() = runBlocking<Unit> {
        val versionStarted = CompletableDeferred<Unit>()
        val versionClosed = CompletableDeferred<Unit>()
        val job = async {
            observeClaudeAuthStatus("/native/claude", true) { argv, _ ->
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
            observeClaudeAuthStatus("/native/claude", true) { argv, _ ->
                if ("--version" in argv) throw CancellationException("cancelled")
                else result(0, """{"loggedIn":true}""")
            }
        }
        assertTrue(failed.exceptionOrNull() is CancellationException)
    }
}
