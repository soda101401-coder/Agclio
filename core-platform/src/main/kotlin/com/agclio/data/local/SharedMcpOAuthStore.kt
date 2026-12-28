package com.agclio.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypted per-MCP OAuth 2.1 token record bound to its MCP ID and remote URL. */
data class SharedMcpOAuthRecord(
    val mcpId: String,
    val serverUrl: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val tokenType: String = "Bearer",
    val expiresAtEpochSec: Long? = null,
    val scope: String? = null,
    val clientId: String,
    val clientSecret: String? = null,
    val tokenEndpoint: String,
    val revocationEndpoint: String? = null,
    val issuer: String? = null,
    val resource: String? = null,
    val updatedAtEpochSec: Long = 0L
) {
    fun statusAt(nowEpochSec: Long, refreshSkewSec: Long = 120L): SharedMcpOAuthStatus {
        val exp = expiresAtEpochSec ?: return SharedMcpOAuthStatus.AUTHORIZED
        return when {
            nowEpochSec >= exp -> SharedMcpOAuthStatus.EXPIRED
            nowEpochSec + refreshSkewSec >= exp -> SharedMcpOAuthStatus.EXPIRING_SOON
            else -> SharedMcpOAuthStatus.AUTHORIZED
        }
    }

    fun authorizationHeaderValue(): String {
        val scheme = tokenType.trim().ifEmpty { "Bearer" }
        return "$scheme $accessToken"
    }
}

enum class SharedMcpOAuthStatus {
    NONE,
    AUTHORIZED,
    EXPIRING_SOON,
    EXPIRED
}

/**
 * AndroidKeyStore AES-256-GCM encrypted store for remote HTTP MCP OAuth 2.1 tokens.
 * Tokens are never persisted in plaintext or sent to Rust disk storage.
 */
object SharedMcpOAuthStore {
    private const val ALIAS = "agclio-shared-mcp-oauth-v1"
    private const val FILE_NAME = "shared-mcp-oauth.json"
    private const val ENVELOPE_VERSION: Byte = 1
    private const val MAX_ENVELOPE_BYTES = 512 * 1024
    private val mutex = Mutex()

    internal fun computeExpiresAtEpochSec(nowEpochSec: Long, expiresInSec: Long?): Long? {
        if (expiresInSec == null || expiresInSec <= 0L) return null
        return nowEpochSec + expiresInSec
    }

    fun withAuthorizationHeader(
        existingHeaders: Map<String, String>,
        headerValue: String?
    ): Map<String, String> {
        val cleaned = existingHeaders.filterKeys { !it.equals("Authorization", ignoreCase = true) }
        return if (headerValue.isNullOrBlank()) {
            cleaned
        } else {
            cleaned + ("Authorization" to headerValue)
        }
    }

    internal fun encodeRecordJson(record: SharedMcpOAuthRecord): JSONObject = JSONObject().apply {
        put("mcpId", record.mcpId)
        put("serverUrl", record.serverUrl)
        put("accessToken", record.accessToken)
        if (!record.refreshToken.isNullOrBlank()) put("refreshToken", record.refreshToken)
        put("tokenType", record.tokenType.ifBlank { "Bearer" })
        if (record.expiresAtEpochSec != null) put("expiresAtEpochSec", record.expiresAtEpochSec)
        if (!record.scope.isNullOrBlank()) put("scope", record.scope)
        put("clientId", record.clientId)
        if (!record.clientSecret.isNullOrBlank()) put("clientSecret", record.clientSecret)
        put("tokenEndpoint", record.tokenEndpoint)
        if (!record.revocationEndpoint.isNullOrBlank()) put("revocationEndpoint", record.revocationEndpoint)
        if (!record.issuer.isNullOrBlank()) put("issuer", record.issuer)
        if (!record.resource.isNullOrBlank()) put("resource", record.resource)
        put("updatedAtEpochSec", record.updatedAtEpochSec)
    }

    internal fun decodeRecordJson(obj: JSONObject): SharedMcpOAuthRecord {
        val mcpId = obj.getString("mcpId").trim()
        val serverUrl = obj.getString("serverUrl").trim()
        val accessToken = obj.getString("accessToken").trim()
        val clientId = obj.getString("clientId").trim()
        val tokenEndpoint = obj.getString("tokenEndpoint").trim()
        require(mcpId.isNotEmpty() && serverUrl.isNotEmpty() && accessToken.isNotEmpty()) {
            "Invalid OAuth token record"
        }
        require(clientId.isNotEmpty() && tokenEndpoint.isNotEmpty()) {
            "OAuth token record missing client or endpoint"
        }
        return SharedMcpOAuthRecord(
            mcpId = mcpId,
            serverUrl = serverUrl,
            accessToken = accessToken,
            refreshToken = obj.optString("refreshToken").takeIf { !obj.isNull("refreshToken") && it.isNotBlank() },
            tokenType = obj.optString("tokenType").ifBlank { "Bearer" },
            expiresAtEpochSec = if (obj.has("expiresAtEpochSec") && !obj.isNull("expiresAtEpochSec")) {
                obj.getLong("expiresAtEpochSec")
            } else {
                null
            },
            scope = obj.optString("scope").takeIf { !obj.isNull("scope") && it.isNotBlank() },
            clientId = clientId,
            clientSecret = obj.optString("clientSecret").takeIf { !obj.isNull("clientSecret") && it.isNotBlank() },
            tokenEndpoint = tokenEndpoint,
            revocationEndpoint = obj.optString("revocationEndpoint").takeIf { !obj.isNull("revocationEndpoint") && it.isNotBlank() },
            issuer = obj.optString("issuer").takeIf { !obj.isNull("issuer") && it.isNotBlank() },
            resource = obj.optString("resource").takeIf { !obj.isNull("resource") && it.isNotBlank() },
            updatedAtEpochSec = obj.optLong("updatedAtEpochSec", 0L)
        )
    }

