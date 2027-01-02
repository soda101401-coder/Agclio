package com.agclio.data.agent.acp

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpCliAuthProbeTest {
    private fun provider(id: String, name: String, registryId: String?, command: List<String>) = AcpProvider(
        id = id,
        name = name,
        command = command,
        registryId = registryId,
    )

    @Test
    fun identifyCliMatchesBuiltInProviders() {
        assertEquals(
            AcpCliAuthProbe.CliFamily.GEMINI,
            AcpCliAuthProbe.identifyCli(provider("gemini", "Gemini CLI", "gemini", listOf("gemini", "--acp"))),
        )
        assertEquals(
            AcpCliAuthProbe.CliFamily.QWEN,
            AcpCliAuthProbe.identifyCli(provider("qwen", "Qwen Code", "qwen-code", listOf("qwen", "--acp"))),
        )
        assertEquals(
            AcpCliAuthProbe.CliFamily.KIMI,
            AcpCliAuthProbe.identifyCli(provider("kimi", "Kimi", "kimi", listOf("kimi", "--acp"))),
        )
        assertEquals(
            AcpCliAuthProbe.CliFamily.CODEBUDDY,
            AcpCliAuthProbe.identifyCli(provider("cb", "CodeBuddy", "codebuddy", listOf("codebuddy", "--acp"))),
        )
    }

    @Test
    fun probeFamilyDirectoriesDetectsGeminiAndQwenOauthCredentials() {
        val temp = createTempDirectory("acp-cli-auth-probe").toFile()
        try {
            val geminiDir = File(temp, "gemini").apply { mkdirs() }
            assertEquals(
                AcpCliAuthProbe.CliAuthStatus("unauthenticated", null),
                AcpCliAuthProbe.probeFamilyDirectories(AcpCliAuthProbe.CliFamily.GEMINI, listOf(geminiDir)),
            )

            File(geminiDir, "oauth_creds.json").writeText("""{"access_token":"tok"}""")
            assertEquals(
                AcpCliAuthProbe.CliAuthStatus("authenticated", "Google"),
                AcpCliAuthProbe.probeFamilyDirectories(AcpCliAuthProbe.CliFamily.GEMINI, listOf(geminiDir)),
            )

            val qwenDir = File(temp, "qwen").apply { mkdirs() }
            File(qwenDir, "oauth_creds.json").writeText("""{"access_token":"tok"}""")
            assertEquals(
                AcpCliAuthProbe.CliAuthStatus("authenticated", "Qwen"),
                AcpCliAuthProbe.probeFamilyDirectories(AcpCliAuthProbe.CliFamily.QWEN, listOf(qwenDir)),
            )
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun envKeyStatusMatchesProviderApiKeys() {
        val gemini = AcpCliAuthProbe.envKeyStatus(
            AcpCliAuthProbe.CliFamily.GEMINI,
            mapOf("GEMINI_API_KEY" to "sk-test"),
        )
        assertEquals(AcpCliAuthProbe.CliAuthStatus("authenticated", "API Key (GEMINI_API_KEY)"), gemini)
        assertNull(AcpCliAuthProbe.envKeyStatus(AcpCliAuthProbe.CliFamily.GEMINI, emptyMap()))
    }
}
