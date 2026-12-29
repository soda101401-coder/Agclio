package com.agclio.data.backup.remote

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Pure OAuth 2.0 + PKCE (S256) authorization helper for Google Drive API v3.
 *
 * - Strictly requests the non-sensitive `drive.file` scope (no CASA audit required).
 * - Uses loopback IP (`http://127.0.0.1:<ephemeral_port>/oauth2/callback`) per RFC 8252 so
 *   zero GMS dependency, zero hardcoded client IDs, and full compatibility across all Android ROMs.
 */
object GoogleDriveOAuth {
    const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val CALLBACK_PATH = "/oauth2/callback"
    private const val AUTH_TIMEOUT_MS = 180_000

    data class TokenResult(
        val accessToken: String,
        val refreshToken: String,
        val expiresAtMs: Long,
    )

    internal data class CallbackParams(
        val code: String?,
        val state: String?,
        val error: String?,
    )

    internal fun generateRandomUrlSafe(byteCount: Int = 32): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return encodeBase64UrlNoPad(bytes)
    }

    internal fun codeChallengeS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return encodeBase64UrlNoPad(digest)
    }

    internal fun buildAuthorizationUrl(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
    ): String {
        fun enc(v: String) = URLEncoder.encode(v, Charsets.UTF_8.name())
        return "$AUTH_ENDPOINT?" +
            "client_id=${enc(clientId.trim())}" +
            "&redirect_uri=${enc(redirectUri)}" +
            "&response_type=code" +
            "&scope=${enc(SCOPE_DRIVE_FILE)}" +
            "&code_challenge=${enc(codeChallenge)}" +
            "&code_challenge_method=S256" +
            "&access_type=offline" +
            "&prompt=consent" +
            "&state=${enc(state)}"
    }

    internal fun parseCallbackQuery(requestLine: String): CallbackParams {
        val pathAndQuery = requestLine.split(' ').getOrNull(1).orEmpty()
        val query = pathAndQuery.substringAfter('?', "")
        if (query.isEmpty()) return CallbackParams(null, null, null)
        var code: String? = null
        var state: String? = null
        var error: String? = null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8.name())
            val v = URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8.name())
            when (k) {
                "code" -> code = v
                "state" -> state = v
                "error" -> error = v
            }
        }
        return CallbackParams(code = code, state = state, error = error)
    }

    /**
     * Launches the system browser for Google OAuth consent and awaits the loopback callback on
     * `127.0.0.1`, then exchanges the authorization code for an offline `refresh_token`.
     */
    suspend fun authorizeInBrowser(
        context: Context,
        clientId: String,
        clientSecret: String = "",
        client: OkHttpClient = defaultBackupHttpClient(),
    ): Result<TokenResult> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanClientId = clientId.trim()
            require(cleanClientId.isNotEmpty()) { "请先填写 Google OAuth Client ID" }

            val verifier = generateRandomUrlSafe(48)
            val challenge = codeChallengeS256(verifier)
            val expectedState = generateRandomUrlSafe(24)

            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = AUTH_TIMEOUT_MS
                val redirectUri = "http://127.0.0.1:${server.localPort}$CALLBACK_PATH"
                val authUrl = buildAuthorizationUrl(cleanClientId, redirectUri, challenge, expectedState)

                val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.applicationContext.startActivity(launchIntent)

                val params = try {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                        val requestLine = reader.readLine().orEmpty()
                        val parsed = parseCallbackQuery(requestLine)
                        val ok = parsed.error.isNullOrBlank() &&
                            !parsed.code.isNullOrBlank() &&
                            parsed.state == expectedState
                        val html = if (ok) {
                            "<!doctype html><meta charset='utf-8'><title>Agclio</title>" +
                                "<body style='font-family:sans-serif;text-align:center;padding:48px 20px'>" +
                                "<h2>Google Drive 授权成功</h2><p>请返回 Agclio 保存并同步。</p></body>"
                        } else {
                            "<!doctype html><meta charset='utf-8'><title>Agclio</title>" +
                                "<body style='font-family:sans-serif;text-align:center;padding:48px 20px'>" +
                                "<h2>授权未完成</h2><p>请返回 Agclio 重试。</p></body>"
                        }
                        val bodyBytes = html.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.US_ASCII))
                            write(bodyBytes)
                            flush()
                        }
                        parsed
                    }
                } catch (_: SocketTimeoutException) {
                    throw IOException("Google 授权超时，请重新点击授权并在浏览器中完成登录")
                }

                if (!params.error.isNullOrBlank()) {
                    throw IOException("Google 授权已取消或失败：${params.error}")
                }
                if (params.state != expectedState) {
                    throw IOException("OAuth 状态校验失败，请重试")
                }
                val code = params.code?.takeIf { it.isNotBlank() }
                    ?: throw IOException("未收到授权码，请重试")

                exchangeAuthorizationCode(
                    client = client,
                    clientId = cleanClientId,
                    clientSecret = clientSecret.trim(),
                    code = code,
                    codeVerifier = verifier,
                    redirectUri = redirectUri,
                )
            }
        }
    }

    internal fun exchangeAuthorizationCode(
        client: OkHttpClient,
        clientId: String,
        clientSecret: String,
        code: String,
        codeVerifier: String,
        redirectUri: String,
    ): TokenResult {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("code", code)
            .add("code_verifier", codeVerifier)
            .add("redirect_uri", redirectUri)
            .apply {
                if (clientSecret.isNotBlank()) add("client_secret", clientSecret)
            }
            .build()
        val req = Request.Builder().url(TOKEN_ENDPOINT).post(form).build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("换取 Google 令牌失败 (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val json = JSONObject(raw)
            val access = json.optString("access_token").trim()
            val refresh = json.optString("refresh_token").trim()
            val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            if (access.isEmpty() || refresh.isEmpty()) {
                throw IOException("Google 未返回离线 refresh_token，请重新确认授权")
            }
            return TokenResult(
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            )
        }
    }

    internal fun refreshAccessToken(
        client: OkHttpClient,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
    ): Pair<String, Long> {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId.trim())
            .add("refresh_token", refreshToken.trim())
            .apply {
                if (clientSecret.isNotBlank()) add("client_secret", clientSecret.trim())
            }
            .build()
        val req = Request.Builder().url(TOKEN_ENDPOINT).post(form).build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("刷新 Google Drive 令牌失败 (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val json = JSONObject(raw)
            val access = json.optString("access_token").trim()
            val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            if (access.isEmpty()) throw IOException("刷新 Google Drive 令牌响应缺少 access_token")
            return access to (System.currentTimeMillis() + expiresIn * 1000L)
        }
    }

    private fun encodeBase64UrlNoPad(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
