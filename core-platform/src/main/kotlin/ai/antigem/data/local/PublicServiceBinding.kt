package ai.antigem.data.local

import android.content.Context
import org.json.JSONObject

/**
 * Pins one authenticated host generation and, for guest-owned services, one
 * runtime identity. It owns no process and never redirects to legacy Go.
 * Check before and after the operation; a stale result is not current state.
 */
internal class PublicServiceBinding private constructor(
    private val context: Context,
    val session: RustLocalBridge.Session,
    private val runtime: RuntimeEnvironmentIdentity?
) {
    fun requireCurrent() {
        check(LocalServerManager.isCurrentRustHost(session)) { "Public service host changed or is unavailable; refresh" }
        check(runtime == null || RuntimeEnvironments.current(context).identity == runtime) {
            "Runtime changed; refresh the service before continuing"
        }
    }

    fun call(path: String, body: JSONObject? = null, timeoutSeconds: Long? = null): JSONObject {
        requireCurrent()
        return session.call(path, body, timeoutSeconds).also { requireCurrent() }
    }

    companion object {
        suspend fun acquire(context: Context, capability: String, runtime: RuntimeEnvironmentIdentity? = null): PublicServiceBinding {
            val app = context.applicationContext
            val session = LocalServerManager.ensureRustHost(app)
            check(capability in session.capabilities) { "Rust host lacks capability: " + capability }
            return PublicServiceBinding(app, session, runtime).also { it.requireCurrent() }
        }
    }
}
