package ai.antigem.data.agent.codex

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** A saved Codex Cloud environment ID and display label. */
data class CodexCloudEnv(
    val id: String,
    val label: String,
)

/**
 * Pure-Kotlin Codex Cloud runner backed directly by the locally installed `codex` CLI
 * (`codex exec --cloud [--env <id>] --json` and `codex exec resume <thread_id> --cloud --json`).
 */
object CodexCloudWorkspace {
    private const val PREFS_NAME = "codex_cloud_workspace"
    private const val KEY_ENVS = "saved_envs_json"

    private val _savedEnvs = MutableStateFlow<List<CodexCloudEnv>>(emptyList())
    val savedEnvs: StateFlow<List<CodexCloudEnv>> = _savedEnvs.asStateFlow()

    private val syncScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private val v2Client by lazy { ai.antigem.data.session.AgclioV2ServicesClient.forSharedBridge() }

    private fun canSyncWithRust(): Boolean =
        ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
            ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Running

    /** Syncs saved Codex Cloud workspaces with Rust `/api/v2/codex/cloud/workspaces`. */
    suspend fun syncFromRust(context: Context) {
        if (!canSyncWithRust()) return
        val remote = v2Client.codexCloudWorkspaces().getOrNull() ?: return
        if (remote.isNotEmpty()) {
            val mapped = remote.map { CodexCloudEnv(id = it.id, label = it.label.ifBlank { it.id }) }
            persist(context, mapped)
        } else {
            val local = _savedEnvs.value.ifEmpty { load(context) }
            if (local.isNotEmpty()) {
                v2Client.mutateCodexCloudWorkspaces(
                    ai.antigem.data.session.CodexCloudWorkspaceMutationV2Request(
                        action = "replace",
                        workspaces = local.map { ai.antigem.data.session.CodexCloudWorkspaceV2(id = it.id, label = it.label) },
                    )
                )
            }
        }
    }

    fun load(context: Context): List<CodexCloudEnv> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENVS, null)
            .orEmpty()
        val parsed = runCatching {
            if (raw.isBlank()) emptyList() else {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("id").trim()
                    if (id.isBlank()) return@mapNotNull null
                    val label = o.optString("label").trim().ifBlank { id }
                    CodexCloudEnv(id, label)
                }
            }
        }.getOrDefault(emptyList())
        _savedEnvs.value = parsed
        return parsed
    }

    fun addEnv(context: Context, id: String, label: String): Boolean {
        val cleanId = id.trim()
        if (cleanId.isBlank() || cleanId.startsWith("-") || cleanId.any { it.isWhitespace() }) return false
        val cleanLabel = label.trim().ifBlank { cleanId }
        val current = load(context).filterNot { it.id == cleanId } + CodexCloudEnv(cleanId, cleanLabel)
        persist(context, current)
        if (canSyncWithRust()) {
            syncScope.launch {
                v2Client.mutateCodexCloudWorkspaces(
                    ai.antigem.data.session.CodexCloudWorkspaceMutationV2Request(
                        action = "upsert",
                        id = cleanId,
                        label = cleanLabel,
                    )
                )
            }
        }
        return true
    }

    fun removeEnv(context: Context, id: String) {
        val current = load(context).filterNot { it.id == id }
        persist(context, current)
        if (canSyncWithRust()) {
            syncScope.launch {
                v2Client.mutateCodexCloudWorkspaces(
                    ai.antigem.data.session.CodexCloudWorkspaceMutationV2Request(
                        action = "delete",
                        id = id,
                    )
                )
            }
        }
    }

    private fun persist(context: Context, list: List<CodexCloudEnv>) {
        val arr = JSONArray()
        list.forEach { env ->
            arr.put(JSONObject().put("id", env.id).put("label", env.label))
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENVS, arr.toString())
            .apply()
        _savedEnvs.value = list
    }

    fun labelFor(context: Context, envId: String?): String {
        val id = envId?.trim().orEmpty()
        if (id.isBlank()) return "Codex 云端"
        val found = (_savedEnvs.value.ifEmpty { load(context) }).firstOrNull { it.id == id }
        return found?.label ?: "Codex 云端 · ${id.take(16)}"
    }
}
