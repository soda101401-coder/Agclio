package ai.antigem.data.automation.skydive

import ai.antigem.data.local.AgentPersistentStorage
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * Reuses Agclio's Codex OAuth credentials (`codex/auth.json`) for GPT Skydive signaling.
 * Supports both nested `tokens.{access_token, id_token, account_id}` and flat layouts.
 */
data class SkydiveCredentials(
    val accessToken: String,
    val accountId: String?,
) {
    companion object {
        private val ACCOUNT_FORMAT = Regex("[A-Za-z0-9_-]{1,128}")

        fun loadFromCodex(context: Context): SkydiveCredentials? {
            val authFile = File(
                AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CODEX),
                "auth.json",
            )
            if (!authFile.isFile || authFile.length() <= 0L) return null
            val raw = runCatching { authFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            return parseAuthJson(raw)
        }

        internal fun parseAuthJson(raw: String): SkydiveCredentials? {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val tokens = root.optJSONObject("tokens")
            val accessToken = listOf(
                tokens?.optString("access_token"),
                root.optString("access_token"),
                tokens?.optString("token"),
                root.optString("token"),
            ).firstOrNull { !it.isNullOrBlank() }?.trim() ?: return null

            val idToken = listOf(
                tokens?.optString("id_token"),
                root.optString("id_token"),
            ).firstOrNull { !it.isNullOrBlank() }?.trim()

            val explicitAccount = listOf(
                tokens?.optString("account_id"),
                root.optString("account_id"),
                tokens?.optString("chatgpt_account_id"),
                root.optString("chatgpt_account_id"),
            ).firstOrNull { !it.isNullOrBlank() }?.trim()?.takeIf(ACCOUNT_FORMAT::matches)

            val accountId = explicitAccount
                ?: extractWorkspaceAccountId(accessToken)
                ?: idToken?.let(::extractWorkspaceAccountId)

            return SkydiveCredentials(accessToken = accessToken, accountId = accountId)
        }

        internal fun extractWorkspaceAccountId(jwt: String): String? {
            val parts = jwt.split('.', limit = 4)
            if (parts.size != 3) return null
            return runCatching {
                val payload = String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
                val auth = JSONObject(payload).optJSONObject("https://api.openai.com/auth")
                auth?.optString("chatgpt_account_id")
                    ?.trim()
                    ?.takeIf(ACCOUNT_FORMAT::matches)
            }.getOrNull()
        }
    }
}
