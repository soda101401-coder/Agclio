package com.agclio.data.preferences

import android.content.Context
import android.content.SharedPreferences
import com.agclio.data.local.KeystoreSecretPrefs
import org.json.JSONObject

/**
 * Each SSH key/passphrase or edge header pair is one encrypted host value.
 * The verified AndroidKeyStore store is the sole owner of the new persisted pair.
 */
internal class AuthHostSecretPrefs(
    private val context: Context,
    private val legacyPrefs: SharedPreferences,
) {
    private val namespace = "auth-host"
    private val ssh = arrayOf("ssh_private_key", "ssh_key_passphrase")
    private val edge = arrayOf("edge_header_name", "edge_header_value")

    fun sshValues(): Pair<String, String> = read("ssh-key", ssh)
    fun edgeValues(): Pair<String, String> = read("edge-header", edge)

    fun saveSsh(privateKey: String, passphrase: String, onSaved: () -> Unit) =
        save("ssh-key", ssh, privateKey to passphrase, onSaved)

    fun saveEdge(name: String, value: String, onSaved: () -> Unit) =
        save("edge-header", edge, name to value, onSaved)

    fun migrateLegacy() {
        runCatching { migrate("ssh-key", ssh) }
        runCatching { migrate("edge-header", edge) }
    }

    private fun legacy(keys: Array<String>): Map<String, String> = keys.mapNotNull { key ->
        legacyPrefs.getString(key, null)?.let { key to it }
    }.toMap()

    private fun encrypted(slot: String, keys: Array<String>): Pair<String, String>? =
        runCatching {
            val value = KeystoreSecretPrefs.get(context, namespace, slot)
            if (value.isEmpty()) return null
            val json = JSONObject(value)
            json.getString(keys[0]) to json.getString(keys[1])
        }.getOrNull()

    private fun read(slot: String, keys: Array<String>): Pair<String, String> =
        encrypted(slot, keys) ?: (legacyPrefs.getString(keys[0], null).orEmpty() to
            legacyPrefs.getString(keys[1], null).orEmpty())

    private fun persist(slot: String, keys: Array<String>, values: Pair<String, String>) {
        val encoded = JSONObject().put(keys[0], values.first).put(keys[1], values.second).toString()
        KeystoreSecretPrefs.set(context, namespace, slot, encoded)
        check(encrypted(slot, keys) == values) { "无法验证已保存的加密凭据" }
    }

    private fun scrub(exactLegacy: Map<String, String>) {
        if (exactLegacy.isEmpty()) return
        val editor = legacyPrefs.edit()
        for ((key, value) in exactLegacy) {
            if (legacyPrefs.getString(key, null) == value) editor.remove(key)
        }
        editor.commit()
    }

    @Synchronized
    private fun save(slot: String, keys: Array<String>, values: Pair<String, String>, onSaved: () -> Unit) {
        val old = legacy(keys)
        persist(slot, keys, values)
        onSaved()
        scrub(old)
    }

    @Synchronized
    private fun migrate(slot: String, keys: Array<String>) {
        val old = legacy(keys)
        val current = encrypted(slot, keys)
        val desired = migrationPair(keys, old, current, KeystoreSecretPrefs.hasSavedEnvelope(context, namespace, slot))
            ?: return
        runCatching {
            persist(slot, keys, desired)
            scrub(old)
        }
    }
}

/** Preserve unreadable encrypted or conflicting legacy entries; never guess which secret is newest. */
internal fun migrationPair(
    keys: Array<String>,
    legacy: Map<String, String>,
    current: Pair<String, String>?,
    hasEnvelope: Boolean,
): Pair<String, String>? {
    if (legacy.isEmpty() || (current == null && hasEnvelope)) return null
    if (current != null && legacy.any { (key, value) ->
        value != (if (key == keys[0]) current.first else current.second)
    }) return null
    return current ?: (legacy[keys[0]].orEmpty() to legacy[keys[1]].orEmpty())
}
