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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap

/**
 * Selected Termux Rust stdio runtime owns explicitly handed-off sessions.
 * Legacy account mutations and unclaimed conversations retain their owner.
 * Independent Linux requires execution lease/cleanup attestation.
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

    internal fun acceptsNewChats(context: Context): Boolean = selected(context) != null

    private fun marker(context: Context, id: String): File? {
        if (!id.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) return null
        if (AuthPreferences.isRemoteEndpoint() || RuntimeEnvironments.current(context) !is RuntimeEnvironment.Termux) return null
        return File(LocalEnvironmentManager.getHomeDir(context), ".claude/agclio-rust-owned-v1/${id.lowercase()}")
    }

    /** A durable claimed chat cannot fall back to Go after process death. */
    fun ownsChat(id: String): Boolean {
        val context = app ?: return false
        val path = marker(context, id) ?: return false
        return id in claimedChats || ownerPrefs(context).contains(id) || path.exists()
    }

    private fun ownerPrefs(context: Context) =
        context.getSharedPreferences("claude_rust_session_owners_v1", Context.MODE_PRIVATE)

    private fun retiredHosts(context: Context) =
        context.getSharedPreferences("claude_rust_clean_hosts_v1", Context.MODE_PRIVATE)

    // Called before the shared Host is closed. No gate acquisition here: the
    // caller holds the Host lock, and native quiesce itself seals new binds.
    internal fun confirmHostRetirement(host: RustLocalBridge.Session) {
        val context = app ?: return
        if ("claude-stream-preview" !in host.capabilities || !host.isAlive) return
        val receipt = host.call("/api/local/claude/quiesce", JSONObject(), 20)
        check(receipt.optBoolean("sealed") && receipt.optBoolean("reaped"))
        check(retiredHosts(context).edit().putBoolean(host.generation, true).commit())
    }

    /**
     * Explicit send boundary. Stopped legacy chats may transfer; live Go
     * chats remain on their owner. Reconnect never invokes this operation.
     * Returns true only when a new native generation was bound.
     */
    suspend fun prepareSend(id: String, options: JSONObject, existing: Boolean): Boolean {
        val context = app ?: return false
        if (!ownsChat(id) && !acceptsNewChats(context)) return false
        return withContext(Dispatchers.IO) {
            gate.withLock {
                check(selected(context) != null) { "Claude Rust 运行环境已变化。" }
                val host = LocalServerManager.ensureRustHost(context)
                check("claude-stream-preview" in host.capabilities && LocalServerManager.isCurrentRustHost(host))
                val prefs = ownerPrefs(context)
                if (ownsChat(id)) {
                    check(selected(context) != null) { "Rust Claude 会话需要原运行环境。" }
                    val previous = prefs.getString(id, null)
                    if (previous != host.generation) {
                        check(previous != null && retiredHosts(context).getBoolean(previous, false) &&
                            marker(context, id)?.isDirectory == true) {
                            "Claude 原 Host 清理未确认；未重新发送消息。"
                        }
                        bindings.remove(id)
                        check(prefs.edit().putString(id, host.generation).commit())
                    }
                    val state = host.call("/api/local/claude/$id/binding")
                    if (state.optBoolean("exists")) {
                        if (state.optBoolean("live") && !state.optBoolean("reaped")) {
                            val runtime = checkNotNull(selected(context))
                            bindings[id] = RustClaudeSessionBinding(context, host, id, state.getLong("generation"),
                                runtime.identity, state.getLong("bufferStartSeq"))
                            return@withLock false
                        }
                        check(state.optBoolean("reaped")) { "Claude 旧进程清理尚未确认。" }
                    } else {
                        // A reaped generation may have been evicted by Rust.
                        bindings.remove(id)
                    }
                } else {
                    val legacy = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
                    val uri = java.net.URI(legacy)
                    check(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost", "::1"))
                    check(LocalServerManager.status.value is LocalServerStatus.Running)
                    val token = AuthPreferences.currentFramedHeader
                    val http = RuntimeBridgeHooks.fastHttpClient().newBuilder().proxy(java.net.Proxy.NO_PROXY)
                        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
                    val probe = Request.Builder().url("$legacy/api/claude/session-owner").header(token, "true").build()
                    val supported = http.newCall(probe).execute().use { resp ->
                        if (resp.code == 404) false else {
                            check(resp.isSuccessful)
                            JSONObject(resp.body?.string().orEmpty()).optBoolean("handoff_v1")
                        }
                    }
                    // Older Go binaries retain their existing owner. Never fall
                    // back after an actual handoff request (including timeout).
                    if (!supported) return@withLock false
                    check(prefs.edit().putString(id, host.generation).commit())
                    claimedChats.add(id)
                    val request = Request.Builder().url("$legacy/api/claude/sessions/$id/handoff")
                        .header(token, "true").post("{}".toRequestBody("application/json".toMediaType())).build()
                    val owner = http.newCall(request).execute().use { resp ->
                        check(resp.isSuccessful) { "Claude Go 所有权交接失败；未发送消息。" }
                        JSONObject(resp.body?.string().orEmpty()).optString("owner")
                    }
                    if (owner == "go" && marker(context, id)?.exists() == false) {
                        check(prefs.edit().remove(id).commit())
                        claimedChats.remove(id)
                        return@withLock false
                    }
                    check(owner == "rust") { "Claude 所有权交接未确认。" }
                    check(marker(context, id)?.isDirectory == true) { "Rust 所有权标记未确认。" }
                }
                check(marker(context, id)?.isDirectory == true) { "Rust 所有权标记未确认。" }
                check(LocalServerManager.isCurrentRustHost(host) && selected(context) != null)
                bindClaimedLocked(context, host, id, options)
                true
            }
        }
    }

    fun chatBinding(id: String): RustClaudeSessionBinding? {
        if (!ownsChat(id)) return null
        return checkNotNull(bindings[id]) { "Rust Claude binding not confirmed; explicit recovery required." }
            .also { check(it.isCurrent()) { "Rust Claude binding changed; explicit recovery required." } }
    }

    private fun bindClaimedLocked(context: Context, host: RustLocalBridge.Session, id: String, options: JSONObject): RustClaudeSessionBinding {
        val runtime = checkNotNull(selected(context))
        check(marker(context, id)?.isDirectory == true)
        check(LocalServerManager.isCurrentRustHost(host))
        val home = File(runtime.homePath).canonicalFile
        val cwd = options.optString("cwd").takeIf { it.isNotBlank() }?.let { File(it) } ?: File(runtime.projectsPath)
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
        val attachmentDir = directDir(File(home, ".antigem/claude-attachments/$id"))
        plan.put("attachments", JSONObject().put("host_dir", attachmentDir.absolutePath).put("guest_dir", attachmentDir.absolutePath))
        for (key in listOf("model", "permission_mode", "effort", "thinking")) {
            options.optString(key).takeIf { it.isNotBlank() && !(key in setOf("model", "effort") && it == "default") }
                ?.let { plan.put(key, it) }
        }
        if (!plan.has("permission_mode")) {
            val stored = host.call("/api/local/claude/control/settings/read", JSONObject().put("config_dir", config.absolutePath))
                .optJSONObject("settings")?.optJSONObject("permissions")?.optString("defaultMode")
            plan.put("permission_mode", stored?.takeIf { it in setOf("default", "acceptEdits", "plan", "auto", "dontAsk") } ?: "default")
        }
        val state = host.call("/api/local/claude/$id/bind", plan, 25)
        val generation = state.getLong("generation")
        check(generation > 0 && LocalServerManager.isCurrentRustHost(host))
        return RustClaudeSessionBinding(context, host, id, generation, runtime.identity, state.getLong("bufferStartSeq"))
            .also { bindings[id] = it }
    }

    internal suspend fun applyRuntimeSelection(apply: suspend () -> Unit) = withContext(Dispatchers.IO) {
        gate.withLock {
            val context = app
            // Stop the actual host inventory, not only UI-attached bindings.
            // A missing/retired host cannot prove cleanup of an old generation.
            if (context != null && LocalServerManager.rustHostConnection().generation != null) {
                val host = LocalServerManager.ensureRustHost(context)
                if ("claude-stream-preview" in host.capabilities) {
                    val entries = host.call("/api/local/claude/inventory").getJSONArray("sessions")
                    for (index in 0 until entries.length()) {
                        val row = entries.getJSONObject(index)
                        if (!row.optBoolean("reaped")) {
                            host.call("/api/local/claude/${row.getString("id")}/stop",
                                JSONObject().put("generation", row.getLong("generation")))
                        }
                    }
                }
            }
            bindings.clear()
            apply()
        }
    }

    suspend fun recoverBinding(id: String): RustClaudeSessionBinding? = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext null
        if (!ownsChat(id)) return@withContext null
        gate.withLock {
            val runtime = selected(context) ?: return@withLock null
            val host = LocalServerManager.ensureRustHost(context)
            if (ownerPrefs(context).getString(id, null) != host.generation) return@withLock null
            val state = host.call("/api/local/claude/$id/binding")
            if (!state.optBoolean("exists")) return@withLock null
            RustClaudeSessionBinding(context, host, id, state.getLong("generation"), runtime.identity,
                state.getLong("bufferStartSeq")).also { bindings[id] = it }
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
