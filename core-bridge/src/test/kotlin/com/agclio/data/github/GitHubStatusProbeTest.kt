package com.agclio.data.github

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GitHubStatusProbeTest {
    @get:Rule val directory = TemporaryFolder()

    private fun executable(name: String, script: String) {
        val file = directory.newFile(name)
        file.writeText("#!/bin/sh\n$script\n")
        assertTrue(file.setExecutable(true))
    }

    private fun runProbe(): Pair<Int, String> {
        assumeTrue(File("/bin/sh").canExecute())
        val process = ProcessBuilder("/bin/sh", "-c", GitHubStatusProbe.command("github.com"))
            .redirectErrorStream(true).apply {
                // Only shell builtins and actual fixture commands are available.
                environment()["PATH"] = directory.root.absolutePath
            }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }

    @Test fun brokenGuestTextFiltersCannotPreventNativeGhStatus() {
        assumeTrue(File("/bin/sh").canExecute())
        executable("head", """
            printf 'error: unexpected argument -1 found\n' >&2
            exit 1
        """.trimIndent())
        executable("tr", """
            printf 'tr: cannot change root directory; unexpected argument -d found\n' >&2
            exit 1
        """.trimIndent())
        executable("git", """
            case "${'$'}*" in
                *user.name) printf '%s\n' 'Test User' ;;
                *user.email) printf '%s\n' 'test@example.test' ;;
                *helper) printf '%s\n' store '!/usr/bin/gh auth git-credential' ;;
            esac
        """.trimIndent())
        executable("gh", """
            case "${'$'}*" in
                --version) printf '%s\n' 'gh version 2.80.0' 'https://example.test/release' ;;
                'auth token -h github.com') printf '%s\n' 'secret-token-fixture' ;;
                'auth status -h github.com --json hosts')
                    printf '%s\n' '{"hosts":{' '  "github.com": [' '    {"active":true,"state":"success","gitProtocol":"https"}' '  ]' '}}' ;;
                *) exit 1 ;;
            esac
        """.trimIndent())

        val (exit, output) = runProbe()
        assertEquals(0, exit)
        assertEquals("1", GitHubStatusProbe.field(output, "GIT"))
        assertEquals("gh version 2.80.0", GitHubStatusProbe.field(output, "VER"))
        assertEquals("1", GitHubStatusProbe.field(output, "AUTH"))
        assertEquals("1", GitHubStatusProbe.field(output, "HELPER"))
        assertEquals("Test User", GitHubStatusProbe.field(output, "GITNAME"))
        assertFalse(output.contains("secret-token-fixture"))
        assertFalse(output.contains("unexpected argument"))
        val actual = JSONObject(GitHubStatusProbe.authStatusJson(output))
            .getJSONObject("hosts").getJSONArray("github.com").getJSONObject(0)
        assertEquals("https", actual.getString("gitProtocol"))
    }

    @Test fun missingGhIsNotMistakenForFailedExecution() {
        assumeTrue(File("/bin/sh").canExecute())
        val (exit, output) = runProbe()
        assertEquals(0, exit)
        assertEquals("", GitHubStatusProbe.field(output, "NOGH"))
        assertNull(GitHubStatusProbe.field(output, "VER"))
    }

    @Test fun actualGhVersionFailureStillReturnsFailureAndDiagnostic() {
        assumeTrue(File("/bin/sh").canExecute())
        executable("gh", "printf 'gh could not execute\n' >&2\nexit 23")
        val (exit, output) = runProbe()
        assertNotEquals(0, exit)
        assertNull(GitHubStatusProbe.field(output, "VER"))
        assertNull(GitHubStatusProbe.field(output, "NOGH"))
        assertTrue(output.contains("gh could not execute"))
    }

    @Test fun oldGhWithoutJsonStillReportsItsNativeSignInState() {
        assumeTrue(File("/bin/sh").canExecute())
        executable("gh", """
            case "${'$'}*" in
                --version) printf '%s\n' 'gh version 2.46.0' 'release' ;;
                'auth token -h github.com') exit 1 ;;
                'auth status -h github.com --json hosts') printf 'unknown flag --json\n' >&2; exit 1 ;;
            esac
        """.trimIndent())
        val (exit, output) = runProbe()
        assertEquals(0, exit)
        assertEquals("gh version 2.46.0", GitHubStatusProbe.field(output, "VER"))
        assertEquals("0", GitHubStatusProbe.field(output, "AUTH"))
        assertEquals("", GitHubStatusProbe.authStatusJson(output))
    }
}
