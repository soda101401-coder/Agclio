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
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * First Android Claude read-path cutover. Only the selected local Termux
 * Rust stdio backend is eligible. The existing Go session/account mutation
 * owner is deliberately unchanged. Independent Linux needs its execution
 * lease/cleanup attestation before we may launch CLI children in the host.
 */
object RustClaudeRuntime {
    @Volatile private var app: Context? = null
    private val gate = Mutex()
    private val claimedChats = ConcurrentHashMap.newKeySet<String>()
    private val bindings = ConcurrentHashMap<String, RustClaudeSessionBinding>()

    internal fun initialize(context: Context) { app = context.applicationContext }

    private fun selected(context: Context): RuntimeEnvironment.Termux? {
        if (AuthPreferences.isRemoteEndpoint() || !RustLocalBridge.packaged(context) ||
            !TermuxStdioBackends.rustSelected(context)) return null
        if (AgentPreferences.hasChosenSync(context) &&
            AgentKind.CLAUDE !in AgentPreferences.enabledSync(context)) return null
        val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.Termux ?: return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }

    /** A claimed chat may not silently fall through to Go, even if bind failed. */
    fun ownsChat(id: String): Boolean = id in claimedChats

    fun chatBinding(id: String): RustClaudeSessionBinding? {
        if (!ownsChat(id)) return null
        return checkNotNull(bindings[id]) { "Rust Claude binding not confirmed; explicit recovery required." }
            .also { check(it.isCurrent()) { "Rust Claude binding changed; explicit recovery required." } }
    }

    /**
     * Called only by a future managed owner handoff, not by routine WebSocket
     * reconnect or UI selection. The caller must have stopped all TUI owners.
     * The authenticated legacy disabled response is a necessary additional
     * condition, not proof that an arbitrary external TUI has exited.
     */
    internal suspend fun bindChatAfterHandoff(id: String, options: JSONObject): RustClaudeSessionBinding =
        withContext(Dispatchers.IO) {
            require(id.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")))
            val context = checkNotNull(app)
            gate.withLock {
                val runtime = checkNotNull(selected(context)) { "Selected Termux Rust runtime unavailable." }
                val legacyUrl = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                val uri = java.net.URI(legacyUrl)
                check(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost", "::1"))
                check(LocalServerManager.status.value is LocalServerStatus.Running) { "Legacy owner handoff not verified." }
                val token = AuthPreferences.currentFramedHeader
                val probe = Request.Builder().url(legacyUrl + "/api/claude/status").header(token, "true").build()
                val disabled = RuntimeBridgeHooks.fastHttpClient().newBuilder().proxy(java.net.Proxy.NO_PROXY)
                    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
                    .newCall(probe).execute().use { response ->
                        response.code == 503 && JSONObject(response.body?.string().orEmpty()).optBoolean("disabled")
                    }
                check(disabled) { "Go Claude manager still owns session execution." }
                val home = File(runtime.homePath).canonicalFile
                val cwd = options.optString("cwd").takeIf { it.isNotBlank() }?.let { File(it) } ?: home
                require(cwd.isAbsolute && cwd.isDirectory && cwd.canExecute())
                val directory = cwd.canonicalFile
                val config = File(home, ".claude")
                fun directDir(file: File): File {
                    check(file.isDirectory || file.mkdirs()) { "Claude native directory unavailable." }
                    check(file.canonicalFile == file.absoluteFile) { "Claude directory must not be a symlink." }
                    return file
                }
                directDir(config)
                val projects = directDir(File(config, "projects"))
                val project = directory.absolutePath.replace(Regex("[^A-Za-z0-9]"), "-")
                check(project.length <= 200) { "Long Claude project path requires native directory discovery." }
                val transcriptDir = directDir(File(projects, project))
                val nativeFile = File(transcriptDir, "$id.jsonl")
                val matches = projects.listFiles()?.filter { it.isDirectory && File(it, "$id.jsonl").exists() }
                    ?: error("Cannot inspect Claude project history.")
                check(matches.all { it == transcriptDir } && matches.size <= 1) { "Claude session belongs to another project." }
                check(!nativeFile.exists() || nativeFile.isFile && nativeFile.canonicalFile == nativeFile.absoluteFile)
                val configured = runtime.bridgeRuntime()?.executables?.claude.orEmpty().ifBlank { RuntimeBridgeHooks.DEFAULT_CLAUDE_BIN }
                val environment = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
                val executable = TermuxProcessEnvironment.resolveStdioExecutable(context, configured, directory, environment)
                check(!TermuxProcessEnvironment.isGlibcExecutable(executable))
                val plan = JSONObject().put("argv_prefix", JSONArray(listOf(executable.absolutePath)))
                    .put("cwd", directory.absolutePath).put("env", JSONObject(environment))
                    .put("resume", nativeFile.isFile).put("transcript_dir", transcriptDir.absolutePath)
                    .put("provider_config", JSONObject().put("host_config", config.absolutePath).put("guest_config", config.absolutePath))
                for (key in listOf("model", "permission_mode", "effort", "thinking", "fork_from", "resume_session_at")) {
                    options.optString(key).takeIf { it.isNotBlank() && !(key in setOf("model", "effort") && it == "default") }
                        ?.let { plan.put(key, it) }
                }
                val host = LocalServerManager.ensureRustHost(context)
                check("claude-stream-preview" in host.capabilities && LocalServerManager.isCurrentRustHost(host))
                check(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == legacyUrl && AuthPreferences.currentFramedHeader == token && selected(context)?.identity == runtime.identity)
                // Claim before the HTTP request; an ambiguous outcome must never
                // cause a second process or a fallback to the old owner.
                check(claimedChats.add(id)) { "Claude chat already claimed; recover the existing generation first." }
                val state = host.call("/api/local/claude/$id/bind", plan, 25)
                val generation = state.getLong("generation")
                check(generation > 0 && LocalServerManager.isCurrentRustHost(host))
                RustClaudeSessionBinding(context, host, id, generation, runtime.identity, state.getLong("bufferStartSeq"))
                    .also { bindings[id] = it }
            }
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