    private fun storeFile(context: Context): AtomicFile =
        AtomicFile(File(context.applicationContext.noBackupFilesDir, FILE_NAME))

    private fun secretKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Shared MCP OAuth key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    private fun aad(mcpId: String, serverUrl: String): ByteArray =
        "Agclio shared MCP OAuth v1|$mcpId|$serverUrl".toByteArray(Charsets.UTF_8)

    private fun encrypt(record: SharedMcpOAuthRecord): JSONObject {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(create = true))
        cipher.updateAAD(aad(record.mcpId, record.serverUrl))
        check(cipher.iv.size == 12)
        val plaintext = encodeRecordJson(record).toString().toByteArray(Charsets.UTF_8)
        val sealed = byteArrayOf(ENVELOPE_VERSION) + cipher.iv + cipher.doFinal(plaintext)
        return JSONObject()
            .put("mcpId", record.mcpId)
            .put("serverUrl", record.serverUrl)
            .put("envelope", Base64.encodeToString(sealed, Base64.NO_WRAP))
    }

    private fun decrypt(entry: JSONObject): SharedMcpOAuthRecord? {
        val mcpId = entry.optString("mcpId").trim()
        val serverUrl = entry.optString("serverUrl").trim()
        val encoded = entry.optString("envelope").trim()
        if (mcpId.isEmpty() || serverUrl.isEmpty() || encoded.isEmpty()) return null
        if (encoded.length > MAX_ENVELOPE_BYTES) return null
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        if (bytes.size < 29 || bytes[0] != ENVELOPE_VERSION) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(create = false), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(aad(mcpId, serverUrl))
        val json = JSONObject(cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8))
        val record = decodeRecordJson(json)
        return record.takeIf { it.mcpId == mcpId && it.serverUrl == serverUrl }
    }

    private fun readRawArray(file: AtomicFile): JSONArray {
        val text = try {
            file.readFully().toString(Charsets.UTF_8)
        } catch (_: FileNotFoundException) {
            return JSONArray()
        }
        return if (text.isBlank()) JSONArray() else JSONArray(text)
    }

    private fun writeRawArray(file: AtomicFile, entries: JSONArray) {
        val stream = file.startWrite()
        try {
            stream.write(entries.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
            file.baseFile.setReadable(false, false)
            file.baseFile.setReadable(true, true)
            file.baseFile.setWritable(false, false)
            file.baseFile.setWritable(true, true)
        } catch (t: Throwable) {
            file.failWrite(stream)
            throw t
        }
    }

    suspend fun readAll(context: Context): Map<String, SharedMcpOAuthRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entries = readRawArray(storeFile(context))
            buildMap {
                for (i in 0 until entries.length()) {
                    val obj = entries.optJSONObject(i) ?: continue
                    val record = runCatching { decrypt(obj) }.getOrNull() ?: continue
                    put(record.mcpId, record)
                }
            }
        }
    }

    suspend fun get(context: Context, mcpId: String, serverUrl: String): SharedMcpOAuthRecord? =
        readAll(context)[mcpId]?.takeIf { it.serverUrl == serverUrl }

    suspend fun save(context: Context, record: SharedMcpOAuthRecord): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = storeFile(context)
            val entries = readRawArray(file)
            val updated = JSONArray()
            for (i in 0 until entries.length()) {
                val obj = entries.optJSONObject(i) ?: continue
                if (obj.optString("mcpId") != record.mcpId) {
                    updated.put(obj)
                }
            }
            updated.put(encrypt(record))
            writeRawArray(file, updated)
        }
    }

    suspend fun remove(context: Context, mcpId: String): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = storeFile(context)
            val entries = readRawArray(file)
            val updated = JSONArray()
            var changed = false
            for (i in 0 until entries.length()) {
                val obj = entries.optJSONObject(i) ?: continue
                if (obj.optString("mcpId") == mcpId) {
                    changed = true
                } else {
                    updated.put(obj)
                }
            }
            if (changed) {
                writeRawArray(file, updated)
            }
        }
    }
}
