package ai.antigem.data.agent.codex

import android.content.Context
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class CodexCloudResult(val output: String = "", @SerialName("exit_code") val exitCode: Int = 0, val digest: String? = null)

@Serializable
data class CodexCloudTask(
    val id: String,
    val title: String? = null,
    val status: String? = null,
    val url: String? = null,
    @SerialName("environment_id") val environmentId: String? = null,
    @SerialName("environment_label") val environmentLabel: String? = null,
    @SerialName("attempt_total") val attemptTotal: Int? = null,
    val summary: JsonObject? = null
)

@Serializable
data class CodexCloudPage(val tasks: List<CodexCloudTask>, val cursor: String? = null)

/** Same opt-in structure as AgyCloud, but Cloud's native task IDs are not app-server thread IDs. */
class CodexCloud(context: Context, private val client: CodexBridgeClient) {
    private val prefs = context.applicationContext.getSharedPreferences("codex_cloud", Context.MODE_PRIVATE)
    private val endpoint = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", context.applicationContext.getSharedPreferences("codex_native_cloud", Context.MODE_PRIVATE).getBoolean("enabled", false)))
    val enabled = _enabled.asStateFlow()
    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean("enabled", value).apply()
        _enabled.value = value
    }

    private suspend fun call(operation: String, fields: JsonObjectBuilder.() -> Unit = {}): CodexCloudResult {
        check(_enabled.value) { "Codex Cloud disabled" }
        check(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == endpoint) { "Codex host changed; reopen Cloud settings" }
        val result = client.cloud(buildJsonObject { put("operation", operation); fields() })
        check(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == endpoint) { "Codex host changed; reopen Cloud settings" }
        return result
    }

    private fun CodexCloudResult.checked(): CodexCloudResult {
        check(exitCode == 0) { output.take(2000).ifBlank { "Codex Cloud command failed" } }
        return this
    }

    suspend fun tasks(cursor: String? = null): CodexCloudPage =
        parsePage(call("list") { cursor?.let { put("cursor", it) } }.checked().output)

    suspend fun submit(environment: String, branch: String, prompt: String, workspace: String): CodexCloudResult =
        call("submit") {
            put("environment", environment.trim()); put("branch", branch.trim())
            put("prompt", prompt); put("workspace", workspace)
        }.checked()

    // Native status uses exit 1 for a not-ready task; preserve the actual output and exit code.
    suspend fun status(task: CodexCloudTask) = call("status") { put("task_id", task.id) }

    suspend fun diff(task: CodexCloudTask, attempt: Int) =
        call("diff") { put("task_id", task.id); put("attempt", attempt) }.checked()

    suspend fun apply(task: CodexCloudTask, attempt: Int, workspace: String, digest: String) =
        call("apply") {
            put("task_id", task.id); put("attempt", attempt)
            put("workspace", workspace); put("digest", digest)
        }.checked()

    companion object {
        const val WEB_URL = "https://chatgpt.com/codex"
        internal fun parsePage(raw: String): CodexCloudPage =
            CodexJson.decodeFromString(CodexCloudPage.serializer(), raw)
    }
}
