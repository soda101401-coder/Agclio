package com.agclio.data.local

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Active loopback OAuth 2.1 authorization session started by the Rust bridge. */
data class SharedMcpOAuthSession(
    val sessionId: String,
    val authorizationUrl: String,
    val redirectUri: String,
    val clientId: String,
    val clientSecret: String?,
    val issuer: String?,
    val tokenEndpoint: String,
    val revocationEndpoint: String? = null,
    val resource: String,
    val scope: String?
)

/**
 * Android host bridge client for remote HTTP MCP OAuth 2.1 flows.
 * Protocol discovery, PKCE S256, dynamic client registration, loopback callback
 * handling, and single-flight token refresh execute in the Rust local-bridge.
 */
object SharedMcpOAuthClient {
    private const val CAPABILITY = "mcp-oauth-v1"

    suspend fun startAuthorization(
        context: Context,
        serverUrl: String,
        clientId: String? = null,
        clientSecret: String? = null,
        scope: String? = null
    ): SharedMcpOAuthSession = withContext(Dispatchers.IO) {
        val binding = PublicServiceBinding.acquire(context.applicationContext, CAPABILITY)
        val payload = JSONObject().put("serverUrl", serverUrl.trim())
        if (!clientId.isNullOrBlank()) payload.put("clientId", clientId.trim())
        if (!clientSecret.isNullOrBlank()) payload.put("clientSecret", clientSecret.trim())
        if (!scope.isNullOrBlank()) payload.put("scope", scope.trim())
        payload.put("clientName", "Agclio")

        val result = binding.call("/api/local/mcp-oauth/start", payload, timeoutSeconds = 30L)
        SharedMcpOAuthSession(
            sessionId = result.getString("sessionId"),
            authorizationUrl = result.getString("authorizationUrl"),
            redirectUri = result.getString("redirectUri"),
            clientId = result.getString("clientId"),
            clientSecret = result.optString("clientSecret").takeIf { !result.isNull("clientSecret") && it.isNotBlank() },
            issuer = result.optString("issuer").takeIf { !result.isNull("issuer") && it.isNotBlank() },
            tokenEndpoint = result.getString("tokenEndpoint"),
            revocationEndpoint = result.optString("revocationEndpoint").takeIf { !result.isNull("revocationEndpoint") && it.isNotBlank() },
            resource = result.getString("resource"),
            scope = result.optString("scope").takeIf { !result.isNull("scope") && it.isNotBlank() }
        )
    }

    suspend fun awaitAndSave(
        context: Context,
        mcpId: String,
        serverUrl: String,
        session: SharedMcpOAuthSession,
        timeoutSeconds: Long = 180L
    ): SharedMcpOAuthRecord = withContext(Dispatchers.IO) {
        val clampedTimeout = timeoutSeconds.coerceIn(10L, 300L)
        val binding = PublicServiceBinding.acquire(context.applicationContext, CAPABILITY)
        val payload = JSONObject()
            .put("sessionId", session.sessionId)
            .put("timeoutSeconds", clampedTimeout)

        val result = binding.call(
            path = "/api/local/mcp-oauth/await",
            body = payload,
            timeoutSeconds = clampedTimeout + 20L
        )
        val nowSec = System.currentTimeMillis() / 1000L
        val expiresIn = if (result.has("expiresIn") && !result.isNull("expiresIn")) {
            result.optLong("expiresIn", 0L).takeIf { it > 0L }
        } else {
            null
        }
        val record = SharedMcpOAuthRecord(
            mcpId = mcpId,
            serverUrl = serverUrl.trim(),
            accessToken = result.getString("accessToken"),
            refreshToken = result.optString("refreshToken").takeIf { !result.isNull("refreshToken") && it.isNotBlank() },
            tokenType = result.optString("tokenType").ifBlank { "Bearer" },
            expiresAtEpochSec = SharedMcpOAuthStore.computeExpiresAtEpochSec(nowSec, expiresIn),
            scope = result.optString("scope").takeIf { !result.isNull("scope") && it.isNotBlank() } ?: session.scope,
            clientId = result.optString("clientId").ifBlank { session.clientId },
            clientSecret = result.optString("clientSecret").takeIf { !result.isNull("clientSecret") && it.isNotBlank() }
                ?: session.clientSecret,
            tokenEndpoint = result.optString("tokenEndpoint").ifBlank { session.tokenEndpoint },
            revocationEndpoint = result.optString("revocationEndpoint").takeIf { !result.isNull("revocationEndpoint") && it.isNotBlank() } ?: session.revocationEndpoint,
            issuer = result.optString("issuer").takeIf { !result.isNull("issuer") && it.isNotBlank() } ?: session.issuer,
            resource = result.optString("resource").takeIf { !result.isNull("resource") && it.isNotBlank() } ?: session.resource,
            updatedAtEpochSec = nowSec
        )
        SharedMcpOAuthStore.save(context, record)
        record
    }

