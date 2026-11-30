package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Private, per-process observation storage shared by Statusline and Hooks.
 * This is not an authorization or IPC boundary against code running as the app UID.
 */
class AgyNativeFeedbackLease private constructor(
    private val app: Context,
    val runtimeId: String,
    val receiver: String,
    val directory: File,
) {
    private val closed = AtomicBoolean(false)
    fun environment(): Map<String, String> = if (!closed.get() && hooksEnabled(app, runtimeId))
        mapOf("AGCLIO_FEEDBACK_RECEIVER" to receiver, "AGCLIO_FEEDBACK_DIR" to directory.absolutePath)
        else emptyMap()

    data class HookEvent(val sequence: Long, val observedAtMs: Long, val event: String, val fields: JSONObject) {
        val nativeSessionId: String get() = fields.optString("conversationId")
        val fullyIdle: Boolean? get() = fields.opt("fullyIdle") as? Boolean
        val terminationReason: String? get() = fields.opt("terminationReason") as? String
        val error: String? get() = when (val value = fields.opt("error")) {
            is JSONObject, is org.json.JSONArray -> "原生错误 · " + value.toString()
            // Older in-memory snapshots may still contain unsanitized text.
            is String -> if (value.isNotBlank()) "原生错误（旧快照）" else null
            else -> null
        }
        val stepIdx: Long? get() = (fields.opt("stepIdx") as? Number)?.toLong()
        val toolId: String? get() = fields.optJSONObject("toolCall")?.optString("id")?.takeIf { it.isNotBlank() }
        val toolName: String? get() = fields.optJSONObject("toolCall")?.optString("name")?.takeIf { it.isNotBlank() }
        val taskAction: String? get() = fields.optJSONObject("taskOperation")?.optString("action")
            ?.takeIf { it in setOf("list", "status", "kill", "send_input") }
        val taskId: String? get() = fields.optJSONObject("taskOperation")?.optString("taskId")
            ?.takeIf { it.startsWith("$nativeSessionId/task-") &&
                it.substringAfterLast("/task-").let { n -> n.isNotEmpty() && n.length <= 19 && n.all { c -> c in '0'..'9' } } }
        val mcpServer: String? get() = fields.optJSONObject("mcpIdentity")?.optString("server")?.takeIf { it.isNotBlank() }
        val mcpTool: String? get() = fields.optJSONObject("mcpIdentity")?.optString("tool")?.takeIf { it.isNotBlank() }
    }

    suspend fun readStatus(): JSONObject? = readEnvelope("statusline.json")
    suspend fun readHooks(): List<HookEvent> {
        if (!hooksEnabled(app, runtimeId)) return emptyList()
        val events = readEnvelope("hooks.json")?.optJSONArray("payload") ?: return emptyList()
        return (0 until events.length()).mapNotNull { index ->
            val entry = events.optJSONObject(index) ?: return@mapNotNull null
            val payload = entry.optJSONObject("payload") ?: return@mapNotNull null
            val fields = payload.optJSONObject("fields") ?: return@mapNotNull null
            val event = payload.optString("event")
            val seq = entry.optLong("sequence", -1)
            val observed = entry.optLong("observed_at_ms", -1)
            if (seq <= 0 || observed <= 0 || event !in EVENTS || fields.optString("conversationId").isBlank()) null
            else HookEvent(seq, observed, event, fields)
        }.distinctBy { it.sequence }.sortedBy { it.sequence }
    }

    private suspend fun readEnvelope(name: String): JSONObject? = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext null
        try {
            val path = File(directory, name).toPath()
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@withContext null
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX + 1) }
            if (bytes.size > MAX || closed.get()) null else JSONObject(bytes.decodeToString())
        } catch (_: Exception) { null }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        directory.listFiles()?.forEach { child ->
            if (child.name in setOf("statusline.json", "status.lock", "hooks.json", "hooks.lock") ||
                child.name.startsWith(".feedback-")) child.delete()
        }
        directory.delete()
    }

    companion object {
        const val PLUGIN_NAME = "agclio-native-feedback"
        private const val MAX = 300 * 1024
        private val EVENTS = listOf("SessionStart", "PreInvocation", "PostInvocation", "PostToolUse", "Stop")
        private fun preferences(context: Context) = context.getSharedPreferences("agy_native_feedback", Context.MODE_PRIVATE)
        fun hooksEnabled(context: Context, runtimeId: String): Boolean =
            preferences(context).getBoolean("hooks:$runtimeId", false)
        /** Written only after explicit, successful official plugin management. */
        fun setHooksEnabled(context: Context, runtimeId: String, enabled: Boolean) {
            preferences(context).edit().putBoolean("hooks:$runtimeId", enabled).apply()
        }

        fun open(context: Context, runtime: RuntimeEnvironment, requireHooks: Boolean = false): AgyNativeFeedbackLease? {
            val app = context.applicationContext
            if (AuthPreferences.currentRemoteMode || runtime.identity.type != RuntimeEnvironmentType.TERMUX ||
                !RuntimeEnvironments.requireRustStdio(runtime).supportsStdio ||
                (requireHooks && !hooksEnabled(app, runtime.id))) return null
            val binary = RustProcessRuntime.executable(app)?.takeIf(File::canExecute) ?: return null
            return runCatching {
                val directory = File(app.cacheDir, "agy-feedback-" + UUID.randomUUID())
                Os.mkdir(directory.absolutePath, 448)
                AgyNativeFeedbackLease(app, runtime.id, binary.absolutePath, directory)
            }.getOrNull()
        }

        /** A hooks-only plugin. With no private launch environment it is a no-op.
         * Even a missing receiver or failed capture returns the neutral contract.
         */
        fun pluginFiles(): Map<String, String> {
            val manifest = JSONObject().put("name", PLUGIN_NAME).put("version", "1.0.0")
                .put("author", "Agclio").put("description", "Read-only local native execution feedback")
            val config = JSONObject()
            for (event in EVENTS) {
                val neutral = if (event == "Stop") "{\"decision\":\"\"}" else "{}"
                val receiver = "\$AGCLIO_FEEDBACK_RECEIVER"
                val directory = "\$AGCLIO_FEEDBACK_DIR"
                val command = "if [ -n \"$receiver\" ] && [ -n \"$directory\" ] && [ -x \"$receiver\" ]; then " +
                    "\"$receiver\" native-feedback-v1 hook \"$directory\" $event || printf '%s\\n' '$neutral'; " +
                    "else printf '%s\\n' '$neutral'; fi"
                val handler = JSONObject().put("type", "command").put("command", command).put("timeout", 2)
                val handlers = org.json.JSONArray().put(handler)
                config.put(event, if (event == "PostToolUse")
                    org.json.JSONArray().put(JSONObject().put("matcher", ".*").put("hooks", handlers))
                    else handlers)
            }
            return mapOf("plugin.json" to manifest.toString(), "hooks.json" to
                JSONObject().put(PLUGIN_NAME, config).toString())
        }
    }
}
