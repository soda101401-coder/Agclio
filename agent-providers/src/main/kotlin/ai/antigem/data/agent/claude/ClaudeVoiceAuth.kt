package ai.antigem.data.agent.claude

import ai.antigem.data.local.RuntimeEnvironments
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

private val claudeVoiceAuthJson = Json { ignoreUnknownKeys = true }
private const val EXPIRY_REFRESH_BUFFER_MS = 120_000L

private data class ClaudeOAuthCreds(val accessToken: String, val expiresAtMs: Long)

private fun parseCredentialsFile(credFile: File?): Result<ClaudeOAuthCreds> {
    if (credFile == null || !credFile.isFile || credFile.length() == 0L) {
        return Result.failure(
            IllegalStateException("Sign in to Claude.ai in Claude Code first (API-key logins are not supported).")
        )
    }
    return runCatching {
        val root = claudeVoiceAuthJson.parseToJsonElement(credFile.readText(Charsets.UTF_8)) as? JsonObject
        val oauth = root?.get("claudeAiOauth")?.jsonObject
        val token = oauth?.get("accessToken")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val expiresAt = oauth?.get("expiresAt")?.jsonPrimitive?.longOrNull ?: 0L
        if (token.isEmpty()) {
            error("Claude voice requires a Claude.ai sign-in (API-key logins are not supported).")
        }
        ClaudeOAuthCreds(accessToken = token, expiresAtMs = expiresAt)
    }
}

/**
 * Reads the active local Claude Code CLI's Claude.ai OAuth access token from `~/.claude/.credentials.json`
 * via the current runtime's host-file mapping. If the token is within 2 minutes of expiry, triggers
 * [refreshAuth] (e.g. `claude auth status --json`) and re-reads the credentials file, matching AntiGem.
 * Never logs the token value.
 */
suspend fun readClaudeOAuthAccessToken(
    context: Context,
    refreshAuth: (suspend () -> Unit)? = null
): Result<String> {
    val runtime = runCatching { RuntimeEnvironments.current(context) }.getOrNull()
        ?: return Result.failure(IllegalStateException("No active Linux runtime for Claude Code."))
    val credFile = runCatching {
        RuntimeEnvironments.guestHostFile(context, runtime, "/root/.claude/.credentials.json")
    }.getOrNull()
    var parsed = parseCredentialsFile(credFile)
    val initial = parsed.getOrNull()
    if (initial != null && refreshAuth != null &&
        initial.expiresAtMs > 0L &&
        initial.expiresAtMs <= System.currentTimeMillis() + EXPIRY_REFRESH_BUFFER_MS
    ) {
        runCatching { refreshAuth() }
        val refreshedFile = runCatching {
            RuntimeEnvironments.guestHostFile(context, runtime, "/root/.claude/.credentials.json")
        }.getOrNull()
        val reParsed = parseCredentialsFile(refreshedFile)
        if (reParsed.isSuccess) parsed = reParsed
    }
    return parsed.map { it.accessToken }
}
