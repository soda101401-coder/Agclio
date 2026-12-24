package ai.antigem.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The catalog remains the single transaction and source of definitions.
 * Encrypt only native header/env values on Android; the Rust writer sees
 * opaque ciphertext. This follows the existing SIWC AndroidKeyStore model
 * with an independent key alias and authenticated record identity.
 */
internal object SharedMcpCredentials {
    private const val ALIAS = "agclio-shared-mcp-v1"
    private const val FIELD = "credential_v1"
    private const val MAX_BYTES = 2 * 1024 * 1024

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Shared MCP credential key unavailable; existing catalog preserved" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun id(record: JSONObject): String =
        record.getString("id").also { require(it.matches(Regex("[a-f0-9]{32}"))) }

    private fun map(record: JSONObject, field: String): JSONObject {
        val value = if (record.has(field)) record.getJSONObject(field) else JSONObject()
        require(value.keys().asSequence().all { value.get(it) is String }) { "Invalid MCP credential fields" }
        return value
    }

    private fun field(record: JSONObject): String =
        if (record.optString("url").isNotBlank()) "headers" else "env"

    private fun aad(record:JSONObject,version:Int):ByteArray{
        val prefix="Agclio shared MCP v$version|"+id(record)+"|"+field(record)
        if(version==1)return prefix.toByteArray(Charsets.UTF_8)
        val source=if(field(record)=="headers")JSONArray().put(record.getString("url"))else record.getJSONArray("command")
        return (prefix+"|"+source.toString()).toByteArray(Charsets.UTF_8)
    }
    fun needsUpgrade(array:JSONArray):Boolean=records(array).any{it.has(FIELD)&&Base64.decode(it.getString(FIELD),Base64.NO_WRAP).firstOrNull()==1.toByte()}

    private fun records(array: JSONArray): Sequence<JSONObject> =
        (0 until array.length()).asSequence().map { array.getJSONObject(it) }

    fun encrypted(array: JSONArray): Boolean = records(array).any { it.has(FIELD) }

    fun plaintext(array: JSONArray): Boolean = records(array).any {
        map(it, "headers").length() != 0 || map(it, "env").length() != 0
    }

    fun reveal(array: JSONArray): JSONArray {
        val output = JSONArray(array.toString())
        for (record in records(output)) {
            if (!record.has(FIELD)) continue
            require(map(record, "headers").length() == 0 && map(record, "env").length() == 0) {
                "Mixed encrypted and plaintext MCP credentials"
            }
            val payload = record.get(FIELD) as? String ?: error("Invalid MCP credential envelope")
            require(payload.length <= MAX_BYTES)
            val bytes = Base64.decode(payload, Base64.NO_WRAP)
            require(bytes.size in 29..MAX_BYTES && bytes[0] in byteArrayOf(1,2)) { "Invalid MCP credential envelope" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            cipher.updateAAD(aad(record,bytes[0].toInt()))
            val decoded = JSONObject(cipher.doFinal(bytes.copyOfRange(13, bytes.size)).toString(Charsets.UTF_8))
            require(decoded.length() > 0 && decoded.keys().asSequence().all { decoded.get(it) is String }) {
                "Invalid decrypted MCP credential fields"
            }
            record.put(field(record), decoded)
            record.remove(FIELD)
        }
        return output
    }

    fun protect(array: JSONArray, requireExistingKey: Boolean): JSONArray {
        val output = JSONArray(array.toString())
        for (record in records(output)) {
            require(!record.has(FIELD)) { "Unexpected encrypted input" }
            val active = field(record)
            val values = map(record, active)
            require(map(record, if (active == "headers") "env" else "headers").length() == 0) {
                "Invalid mixed MCP credential fields"
            }
            if (values.length() == 0) continue
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(!requireExistingKey))
            cipher.updateAAD(aad(record,2))
            check(cipher.iv.size == 12)
            val bytes = byteArrayOf(2) + cipher.iv + cipher.doFinal(values.toString().toByteArray(Charsets.UTF_8))
            record.put(FIELD, Base64.encodeToString(bytes, Base64.NO_WRAP))
            record.put(active, JSONObject())
        }
        return output
    }
}
