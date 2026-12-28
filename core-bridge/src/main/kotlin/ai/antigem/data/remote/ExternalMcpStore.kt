package ai.antigem.data.remote

import ai.antigem.data.local.KeystoreSecretPrefs

import android.content.Context

/** Persistent configuration backing [ExternalMcpGateway]. */
interface ExternalMcpStore {
    var enabled: Boolean
    var port: Int
    var token: String
    var allowReadSessions: Boolean
    var allowDriveAgent: Boolean
    var allowedChecks: Set<ExternalMcpGateway.Check>
}

/** Pure JVM in-memory store used by unit tests and before Android context configuration. */
class InMemoryExternalMcpStore(
    override var enabled: Boolean = false,
    override var port: Int = ExternalMcpGateway.DEFAULT_PORT,
    override var token: String = "",
    override var allowReadSessions: Boolean = true,
    override var allowDriveAgent: Boolean = false,
    override var allowedChecks: Set<ExternalMcpGateway.Check> = emptySet()
) : ExternalMcpStore

/** SharedPreferences-backed store for stable port, Bearer token, and opt-in switches across launches. */
class AndroidExternalMcpStore(context: Context) : ExternalMcpStore {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_ENABLED, value).apply() }

    override var port: Int
        get() = prefs.getInt(KEY_PORT, ExternalMcpGateway.DEFAULT_PORT)
            .takeIf { it in 1024..65535 } ?: ExternalMcpGateway.DEFAULT_PORT
        set(value) {
            val safe = value.takeIf { it in 1024..65535 } ?: ExternalMcpGateway.DEFAULT_PORT
            prefs.edit().putInt(KEY_PORT, safe).apply()
        }

    override var token: String
        get() = KeystoreSecretPrefs.getOrMigratePlaintext(
            context = appContext,
            namespace = PREFS_NAME,
            key = KEY_TOKEN,
            legacyPrefs = prefs,
            legacyKey = KEY_TOKEN,
        )
        set(value) {
            KeystoreSecretPrefs.set(appContext, PREFS_NAME, KEY_TOKEN, value)
            if (prefs.contains(KEY_TOKEN)) prefs.edit().remove(KEY_TOKEN).apply()
        }

    override var allowReadSessions: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_READ_SESSIONS, true)
        set(value) { prefs.edit().putBoolean(KEY_ALLOW_READ_SESSIONS, value).apply() }

    override var allowDriveAgent: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_DRIVE_AGENT, false)
        set(value) { prefs.edit().putBoolean(KEY_ALLOW_DRIVE_AGENT, value).apply() }

    override var allowedChecks: Set<ExternalMcpGateway.Check>
        get() {
            val raw = prefs.getStringSet(KEY_ALLOWED_CHECKS, emptySet()).orEmpty()
            return ExternalMcpGateway.Check.entries.filterTo(LinkedHashSet()) { it.name in raw }
        }
        set(value) {
            prefs.edit().putStringSet(KEY_ALLOWED_CHECKS, value.mapTo(LinkedHashSet()) { it.name }).apply()
        }

    private companion object {
        private const val PREFS_NAME = "external_mcp_gateway"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "bearer_token"
        private const val KEY_ALLOW_READ_SESSIONS = "allow_read_sessions"
        private const val KEY_ALLOW_DRIVE_AGENT = "allow_drive_agent"
        private const val KEY_ALLOWED_CHECKS = "allowed_checks"
    }
}
