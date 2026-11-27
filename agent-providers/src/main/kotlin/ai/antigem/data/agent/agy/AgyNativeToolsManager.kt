package ai.antigem.data.agent.agy

import android.content.Context
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

data class AgyToolCatalog(
    val runtimeId: String,
    val version: String,
    val nativeTools: List<String>,
    val disabled: Set<String>,
    val modelReference: List<String>
)

/** Native ACP tool filter. Catalog discovery is explicitly user initiated and cached per CLI version. */
class AgyNativeToolsManager(context: Context) {
    private val app = context.applicationContext
    private val preferences = AcpPreferences.get(app)
    private val cache = app.getSharedPreferences("agy_native_tool_catalog", Context.MODE_PRIVATE)

    private fun runtime(): RuntimeEnvironment {
        check(!AuthPreferences.currentRemoteMode) { "Local ACP runtime required" }
        return RuntimeEnvironments.current(app).also { check(it.isInstalled) { "Runtime not installed" } }
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun version(runtime: RuntimeEnvironment, executable: String): String {
        val result = runtime.executeCommand(quote(executable) + " --version", timeoutSeconds = 10, workingDir = runtime.homePath)
        check(result.exitCode == 0) { "AGY version unavailable" }
        return result.output.lineSequence().map { it.trim() }.firstOrNull { VERSION.matches(it) }
            ?: error("Unrecognized AGY version")
    }

    private fun key(runtime: RuntimeEnvironment, version: String) = runtime.id + ":" + version

    private fun snapshot(runtime: RuntimeEnvironment, version: String): AgyToolCatalog =
        AgyToolCatalog(runtime.id, version,
            cache.getStringSet(key(runtime, version), emptySet()).orEmpty().filter(::validName).sorted(),
            preferences.agyDisabledTools(runtime.id),
            if (version == "1.5.18") observedModelDeclarations else emptyList())

    suspend fun inspect(): AgyToolCatalog = withContext(Dispatchers.IO) {
        val runtime = runtime()
        val executable = runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
        snapshot(runtime, version(runtime, executable))
    }

    /** One opt-in model request; never called automatically, on launch or while restoring a session. */
    suspend fun discover(expected: AgyToolCatalog): AgyToolCatalog = withContext(Dispatchers.IO) {
        val runtime = runtime()
        check(runtime.id == expected.runtimeId) { "Runtime changed" }
        val executable = runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
        val version = version(runtime, executable)
        check(version == expected.version) { "AGY version changed" }
        val result = runtime.executeCommand(quote(executable) + " -p 'ping' --output-format stream-json",
            timeoutSeconds = 60, workingDir = runtime.homePath)
        val names = parseCatalog(result.output) ?: error("No valid init.tools event")
        check(RuntimeEnvironments.current(app).id == expected.runtimeId) { "Runtime changed" }
        cache.edit().putStringSet(key(runtime, version), names.toSet()).apply()
        snapshot(runtime, version)
    }

    suspend fun save(expected: AgyToolCatalog, disabled: Set<String>): AgyToolCatalog = withContext(Dispatchers.IO) {
        val runtime = runtime()
        check(runtime.id == expected.runtimeId) { "Runtime changed" }
        val executable = runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
        val version = version(runtime, executable)
        check(version == expected.version && preferences.agyDisabledTools(runtime.id) == expected.disabled) {
            "CLI or filter changed; refresh first"
        }
        preferences.setAgyDisabledTools(runtime.id, disabled)
        snapshot(runtime, version)
    }

    companion object {
        private val NAME = Regex("[A-Za-z0-9_.:-]{1,128}")
        private val VERSION = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.\\-]+)?")
        fun validName(name: String): Boolean = NAME.matches(name)

        // Version-scoped reference from the supplied Android 1.5.18 FunctionDeclaration observation.
        // Not a dynamically enumerated registry, nor proof that every name is accepted by disabledTools.
        private val observedModelDeclarations = listOf(
            "ask_question", "define_subagent", "edit_file", "invoke_subagent", "manage_subagents",
            "manage_task", "read_file", "run_command", "run_workflow", "schedule", "search_web",
            "send_message", "write_file"
        )

        internal fun parseCatalog(output: String): List<String>? {
            return output.lineSequence().filter { it.length <= 256 * 1024 }.mapNotNull { line ->
                val event = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
                    ?: return@mapNotNull null
                if (event["event"] != JsonPrimitive("init")) return@mapNotNull null
                val tools = (event["init"] as? JsonObject)?.get("tools") as? JsonArray ?: return@mapNotNull null
                val names = tools.map { value ->
                    val name = value as? JsonPrimitive ?: return@mapNotNull null
                    if (!name.isString || !validName(name.content)) return@mapNotNull null
                    name.content
                }
                names.distinct().sorted().takeIf { it.isNotEmpty() && it.size <= 512 }
            }.firstOrNull()
        }

        /** Vendor extension used by pi-antigravity-acp-provider for new/load/resume. */
        fun sessionMetadata(disabled: Collection<String>): JsonObject = buildJsonObject {
            require(disabled.size <= 512 && disabled.all(::validName))
            put("antigravity", buildJsonObject {
                put("disabledTools", JsonArray(disabled.distinct().sorted().map { JsonPrimitive(it) }))
            })
        }
    }
}
