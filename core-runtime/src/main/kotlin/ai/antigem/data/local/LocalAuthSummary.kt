package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONObject

/**
 * Unified, fast (<5ms) read-only login summary for all 4 local CLIs (AGY, Claude, Codex, OpenCode),
 * backed by Rust local-bridge GET /api/auth/summary on the shared host HOME.
 */
object LocalAuthSummary {
    data class CliState(
        val loggedIn: Boolean = false,
        val account: String? = null,
        val authMethod: String? = null,
        val providers: List<String> = emptyList(),
        val sourcePresent: Boolean = false,
    )

    data class Snapshot(
        val agy: CliState = CliState(),
        val claude: CliState = CliState(),
        val codex: CliState = CliState(),
        val opencode: CliState = CliState(),
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _snapshot = MutableStateFlow<Snapshot?>(null)
    val snapshot: StateFlow<Snapshot?> = _snapshot.asStateFlow()

    fun refreshAsync(context: Context) {
        val app = context.applicationContext
        scope.launch { refresh(app) }
    }

    suspend fun refresh(context: Context): Snapshot? = runCatching {
        val session = LocalServerManager.ensureRustHost(context)
        val req = Request.Builder()
            .url("${session.baseUrl}/api/auth/summary")
            .header(session.authHeaderName, "1")
            .get()
            .build()
        val body = RustLocalBridge.healthClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            resp.body?.string().orEmpty()
        }
        val json = JSONObject(body)
        if (!json.optBoolean("success", false)) return@runCatching null
        val parsed = Snapshot(
            agy = parseCli(json.optJSONObject("agy")),
            claude = parseCli(json.optJSONObject("claude")),
            codex = parseCli(json.optJSONObject("codex")),
            opencode = parseCli(json.optJSONObject("opencode")),
        )
        _snapshot.value = parsed
        parsed
    }.getOrNull()

    private fun parseCli(obj: JSONObject?): CliState {
        if (obj == null) return CliState()
        val arr = obj.optJSONArray("providers")
        val providers = buildList {
            if (arr != null) for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        return CliState(
            loggedIn = obj.optBoolean("loggedIn", false),
            account = obj.optString("account").takeIf { it.isNotBlank() },
            authMethod = obj.optString("authMethod").takeIf { it.isNotBlank() },
            providers = providers,
            sourcePresent = obj.optBoolean("sourcePresent", false),
        )
    }
}
