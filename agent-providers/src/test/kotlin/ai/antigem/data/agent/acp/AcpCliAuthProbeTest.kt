package ai.antigem.data.agent.acp

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpCliAuthProbeTest {
    @Test
    fun `identifies codebuddy and deepseek providers from command or registryId`() {
        assertEquals(
            AcpCliAuthProbe.CliFamily.CODEBUDDY,
            AcpCliAuthProbe.identifyCli(AcpProvider("1", "CodeBuddy", listOf("codebuddy", "--acp"), registryId = "codebuddy")),
        )
        assertEquals(
            AcpCliAuthProbe.CliFamily.CODEBUDDY,
            AcpCliAuthProbe.identifyCli(AcpProvider("2", "Custom", listOf("/usr/local/bin/cbc", "--acp"))),
        )
        assertEquals(
            AcpCliAuthProbe.CliFamily.DEEPSEEK,
            AcpCliAuthProbe.identifyCli(AcpProvider("3", "DeepSeek Harness", listOf("dsh", "acp"), registryId = "deepseek-harness")),
        )
        assertEquals(
            AcpCliAuthProbe.CliFamily.DEEPSEEK,
            AcpCliAuthProbe.identifyCli(AcpProvider("4", "DSH", listOf("dsh-acp"))),
        )
    }

    @Test
    fun `envKeyStatus detects configured api keys without exposing secrets`() {
        val ds = AcpCliAuthProbe.envKeyStatus(
            AcpCliAuthProbe.CliFamily.DEEPSEEK,
            mapOf("DEEPSEEK_API_KEY" to "sk-secret-123"),
        )
        assertEquals("authenticated", ds?.state)
        assertEquals("API Key (DEEPSEEK_API_KEY)", ds?.accountLabel)

        val cb = AcpCliAuthProbe.envKeyStatus(
            AcpCliAuthProbe.CliFamily.CODEBUDDY,
            mapOf("CODEBUDDY_API_KEY" to "ck-secret-456"),
        )
        assertEquals("authenticated", cb?.state)
        assertEquals("API Key (CODEBUDDY_API_KEY)", cb?.accountLabel)

        assertNull(AcpCliAuthProbe.envKeyStatus(AcpCliAuthProbe.CliFamily.DEEPSEEK, mapOf("DEEPSEEK_API_KEY" to "   ")))
    }

    @Test
    fun `parseProbeOutput parses AUTH and UNAUTH lines`() {
        val authed = AcpCliAuthProbe.parseProbeOutput("noise\nAUTH:CodeBuddy 本地账号\n")
        assertEquals("authenticated", authed?.state)
        assertEquals("CodeBuddy 本地账号", authed?.accountLabel)

        val unauthed = AcpCliAuthProbe.parseProbeOutput("UNAUTH\n")
        assertEquals("unauthenticated", unauthed?.state)
        assertNull(unauthed?.accountLabel)
    }

    @Test
    fun `baseCliCommandWithoutAcp preserves npx package args while stripping acp flags`() {
        val cmd = listOf("npx", "--prefix", "/root/.agclio/acp/codebuddy-code/2.190.0", "-y", "@tencent-ai/codebuddy-code@2.190.0", "--acp")
        assertEquals(
            listOf("/usr/bin/npx", "--prefix", "/root/.agclio/acp/codebuddy-code/2.190.0", "-y", "@tencent-ai/codebuddy-code@2.190.0"),
            AcpCliAuthProbe.baseCliCommandWithoutAcp(cmd, "/usr/bin/npx"),
        )
        assertEquals(
            listOf("/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy"),
            AcpCliAuthProbe.baseCliCommandWithoutAcp(
                listOf("/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy", "--acp"),
                "/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy",
            ),
        )
    }

    @Test
    fun `terminalCommandForAuthMethod strips acp flag when method has no explicit command`() {
        assertEquals(
            listOf("/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy", "login"),
            AcpCliAuthProbe.terminalCommandForAuthMethod(
                providerCommand = listOf("/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy", "--acp"),
                methodCommand = emptyList(),
                methodArgs = listOf("login"),
                resolvedBin = "/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy",
            ),
        )
        assertEquals(
            listOf("/usr/bin/codebuddy", "auth", "login"),
            AcpCliAuthProbe.terminalCommandForAuthMethod(
                providerCommand = listOf("/root/.agclio/acp/codebuddy-code/2.190.0/node_modules/.bin/codebuddy", "--acp"),
                methodCommand = listOf("codebuddy", "auth"),
                methodArgs = listOf("login"),
                resolvedBin = "/usr/bin/codebuddy",
            ),
        )
    }

    @Test
    fun `extractAcpSignInUrl extracts oauth url from async json-rpc notification payloads`() {
        val payload = Json.parseToJsonElement(
            """
            {
              "jsonrpc": "2.0",
              "method": "auth/url",
              "params": {
                "authUrl": "https://copilot.tencent.com/login?state=abc123&callback=http%3A%2F%2F127.0.0.1%3A9000",
                "message": "Open browser to complete sign in"
              }
            }
            """.trimIndent(),
        )
        assertEquals(
            "https://copilot.tencent.com/login?state=abc123&callback=http%3A%2F%2F127.0.0.1%3A9000",
            extractAcpSignInUrl(payload),
        )

        val nested = Json.parseToJsonElement(
            """{"params":{"data":{"verificationUriComplete":"https://auth.example.com/device?code=XYZ"}}}""",
        )
        assertEquals(
            "https://auth.example.com/device?code=XYZ",
            extractAcpSignInUrl(nested),
        )

        val noUrl = Json.parseToJsonElement("""{"jsonrpc":"2.0","method":"auth/status_update","params":{"state":"pending"}}""")
        assertNull(extractAcpSignInUrl(noUrl))
    }

    @Test
    fun `parseCodeBuddyUserInfoAuth handles authenticated and unauthenticated responses`() {
        val authed = parseCodeBuddyUserInfoAuth(
            Json.parseToJsonElement("""{"token":"tok_123","user":{"userNickname":"Alice"}}"""),
        )
        assertEquals("authenticated", authed?.get("state")?.toString()?.trim('"'))
        assertEquals("Alice", authed?.get("email")?.toString()?.trim('"'))

        val unauthed = parseCodeBuddyUserInfoAuth(
            Json.parseToJsonElement("""{"isLoggedIn":false}"""),
        )
        assertEquals("unauthenticated", unauthed?.get("state")?.toString()?.trim('"'))

        val emptyObj = parseCodeBuddyUserInfoAuth(Json.parseToJsonElement("""{}"""))
        assertEquals("unauthenticated", emptyObj?.get("state")?.toString()?.trim('"'))
    }
}
