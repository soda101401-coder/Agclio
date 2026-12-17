package ai.antigem.data.agent.claude

import ai.antigem.data.local.RuntimeEnvironments
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val claudeVoiceAuthJson = Json { ignoreUnknownKeys = true }

/**
 * Reads the active local Claude Code CLI's Claude.ai OAuth access token from `~/.claude/.credentials.json`
 * via the current runtime's host-file mapping. Never logs the token value.
 */
fun readClaudeOAuthAccessToken(context: Context): Result<String> {
    val runtime = runCatching { RuntimeEnvironments.current(context) }.getOrNull()
        ?: return Result.failure(IllegalStateException("No active Linux runtime for Claude Code."))
    val credFile = runCatching {
        RuntimeEnvironments.guestHostFile(context, runtime, "/root/.claude/.credentials.json")
    }.getOrNull()
    if (credFile == null || !credFile.isFile || credFile.length() == 0L) {
        return Result.failure(
            IllegalStateException("Sign in to Claude.ai in Claude Code first (API-key logins are not supported).")
        )
    }
    return runCatching {
        val root = claudeVoiceAuthJson.parseToJsonElement(credFile.readText(Charsets.UTF_8)) as? JsonObject
        val token = root?.get("claudeAiOauth")?.jsonObject
            ?.get("accessToken")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (token.isEmpty()) {
            error("Claude voice requires a Claude.ai sign-in (API-key logins are not supported).")
        }
        token
    }
}
