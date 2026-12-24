package ai.antigem.data.agent.paseo

import android.content.Context
import java.net.URI

enum class PaseoConnectionMode { AUTO, MANUAL }
enum class PaseoAuthMode { LOCAL_CREDENTIAL, PASSWORD, NONE }

data class PaseoConnectionConfig(
    val enabled: Boolean = true,
    val mode: PaseoConnectionMode = PaseoConnectionMode.AUTO,
    val endpoint: String = DEFAULT_ENDPOINT,
    val authMode: PaseoAuthMode = PaseoAuthMode.LOCAL_CREDENTIAL,
    val dataDirectory: String = "",
    val password: String? = null,
    val localCredential: String? = null,
    val startupPolicy: PaseoStartupPolicy = PaseoStartupPolicy.DISCOVERY_ONLY,
    val selection: PaseoSelectionState = PaseoSelectionState()
) {
    internal fun sameConnectionAs(other: PaseoConnectionConfig): Boolean =
        mode == other.mode && endpoint == other.endpoint && authMode == other.authMode &&
            dataDirectory == other.dataDirectory && password == other.password

    fun allowsExplicitNoAuth(): Boolean {
        val host = runCatching { URI(endpoint).host.orEmpty() }.getOrDefault("")
        return authMode == PaseoAuthMode.NONE && host in setOf("127.0.0.1", "localhost", "::1")
    }

    fun redactedDescription(): String =
        "mode=$mode endpoint=${endpoint.substringBefore('?')} auth=$authMode dataDirectory=${dataDirectory.ifBlank { "(auto)" }}"

    companion object {
        const val DEFAULT_ENDPOINT = "ws://127.0.0.1:6767/ws"
        fun default() = PaseoConnectionConfig()
    }
}

/** Persists Paseo connection choices in the same local preferences store used by the app. */
class PaseoConnectionPreferences(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): PaseoConnectionConfig {
        val mode = runCatching { PaseoConnectionMode.valueOf(prefs.getString(KEY_MODE, null).orEmpty()) }
            .getOrDefault(PaseoConnectionMode.AUTO)
        val auth = runCatching { PaseoAuthMode.valueOf(prefs.getString(KEY_AUTH, null).orEmpty()) }
            .getOrDefault(PaseoAuthMode.LOCAL_CREDENTIAL)
        return PaseoConnectionConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            mode = mode,
            endpoint = prefs.getString(KEY_ENDPOINT, PaseoConnectionConfig.DEFAULT_ENDPOINT) ?: PaseoConnectionConfig.DEFAULT_ENDPOINT,
            authMode = auth,
            dataDirectory = prefs.getString(KEY_DATA_DIRECTORY, "") ?: "",
            password = prefs.getString(KEY_PASSWORD, null),
            startupPolicy = PaseoStartupPolicy.fromStored(prefs.getString(KEY_STARTUP_POLICY, null)),
            selection = PaseoSelectionPersistence.decode(
                PaseoSelectionPersistence.keys().associateWith { key -> prefs.getString(key, null) }
            )
        )
    }

    fun pendingLegacyConfig(): PaseoConnectionConfig? = if(!prefs.getBoolean("rust_import_acknowledged",false) && listOf(KEY_ENABLED,KEY_MODE,KEY_ENDPOINT,KEY_AUTH,KEY_DATA_DIRECTORY,KEY_PASSWORD).any(prefs::contains)) load() else null

    /** A native receipt acknowledges migration, but the original legacy secret remains stored for recovery. */
    fun markLegacyConfigAcknowledged() { prefs.edit().putBoolean("rust_import_acknowledged",true).commit() }

    fun saveSelection(selection: PaseoSelectionState) {
        val editor = prefs.edit()
        val encoded = PaseoSelectionPersistence.encode(selection)
        PaseoSelectionPersistence.keys().forEach { key -> val value=encoded[key]; if(value==null)editor.remove(key) else editor.putString(key,value) }
        editor.apply()
    }

    fun save(config: PaseoConnectionConfig) {
        require(config.endpoint.startsWith("ws://") || config.endpoint.startsWith("wss://")) { "Paseo 地址必须使用 ws:// 或 wss://" }
        require(config.authMode != PaseoAuthMode.NONE || config.allowsExplicitNoAuth()) {
            "无认证模式仅允许用于本机 Paseo Daemon"
        }
        val editor = prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_MODE, config.mode.name)
            .putString(KEY_ENDPOINT, config.endpoint.trim())
            .putString(KEY_AUTH, config.authMode.name)
            .putString(KEY_DATA_DIRECTORY, config.dataDirectory.trim())
            .putString(KEY_PASSWORD, config.password.orEmpty().ifBlank { null })
            .putString(KEY_STARTUP_POLICY, config.startupPolicy.name)
        val encodedSelection = PaseoSelectionPersistence.encode(config.selection)
        PaseoSelectionPersistence.keys().forEach { key ->
            val value = encodedSelection[key]
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        editor.apply()
    }

    private companion object {
        const val PREFS = "paseo_connection"
        const val KEY_ENABLED = "enabled"
        const val KEY_MODE = "mode"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_AUTH = "auth"
        const val KEY_DATA_DIRECTORY = "data_directory"
        const val KEY_PASSWORD = "password"
        const val KEY_STARTUP_POLICY = "startup_policy"
    }
}
