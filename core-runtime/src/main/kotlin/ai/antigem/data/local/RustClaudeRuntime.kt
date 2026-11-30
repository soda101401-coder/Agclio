package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * First Android Claude read-path cutover. Only the selected local Termux
 * Rust stdio backend is eligible. The existing Go session/account mutation
 * owner is deliberately unchanged. Independent Linux needs its execution
 * lease/cleanup attestation before we may launch CLI children in the host.
 */
object RustClaudeRuntime {
    @Volatile private var app: Context? = null
    private val gate = Mutex()

    internal fun initialize(context: Context) { app = context.applicationContext }

    private fun selected(context: Context): RuntimeEnvironment.Termux? {
        if (AuthPreferences.isRemoteEndpoint() || !RustLocalBridge.packaged(context) ||
            !TermuxStdioBackends.rustSelected(context)) return null
        if (AgentPreferences.hasChosenSync(context) &&
            AgentKind.CLAUDE !in AgentPreferences.enabledSync(context)) return null
        val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.Termux ?: return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }

    /**
     * Null means the legacy route is still the selected owner. Once a Rust
     * read has been selected, transport errors are propagated, never silently
     * retried on Go. All calls use the authenticated current host.
     */
    suspend fun read(operation: String, cwd: String? = null): String? = withContext(Dispatchers.IO) {
        require(operation in setOf("status", "info", "usage", "mcp", "settings"))
        val context = app ?: return@withContext null
        if (selected(context) == null) return@withContext null
        gate.withLock {
            val runtime = selected(context) ?: return@withLock null
            val home = File(runtime.homePath).canonicalFile
            val host = LocalServerManager.ensureRustHost(context)
            check("claude-stream-preview" in host.capabilities) { "Rust Claude management is unavailable in this host." }
            fun stillSelected() {
                check(selected(context)?.identity == runtime.identity &&
                    LocalServerManager.isCurrentRustHost(host)) { "Claude runtime or host changed; refresh." }
            }
            stillSelected()
            val config = File(home, ".claude")
            fun settings(): JSONObject {
                if (!config.exists()) return JSONObject().put("success", true)
                    .put("settings", JSONObject()).put("path", File(config, "settings.json").absolutePath)
                check(config.isDirectory && config.canonicalFile == config.absoluteFile) {
                    "Claude configuration directory mapping is not direct."
                }
                return host.call("/api/local/claude/control/settings/read",
                    JSONObject().put("config_dir", config.absolutePath))
            }
            if (operation == "settings") {
                val result = settings()
                stillSelected()
                return@withLock result.toString()
            }
            val directory = if (cwd.isNullOrBlank()) home else {
                val path = File(cwd)
                require(path.isAbsolute && path.isDirectory && path.canExecute()) {
                    "Claude project directory is unavailable."
                }
                path.canonicalFile
            }
            val configured = runtime.bridgeRuntime()?.executables?.claude.orEmpty()
                .ifBlank { RuntimeBridgeHooks.DEFAULT_CLAUDE_BIN }
            val environment = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
            val executable = try {
                TermuxProcessEnvironment.resolveStdioExecutable(context, configured, directory, environment)
            } catch (e: java.io.IOException) {
                if (operation != "status") throw e
                stillSelected()
                return@withLock JSONObject().put("success", true).put("installed", false)
                    .put("error", "Claude executable not found in the selected runtime.").toString()
            }
            check(!TermuxProcessEnvironment.isGlibcExecutable(executable)) {
                "This Claude executable requires a glibc runtime."
            }
            val plan = JSONObject().put("argv_prefix", JSONArray(listOf(executable.absolutePath)))
                .put("cwd", directory.absolutePath).put("env", JSONObject(environment))
            val result = if (operation == "status") {
                host.call("/api/local/claude/control/status", plan, 50)
                    .put("bin_path", executable.absolutePath)
            } else {
                host.call("/api/local/claude/control/query/$operation", plan, 110).apply {
                    if (operation == "info") {
                        val mode = settings().optJSONObject("settings")
                            ?.optJSONObject("permissions")?.optString("defaultMode")
                            ?.takeIf { it.isNotBlank() && it != "bypassPermissions" } ?: "auto"
                        put("default_mode", mode)
                    }
                }
            }
            stillSelected()
            result.toString()
        }
    }
}