    suspend fun cancelAuthorization(context: Context, sessionId: String) = withContext(Dispatchers.IO) {
        runCatching {
            val binding = PublicServiceBinding.acquire(context.applicationContext, CAPABILITY)
            binding.call(
                path = "/api/local/mcp-oauth/cancel",
                body = JSONObject().put("sessionId", sessionId),
                timeoutSeconds = 10L
            )
        }
        Unit
    }

    suspend fun refreshAndSave(
        context: Context,
        mcpId: String,
        serverUrl: String
    ): SharedMcpOAuthRecord = withContext(Dispatchers.IO) {
        val existing = checkNotNull(SharedMcpOAuthStore.get(context, mcpId, serverUrl.trim())) {
            "No OAuth authorization found for this MCP server"
        }
        val refreshToken = checkNotNull(existing.refreshToken?.takeIf { it.isNotBlank() }) {
            "This MCP OAuth authorization does not have a refresh token; re-authorize instead"
        }
        val binding = PublicServiceBinding.acquire(context.applicationContext, CAPABILITY)
        val payload = JSONObject()
            .put("serverKey", "$mcpId|${existing.serverUrl}")
            .put("tokenEndpoint", existing.tokenEndpoint)
            .put("refreshToken", refreshToken)
            .put("clientId", existing.clientId)
        if (!existing.clientSecret.isNullOrBlank()) payload.put("clientSecret", existing.clientSecret)
        if (!existing.resource.isNullOrBlank()) payload.put("resource", existing.resource)
        if (!existing.scope.isNullOrBlank()) payload.put("scope", existing.scope)

        val result = binding.call("/api/local/mcp-oauth/refresh", payload, timeoutSeconds = 30L)
        val nowSec = System.currentTimeMillis() / 1000L
        val expiresIn = if (result.has("expiresIn") && !result.isNull("expiresIn")) {
            result.optLong("expiresIn", 0L).takeIf { it > 0L }
        } else {
            null
        }
        val rotatedRefresh = result.optString("refreshToken")
            .takeIf { !result.isNull("refreshToken") && it.isNotBlank() }
            ?: refreshToken
        val updated = existing.copy(
            accessToken = result.getString("accessToken"),
            refreshToken = rotatedRefresh,
            tokenType = result.optString("tokenType").ifBlank { existing.tokenType },
            expiresAtEpochSec = SharedMcpOAuthStore.computeExpiresAtEpochSec(nowSec, expiresIn),
            scope = result.optString("scope").takeIf { !result.isNull("scope") && it.isNotBlank() } ?: existing.scope,
            updatedAtEpochSec = nowSec
        )
        SharedMcpOAuthStore.save(context, updated)
        updated
    }

    fun openAuthorizationInBrowser(context: Context, authorizationUrl: String) {
        val uri = Uri.parse(authorizationUrl.trim())
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        val allowed = scheme == "https" || (scheme == "http" && host in setOf("127.0.0.1", "localhost", "::1"))
        require(allowed) { "Unsupported OAuth authorization URL scheme" }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(intent)
    }

    suspend fun revokeBestEffort(context: Context, record: SharedMcpOAuthRecord) = withContext(Dispatchers.IO) {
        val endpoint = record.revocationEndpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext
        val binding = runCatching { PublicServiceBinding.acquire(context.applicationContext, CAPABILITY) }.getOrNull()
            ?: return@withContext
        val tokensToRevoke = buildList {
            record.refreshToken?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it to "refresh_token") }
            record.accessToken.trim().takeIf { it.isNotEmpty() }?.let { add(it to "access_token") }
        }
        for ((token, hint) in tokensToRevoke) {
            runCatching {
                val payload = JSONObject()
                    .put("revocationEndpoint", endpoint)
                    .put("token", token)
                    .put("tokenTypeHint", hint)
                    .put("clientId", record.clientId)
                if (!record.clientSecret.isNullOrBlank()) payload.put("clientSecret", record.clientSecret)
                binding.call("/api/local/mcp-oauth/revoke", payload, timeoutSeconds = 10L)
            }
        }
    }

    suspend fun refreshExpiringTokens(
        context: Context,
        remoteServers: List<Pair<String, String>>,
        refreshSkewSec: Long = 300L
    ): Map<String, SharedMcpOAuthRecord> = withContext(Dispatchers.IO) {
        if (remoteServers.isEmpty()) return@withContext emptyMap()
        val stored = runCatching { SharedMcpOAuthStore.readAll(context) }.getOrDefault(emptyMap())
        val nowSec = System.currentTimeMillis() / 1000L
        buildMap {
            for ((mcpId, rawUrl) in remoteServers) {
                val url = rawUrl.trim()
                val record = stored[mcpId]?.takeIf { it.serverUrl == url } ?: continue
                if (record.refreshToken.isNullOrBlank()) continue
                val status = record.statusAt(nowSec, refreshSkewSec)
                if (status == SharedMcpOAuthStatus.EXPIRING_SOON || status == SharedMcpOAuthStatus.EXPIRED) {
                    runCatching { refreshAndSave(context, mcpId, url) }.getOrNull()?.let { refreshed ->
                        put(mcpId, refreshed)
                    }
                }
            }
        }
    }
}
