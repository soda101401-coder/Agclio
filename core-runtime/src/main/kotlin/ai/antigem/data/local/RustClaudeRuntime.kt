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
import java.util.concurrent.ConcurrentHashMap

/**
 * Selected Termux and Linux runtimes own explicitly handed-off sessions.
 * Unclaimed local conversations require confirmed manager retirement before binding.
 */
object RustClaudeRuntime {
    @Volatile private var app: Context? = null
    private val gate = Mutex()
    private val bindings = ConcurrentHashMap<String, RustClaudeSessionBinding>()
    private val revisions = mutableMapOf<String, Pair<String, JSONObject>>()
    private var nativeLogin: Triple<String, String, String>? = null

    internal fun initialize(context: Context) { app = context.applicationContext }

    private fun selected(context: Context, runtimeId: String? = null): RuntimeEnvironment? {
        if (!localEnabled(context)) return null
        val target = if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return null
        val runtime = RuntimeEnvironments.requireRustStdio(target)
        if (runtime !is RuntimeEnvironment.Termux && runtime !is RuntimeEnvironment.IndependentLinux) return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }

    private fun localEnabled(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && RustLocalBridge.packaged(context) &&
            (!AgentPreferences.hasChosenSync(context) || AgentKind.CLAUDE in AgentPreferences.enabledSync(context))

    internal fun ownsBinding(context: Context, binding: RustClaudeSessionBinding): Boolean =
        localEnabled(context) && bindings[binding.id] === binding

    private fun termuxClaudeExecutable(context: Context): String {
        val prefs = AuthPreferences.getInstance(context)
        val configured = prefs.getClaudeBinaryPathSync().trim()
            .ifBlank { prefs.getDefaultClaudeBinaryPath() }
        val home = LocalEnvironmentManager.getHomeDir(context)
        if (configured == prefs.getDefaultClaudeBinaryPath()) {
            // Direct Termux install (~/.local/bin/claude) takes precedence when present.
            val direct = File(home, ".local/bin/claude")
            if (direct.isFile && direct.canExecute()) {
                return SharedTools.termuxManagedPayload(context, direct)?.absolutePath ?: direct.absolutePath
            }
            check(LocalEnvironmentManager.ensureGlibcEnvironment(context)) {
                "Claude 需要可用的 Termux glibc 运行环境。"
            }
            LocalEnvironmentManager.ensureClaudeWrapper(context)
            val wrapper = LocalEnvironmentManager.getClaudeWrapperFile(context)
            if (!wrapper.isFile || !wrapper.canExecute())
                throw java.io.IOException("当前环境未安装 Claude Code CLI，请在「设置 → 公共组件」中从软件仓库导入。")
            return wrapper.absolutePath
        }
        // Direct argv resolution does not perform shell HOME expansion.
        return if (configured.startsWith("~/")) File(home, configured.removePrefix("~/")).absolutePath
            else configured
    }

    data class TerminalTarget(val runtime: RuntimeEnvironment, val executable: String)

    /** Resolve the native TUI with the same environment and executable policy as Claude stdio. */
    suspend fun terminalTarget(context: Context, workingDir: String?, runtimeId: String? = null): TerminalTarget =
        withContext(Dispatchers.IO) {
            val runtime = checkNotNull(selected(context, runtimeId)) { "Claude runtime is unavailable." }
            val cwd = RuntimeEnvironments.projectPathForRuntime(context, runtime,
                workingDir?.takeIf { it.isNotBlank() } ?: runtime.homePath)
            val executable = if (runtime is RuntimeEnvironment.IndependentLinux) {
                LinuxEnvironmentLease.use(context, runtime.distro).use {
                    RustClaudeLinux.executable(runtime)
                }
            } else {
                val env = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
                TermuxProcessEnvironment.resolveStdioExecutable(context, termuxClaudeExecutable(context),
                    File(cwd), env).also {
                    check(!TermuxProcessEnvironment.isGlibcExecutable(it)) { "Claude executable requires Linux." }
                }.absolutePath
            }
            TerminalTarget(runtime, executable)
        }

    private fun hostHome(context: Context, runtime: RuntimeEnvironment): File =
        if (runtime is RuntimeEnvironment.IndependentLinux) RustClaudeLinux.hostPath(context, runtime, runtime.homePath)
        else File(runtime.homePath).canonicalFile

    private fun guestPath(context: Context, runtime: RuntimeEnvironment, path: String): String =
        if (runtime is RuntimeEnvironment.IndependentLinux) RustClaudeLinux.guestPath(context, runtime, path)
        else File(path).canonicalPath

    private fun hostPath(context: Context, runtime: RuntimeEnvironment, path: String): File =
        if (runtime is RuntimeEnvironment.IndependentLinux) RustClaudeLinux.hostPath(context, runtime, path)
        else File(path).canonicalFile

    internal fun acceptsNewChats(context: Context): Boolean = selected(context) != null

    fun managesLocal(): Boolean = app?.let { selected(it) != null } == true

    private fun retired(context: Context, runtime: RuntimeEnvironment): Boolean =
        ownerPrefs(context, runtime).getBoolean("manager_retired_v1", false)

    fun routesNativeChat(id: String): Boolean = ownsChat(id) || app?.let { context ->
        sessionRuntime(context, id)?.let { retired(context, it) }
    } == true

    private fun marker(context: Context, id: String, runtime: RuntimeEnvironment): File? {
        if (!id.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) return null
        if (AuthPreferences.isRemoteEndpoint()) return null
        if (runtime !is RuntimeEnvironment.Termux && runtime !is RuntimeEnvironment.IndependentLinux) return null
        return File(hostHome(context, runtime), ".claude/agclio-rust-owned-v1/${id.lowercase()}")
    }

    /** A durable claimed chat cannot fall back to Go after process death. */
    fun ownsChat(id: String): Boolean {
        val context = app ?: return false
        val runtime = sessionRuntime(context, id) ?: return false
        return ownsChat(context, id, runtime)
    }

    private fun ownsChat(context: Context, id: String, runtime: RuntimeEnvironment): Boolean =
        ownerPrefs(context, runtime).contains(id) || marker(context, id, runtime)?.exists() == true

    private fun supportedRuntimes(context: Context): List<RuntimeEnvironment> =
        (listOf(RuntimeEnvironments.appRuntime(context)) + LinuxTerminalRuntime.entries.map {
            RuntimeEnvironments.independentLinux(context, it)
        }).map(RuntimeEnvironments::requireRustStdio)

    // Reuse the existing per-environment durable ownership store. Native history
    // may also establish identity without claiming process ownership.
    private fun sessionRuntime(context: Context, id: String): RuntimeEnvironment? {
        if (!localEnabled(context)) return null
        val live = bindings[id]?.runtime?.id
        if (live != null) return selected(context, live)
            ?: error("Claude 会话所属运行环境不可用。")
        val owners = supportedRuntimes(context).filter { runtime ->
            val prefs = ownerPrefs(context, runtime)
            prefs.contains(id) || prefs.getBoolean("listed:$id", false) ||
                (runtime.isInstalled && marker(context, id, runtime)?.exists() == true)
        }
        check(owners.size <= 1) { "Claude 会话在多个环境中存在，无法确认唯一归属。" }
        return owners.singleOrNull()?.let { selected(context, it.id) ?: error("Claude 会话所属运行环境不可用。") }
    }

    /** Read the existing durable session binding; never substitute the selected runtime. */
    fun runtimeIdForSession(context: Context, id: String): String? = sessionRuntime(context, id)?.id

    private fun ownerPrefs(context: Context, runtime: RuntimeEnvironment): android.content.SharedPreferences {
        val suffix = if (runtime is RuntimeEnvironment.IndependentLinux) "_" + runtime.distro.container else ""
        return context.getSharedPreferences("claude_rust_session_owners_v1" + suffix, Context.MODE_PRIVATE)
    }

    private fun retiredHosts(context: Context) =
        context.getSharedPreferences("claude_rust_clean_hosts_v1", Context.MODE_PRIVATE)

    private fun recordKey(id: String) = "runtime_record:$id"

    private fun publishRecord(context: Context, runtime: RuntimeEnvironment, id: String, generation: String, executionId: String) {
        val prefs = ownerPrefs(context, runtime)
        check(prefs.getString(id, null) == generation)
        check(prefs.edit().putString(recordKey(id), "$generation:$executionId").commit())
    }

    private fun recordCleanupConfirmed(context: Context, runtime: RuntimeEnvironment, id: String, generation: String): Boolean {
        val entry = ownerPrefs(context, runtime).getString(recordKey(id), null) ?: return false
        if (!entry.startsWith("$generation:")) return false
        val record = entry.substringAfter(':')
        if (!record.matches(Regex("[0-9a-f]{32}"))) return false
        return runCatching {
            val snapshot = RustTerminalRuntime.inspectStdio(context, record) ?: return@runCatching false
            snapshot.confirmsCleanup(record, snapshot.exitCode, true)
        }.getOrDefault(false)
    }

    private fun priorCleanupConfirmed(context: Context, runtime: RuntimeEnvironment, id: String, generation: String?): Boolean =
        generation != null && (retiredHosts(context).getBoolean(generation, false) ||
            recordCleanupConfirmed(context, runtime, id, generation))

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
     * Explicit send boundary. A local conversation binds only after retirement
     * of its previous manager. Reconnect never invokes this operation.
     * Returns true only when a new native generation was bound.
     */
    suspend fun prepareSend(id: String, options: JSONObject, existing: Boolean): Boolean {
        if (AuthPreferences.isRemoteEndpoint()) return false
        val context = checkNotNull(app) { "Claude local runtime is not initialized" }
        val origin = if (existing) sessionRuntime(context, id)
            ?: error("Claude 会话所属运行环境尚未确认，请刷新会话列表。")
            else sessionRuntime(context, id) ?: selected(context) ?: error("Claude Rust 运行环境不可用。")
        return withContext(Dispatchers.IO) {
            gate.withLock {
                val runtime = selected(context, origin.id) ?: error("Claude 会话所属运行环境不可用。")
                check(localEnabled(context)) { "Claude Rust 运行环境不可用。" }
                check(managerRetiredLocked(context, runtime)) { "Claude 旧管理器尚未完成退役。" }
                val host = LocalServerManager.ensureRustHost(context)
                check("claude-stream-preview" in host.capabilities && LocalServerManager.isCurrentRustHost(host))
                val prefs = ownerPrefs(context, runtime)
                if (ownsChat(context, id, runtime)) {
                    val previous = prefs.getString(id, null)
                    if (previous != host.generation) {
                        check(priorCleanupConfirmed(context, runtime, id, previous) &&
                            marker(context, id, runtime)?.isDirectory == true) {
                            "Claude 原 Host 清理未确认；未重新发送消息。"
                        }
                        bindings.remove(id)
                        check(prefs.edit().putString(id, host.generation).remove(recordKey(id)).commit())
                    }
                    val state = host.call("/api/local/claude/$id/binding")
                    if (state.optBoolean("exists")) {
                        if (state.optBoolean("live") && !state.optBoolean("reaped")) {
                            val previousBinding = checkNotNull(bindings[id]?.takeIf { it.host === host }) {
                                "Claude 原运行环境无法确认。"
                            }
                            val generation = state.getLong("generation")
                            if (previousBinding.generation != generation) {
                                bindings[id] = RustClaudeSessionBinding(context, host, id, generation,
                                    previousBinding.runtime, state.getLong("bufferStartSeq"))
                            }
                            return@withLock false
                        }
                        check(state.optBoolean("reaped")) { "Claude 旧进程清理尚未确认。" }
                    } else {
                        // A failed bind may have launched a supervisor before publishing its binding.
                        // Do not replace that execution record without cleanup evidence.
                        if (prefs.contains(recordKey(id))) check(recordCleanupConfirmed(context, runtime, id, host.generation)) {
                            "Claude 上次执行清理未确认；未重新发送消息。"
                        }
                        bindings.remove(id)
                    }
                } else {
                    claimLocked(context, runtime, host, id)
                }
                check(marker(context, id, runtime)?.isDirectory == true) { "Rust 所有权标记未确认。" }
                check(LocalServerManager.isCurrentRustHost(host) && selected(context, runtime.id) != null)
                bindClaimedLocked(context, runtime, host, id, options)
                true
            }
        }
    }

    private fun standaloneRetired(context: Context, runtime: RuntimeEnvironment): Boolean =
        LocalServerManager.rustHostAvailable(context) &&
            selected(context, runtime.id)?.identity == runtime.identity &&
            (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux)

    /** Admit native Rust Claude ownership without blocking on retired Go bridge
     * or /proc enumeration restrictions on Android. */
    private fun admitStandaloneWithoutGo(context: Context, runtime: RuntimeEnvironment): Boolean {
        if (!standaloneRetired(context, runtime)) return false
        check(ownerPrefs(context, runtime).edit().putBoolean("manager_retired_v1", true).commit())
        return true
    }

    private fun managerRetiredLocked(context: Context, runtime: RuntimeEnvironment): Boolean {
        // A durable claim does not authorize a reappearing compatibility writer.
        return if (retired(context, runtime)) standaloneRetired(context, runtime)
            else admitStandaloneWithoutGo(context, runtime)
    }

    suspend fun nativeManagerRetired(): Boolean = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext false
        if (selected(context) == null) return@withContext false
        gate.withLock {
            val runtime = selected(context) ?: return@withLock false
            managerRetiredLocked(context, runtime)
        }
    }

    private fun claimRetired(context: Context, runtime: RuntimeEnvironment, host: RustLocalBridge.Session, id: String): Boolean {
        check(retired(context, runtime))
        val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let { LinuxEnvironmentLease.use(context, it.distro) }
        try {
        val marker = checkNotNull(marker(context, id, runtime))
        check(id == id.lowercase())
        val parent = checkNotNull(marker.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        check(parent.canonicalFile == parent.absoluteFile)
        check(!marker.exists()) { "Claude session already has an ownership marker." }
        check(ownerPrefs(context, runtime).edit().putString(id, host.generation).commit())
        java.nio.file.Files.createDirectory(marker.toPath())
        android.system.Os.chmod(marker.absolutePath, 448)
        syncDirectory(parent.toPath())
        return true
        } finally { lease?.close() }
    }

    private fun claimLocked(context: Context, runtime: RuntimeEnvironment, host: RustLocalBridge.Session, id: String): Boolean {
        check(managerRetiredLocked(context, runtime)) { "Claude 旧管理器尚未完成退役，不能启动本地会话。" }
        return claimRetired(context, runtime, host, id)
    }

    fun chatBinding(id: String): RustClaudeSessionBinding? {
        if (!ownsChat(id)) return null
        return checkNotNull(bindings[id]) { "Rust Claude binding not confirmed; explicit recovery required." }
            .also { check(it.isCurrent()) { "Rust Claude binding changed; explicit recovery required." } }
    }

    private fun bindClaimedLocked(context: Context, runtime: RuntimeEnvironment, host: RustLocalBridge.Session, id: String, options: JSONObject): RustClaudeSessionBinding {
        check(marker(context, id, runtime)?.isDirectory == true)
        check(LocalServerManager.isCurrentRustHost(host))
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        val use = linux?.let { LinuxEnvironmentLease.use(context, it.distro) }
        try {
        val home = hostHome(context, runtime)
        val cwd = guestPath(context, runtime, options.optString("cwd").ifBlank { runtime.projectsPath })
        val directory = hostPath(context, runtime, cwd)
        require(directory.isDirectory && directory.canExecute())
        val config = File(home, ".claude")
        fun directDir(file: File): File {
            check(file.isDirectory || file.mkdirs()) { "Claude native directory unavailable." }
            check(file.canonicalFile == file.absoluteFile) { "Claude directory must not be a symlink." }
            return file
        }
        directDir(config)
        val projects = directDir(File(config, "projects"))
        val project = cwd.replace(Regex("[^A-Za-z0-9]"), "-")
        check(project.length <= 200) { "Long Claude project path requires native directory discovery." }
        val transcriptDir = directDir(File(projects, project))
        val nativeFile = File(transcriptDir, "$id.jsonl")
        val matches = projects.listFiles()?.filter { it.isDirectory && File(it, "$id.jsonl").exists() }
            ?: error("Cannot inspect Claude project history.")
        check(matches.all { it == transcriptDir } && matches.size <= 1) { "Claude session belongs to another project." }
        check(!nativeFile.exists() || nativeFile.isFile && nativeFile.canonicalFile == nativeFile.absoluteFile)
        val plan = if (linux != null) RustClaudeLinux.launch(linux, cwd) else {
            val configured = termuxClaudeExecutable(context)
            val environment = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
            val executable = TermuxProcessEnvironment.resolveStdioExecutable(context, configured, directory, environment)
            check(!TermuxProcessEnvironment.isGlibcExecutable(executable))
            JSONObject().put("argv_prefix", JSONArray(listOf(executable.absolutePath)))
                .put("cwd", directory.absolutePath).put("env", JSONObject(environment))
        }
        val guestHome = if (linux != null) runtime.homePath else home.absolutePath
        plan.put("resume", nativeFile.isFile).put("transcript_dir", transcriptDir.absolutePath)
            .put("provider_config", JSONObject().put("host_config", config.absolutePath).put("guest_config", "$guestHome/.claude"))
        val attachmentDir = directDir(File(home, ".antigem/claude-attachments/$id"))
        plan.put("attachments", JSONObject().put("host_dir", attachmentDir.absolutePath).put("guest_dir", "$guestHome/.antigem/claude-attachments/$id"))
        val shared = listOf(guestPath(context, runtime, runtime.projectsPath), "$guestHome/.antigem/uploads", "$guestHome/.antigem/memory").distinct()
        shared.forEach { directDir(hostPath(context, runtime, it)) }
        plan.put("shared_dirs", JSONArray(shared))
        for (key in listOf("model", "permission_mode", "effort", "thinking")) {
            options.optString(key).takeIf { it.isNotBlank() && !(key in setOf("model", "effort") && it == "default") }
                ?.let { plan.put(key, it) }
        }
        if (!plan.has("permission_mode")) {
            val stored = host.call("/api/local/claude/control/settings/read", JSONObject().put("config_dir", config.absolutePath))
                .optJSONObject("settings")?.optJSONObject("permissions")?.optString("defaultMode")
            plan.put("permission_mode", stored?.takeIf { it in setOf("default", "acceptEdits", "plan", "auto", "dontAsk") } ?: "default")
        }
        val state = RustClaudeLinux.bind(context, runtime, host, id, plan) {
            publishRecord(context, runtime, id, host.generation, it)
        }
        val generation = state.getLong("generation")
        check(generation > 0 && LocalServerManager.isCurrentRustHost(host))
        return RustClaudeSessionBinding(context, host, id, generation, runtime.identity, state.getLong("bufferStartSeq"))
            .also { bindings[id] = it }
        } finally { use?.close() }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            gate.withLock {
                if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return@withLock
                val context = app
                val staleIds = bindings.entries
                    .filter { previousRuntime == null || it.value.runtime == previousRuntime }
                    .map { it.key to it.value }
                if (context != null && LocalServerManager.rustHostConnection().generation != null) {
                    val host = runCatching { LocalServerManager.ensureRustHost(context) }.getOrNull()
                    if (host != null && "claude-stream-preview" in host.capabilities) {
                        if (previousRuntime == null) {
                            nativeLogin?.takeIf { it.second == host.generation }?.let { login ->
                                runCatching {
                                    val path = "/api/local/claude/control/login/" + login.first
                                    if (host.call(path).optJSONObject("login")?.optString("state") == "pending")
                                        host.call(path + "/cancel", JSONObject())
                                }
                            }
                            nativeLogin = null
                        }
                        for ((id, binding) in staleIds) {
                            if (binding.host === host) {
                                runCatching {
                                    host.call("/api/local/claude/$id/stop",
                                        JSONObject().put("generation", binding.generation))
                                }
                            }
                        }
                    }
                }
                for ((id, binding) in staleIds) {
                    if (bindings[id] === binding) bindings.remove(id)
                }
            }
        }.onFailure {
            android.util.Log.w("RustClaudeRuntime", "Claude cleanup after runtime switch failed", it)
        }
    }

    suspend fun stopIdleOrBound(id: String, restart: Boolean): String = withContext(Dispatchers.IO) {
        val context = checkNotNull(app)
        gate.withLock {
            val runtime = sessionRuntime(context, id) ?: error("Claude 会话所属运行环境尚未确认。")
            check(retired(context, runtime) || ownsChat(context, id, runtime))
            val host = LocalServerManager.ensureRustHost(context)
            val previous = ownerPrefs(context, runtime).getString(id, null)
            if (ownsChat(context, id, runtime)) check(previous == host.generation || priorCleanupConfirmed(context, runtime, id, previous)) {
                "Claude 原 Host 清理未确认。"
            }
            val state = host.call("/api/local/claude/$id/binding")
            if (!state.optBoolean("exists") || state.optBoolean("reaped")) return@withLock JSONObject().put("success", true).toString()
            host.call("/api/local/claude/$id/" + (if (restart) "restart" else "stop"),
                JSONObject().put("generation", state.getLong("generation"))).toString()
        }
    }

    /** Resume in an external TUI only after the previous managed CLI has
     * confirmed cleanup. An idle prompt is not an exited process. */
    suspend fun prepareNativeTuiHandoff(id: String) = withContext(Dispatchers.IO) {
        val context = checkNotNull(app)
        gate.withLock {
            val runtime = sessionRuntime(context, id) ?: error("Claude 会话所属运行环境尚未确认。")
            check(marker(context, id, runtime) != null && managerRetiredLocked(context, runtime)) {
                "Claude 会话或本地管理器不可用。"
            }
            val host = LocalServerManager.ensureRustHost(context)
            val prefs = ownerPrefs(context, runtime)
            val previous = prefs.getString(id, null)
            if (ownsChat(context, id, runtime)) check(previous == host.generation ||
                priorCleanupConfirmed(context, runtime, id, previous)) {
                "Claude 原 Host 清理未确认。"
            }
            val state = host.call("/api/local/claude/$id/binding")
            if (state.optBoolean("exists")) {
                check(!state.optBoolean("busy") && state.optInt("pendingTurns", -1) == 0) {
                    "Claude 仍有待处理轮次，无法交接。"
                }
                if (!state.optBoolean("reaped")) {
                    val receipt = host.call("/api/local/claude/$id/stop",
                        JSONObject().put("generation", state.getLong("generation")))
                    check(receipt.optBoolean("success") && receipt.optBoolean("reaped")) {
                        "Claude 旧进程退出未确认。"
                    }
                }
            } else if (previous == host.generation && prefs.contains(recordKey(id))) {
                check(recordCleanupConfirmed(context, runtime, id, host.generation)) {
                    "Claude 上次执行清理未确认。"
                }
            }
            check(selected(context, runtime.id)?.identity == runtime.identity &&
                LocalServerManager.isCurrentRustHost(host)) { "Claude 运行环境已切换。" }
            bindings.remove(id)
            Unit
        }
    }

    suspend fun recoverBinding(id: String): RustClaudeSessionBinding? = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext null
        if (!ownsChat(id)) return@withContext null
        gate.withLock {
            val previous = bindings[id]?.takeIf { it.isCurrent() } ?: return@withLock null
            val host = previous.host
            val runtime = selected(context, previous.runtime.id) ?: return@withLock null
            if (ownerPrefs(context, runtime).getString(id, null) != host.generation) return@withLock null
            val state = host.call("/api/local/claude/$id/binding")
            if (!state.optBoolean("exists")) return@withLock null
            val generation = state.getLong("generation")
            if (previous.generation == generation) return@withLock previous
            RustClaudeSessionBinding(context, host, id, generation, previous.runtime,
                state.getLong("bufferStartSeq")).also { bindings[id] = it }
        }
    }

    /** Enumerate the authenticated native catalogs of installed supported runtimes.
     * Failure must not replace a previously visible conversation list with a partial one. */
    suspend fun historyList(): String? = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext null
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        val runtimes = supportedRuntimes(context).filter { it.isInstalled }
        check(runtimes.isNotEmpty()) { "Claude 运行环境不可用。" }
        val rows = linkedMapOf<String, JSONObject>()
        for (runtime in runtimes) {
            val catalog = JSONObject(checkNotNull(manage("history-list", targetRuntimeId = runtime.id)))
            check(catalog.optBoolean("success", true)) { "Claude 会话目录读取失败。" }
            val sessions = catalog.getJSONArray("sessions")
            for (i in 0 until sessions.length()) {
                val row = sessions.getJSONObject(i)
                val id = row.getString("id")
                check(rows.put(id, row) == null) { "Claude 会话在多个环境中存在，无法确认唯一归属。" }
            }
        }
        JSONObject().put("success", true).put("sessions", JSONArray(rows.values.toList())).toString()
    }

    /**
     * Existing management pages use the existing Rust control/storage routes.
     * Null means the local Rust runtime is not selected, never a failed write.
     */
    suspend fun manage(operation: String, cwd: String? = null, args: JSONObject = JSONObject(), targetRuntimeId: String? = null): String? =
        withContext(Dispatchers.IO) {
            val context = app ?: return@withContext null
            if (AuthPreferences.isRemoteEndpoint()) return@withContext null
            val sessionOperation = operation in setOf("offline-history", "rename", "delete", "fork", "rewind", "archive")
            val origin = if (sessionOperation) sessionRuntime(context, args.getString("id"))
                ?: error("Claude 会话所属运行环境尚未确认，请刷新会话列表。")
                else selected(context, targetRuntimeId) ?: error("Claude 运行环境不可用。")
            gate.withLock {
                val runtime = selected(context, origin.id) ?: error("Claude 运行环境不可用。")
                // Fresh guest admission may require an exclusive maintenance
                // lease; establish it before taking this operation's use lease.
                if (operation in setOf("rename", "delete", "fork", "rewind", "archive") &&
                    (!ownsChat(context, args.getString("id"), runtime) || operation == "fork")) {
                    check(managerRetiredLocked(context, runtime)) { "Claude 旧管理器尚未完成退役，不能修改历史。" }
                }
                check(selected(context, runtime.id)?.identity == runtime.identity) { "Claude 运行环境不可用。" }
                val linux = runtime as? RuntimeEnvironment.IndependentLinux
                val use = linux?.let { LinuxEnvironmentLease.use(context, it.distro) }
                try {
                val host = LocalServerManager.ensureRustHost(context)
                check("claude-stream-preview" in host.capabilities && LocalServerManager.isCurrentRustHost(host))
                val home = hostHome(context, runtime)
                val config = File(home, ".claude")
                check(config.isDirectory || config.mkdirs())
                check(config.canonicalFile == config.absoluteFile)
                val configBody = JSONObject().put("config_dir", config.absolutePath)
                fun workspace(): File {
                    val p = hostPath(context, runtime, guestPath(context, runtime, cwd?.takeIf { it.isNotBlank() } ?: runtime.projectsPath))
                    require(p.isAbsolute && p.isDirectory)
                    return p
                }
                fun plan(): JSONObject {
                    val dir = if (cwd.isNullOrBlank()) home else workspace()
                    if (linux != null) return RustClaudeLinux.launch(linux,
                        guestPath(context, runtime, cwd?.takeIf { it.isNotBlank() } ?: runtime.homePath))
                    val env = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
                    val executable = TermuxProcessEnvironment.resolveStdioExecutable(context,
                        termuxClaudeExecutable(context), dir, env)
                    check(!TermuxProcessEnvironment.isGlibcExecutable(executable))
                    return JSONObject().put("argv_prefix", JSONArray(listOf(executable.absolutePath)))
                        .put("cwd", dir.absolutePath).put("env", JSONObject(env))
                }
                fun control(path: String, timeout: Long, wrap: (JSONObject) -> JSONObject = { it }): JSONObject {
                    val launch = plan()
                    return RustClaudeLinux.management(context, runtime, host, launch) { native ->
                        host.call(path, wrap(native), timeout)
                    }
                }
                fun remember(key: String, value: JSONObject): JSONObject =
                    value.also { revisions[runtime.identity.id + ":" + key] = host.generation to it }
                fun prior(key: String): JSONObject = revisions[runtime.identity.id + ":" + key]?.takeIf { it.first == host.generation }?.second
                    ?: error("配置版本已变化，请重新加载后保存。")
                fun patch(old: JSONObject, next: JSONObject): JSONObject {
                    val out = JSONObject()
                    for (key in old.keys()) if (!next.has(key)) out.put(key, JSONObject.NULL)
                    for (key in next.keys()) {
                        val a = old.opt(key)
                        val b = next.get(key)
                        if (a is JSONObject && b is JSONObject) {
                            val p = patch(a, b)
                            if (p.length() > 0) out.put(key, p)
                        } else if (!old.has(key) || a.toString() != b.toString()) out.put(key, b)
                    }
                    return out
                }
                fun historyRequest(catalog: JSONObject, id: String): JSONObject {
                    val rows = catalog.getJSONArray("sessions")
                    val row = (0 until rows.length()).map { rows.getJSONObject(it) }.singleOrNull {
                        it.optString("id") == id
                    } ?: error("Claude 会话不存在或身份不唯一。")
                    return JSONObject().put("config_dir", config.absolutePath)
                        .put("project", row.getString("project"))
                        .put("session", if (row.optBoolean("subagent")) row.getString("root_session_id") else id)
                        .apply { if (row.optBoolean("subagent")) put("agent", id) }
                }
                val result = when (operation) {
                    "login-start" -> {
                        val method = args.getString("method")
                        require(method in setOf("claudeai", "console"))
                        control("/api/local/claude/control/login", 110) { JSONObject().put("method", method).put("plan", it) }
                            .also { result ->
                                val id = result.getJSONObject("login").getString("login_id")
                                nativeLogin = Triple(id, host.generation, runtime.identity.id)
                            }
                    }
                    "login-state", "login-code", "login-cancel" -> {
                        val id = args.getString("id")
                        require(id.toLongOrNull()?.let { it > 0 } == true)
                        check(nativeLogin == Triple(id, host.generation, runtime.identity.id)) { "Claude 登录会话已失效，请重新登录。" }
                        val path = "/api/local/claude/control/login/" + id
                        when (operation) {
                            "login-state" -> host.call(path)
                            "login-code" -> host.call(path + "/code", JSONObject().put("code", args.getString("code")), 70)
                            else -> host.call(path + "/cancel", JSONObject()).also { nativeLogin = null }
                        }
                    }
                    "logout" -> control("/api/local/claude/control/logout", 40)
                    "sandbox" -> if (linux != null) {
                        val settings = host.call("/api/local/claude/control/settings/read", configBody)
                        val probe = linux.executeArgv(listOf("/bin/sh", "-c", RustClaudeLinux.SANDBOX_PROBE), timeoutSeconds = 25)
                        val verified = probe.exitCode == 0 && probe.output.trim() == "agclio-boundary"
                        JSONObject().put("success", true)
                            .put("enabled", settings.optJSONObject("settings")?.optJSONObject("sandbox")?.optBoolean("enabled") == true)
                            .put("available", verified).put("verified", verified)
                            .apply { if (!verified) put("reason", "Guest bubblewrap/socat or namespace isolation probe failed.") }
                    } else {
                        val env = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
                        fun executable(name: String): String? = runCatching {
                            TermuxProcessEnvironment.resolveStdioExecutable(context, name, home, env)
                                .takeUnless { TermuxProcessEnvironment.isGlibcExecutable(it) }?.absolutePath
                        }.getOrNull()
                        val temp = File(context.cacheDir, "claude-sandbox")
                        check(temp.isDirectory || temp.mkdirs())
                        val body = configBody.put("plan", JSONObject().put("argv_prefix", JSONArray(listOf("/system/bin/sh")))
                            .put("cwd", home.absolutePath).put("env", JSONObject(env)))
                            .put("temp_dir", temp.absolutePath)
                            .put("bwrap", executable("bwrap") ?: JSONObject.NULL)
                            .put("socat", executable("socat") ?: JSONObject.NULL)
                            .put("shell", executable("sh") ?: JSONObject.NULL)
                        RustClaudeLinux.management(context, runtime, host, body.getJSONObject("plan")) {
                            host.call("/api/local/claude/control/sandbox", body.put("plan", it), 25)
                        }
                    }
                    "settings" -> remember("settings", host.call("/api/local/claude/control/settings/read", configBody))
                    "save-settings" -> {
                        val old = prior("settings")
                        val desired = args.getJSONObject("settings")
                        host.call("/api/local/claude/control/settings/patch", configBody
                            .put("expected_revision", old.getString("revision"))
                            .put("patch", patch(old.getJSONObject("settings"), desired))).also {
                            remember("settings", JSONObject().put("revision", it.getString("revision")).put("settings", desired))
                        }
                    }
                    "plugins" -> {
                        val plugins = control("/api/local/claude/control/catalog/plugins", 130)
                        val marketplaces = control("/api/local/claude/control/catalog/marketplaces", 70)
                        plugins.put("marketplaces", marketplaces.getJSONArray("marketplaces"))
                    }
                    "plugin" -> {
                        val action = args.getString("action")
                        require(action in setOf("install", "uninstall", "enable", "disable", "update", "marketplace-add", "marketplace-remove", "marketplace-update"))
                        control("/api/local/claude/control/plugins/$action", 320) { args.getJSONObject("body").put("plan", it) }
                    }
                    "mcp-add", "mcp-remove" -> {
                        val scope = args.optString("scope").ifBlank { if (operation == "mcp-add") "user" else "" }
                        val body = JSONObject().put("name", args.getString("name")).put("scope", scope)
                        if (operation == "mcp-add") {
                            val transport = args.optString("transport", "stdio")
                            val value = JSONObject().put("type", transport)
                            if (transport == "stdio") value.put("command", args.getString("command"))
                                .put("args", args.optJSONArray("args") ?: JSONArray()).put("env", args.optJSONObject("env") ?: JSONObject())
                            else value.put("url", args.getString("url")).put("headers", args.optJSONObject("headers") ?: JSONObject())
                            body.put("config", value)
                        }
                        val action = if (operation == "mcp-add") "add" else "remove"
                        control("/api/local/claude/control/mcp/$action", 80) { body.put("plan", it) }
                    }
                    "memory", "save-memory" -> {
                        val scope = args.getString("scope")
                        val dir = if (scope == "user") config else workspace()
                        val body = JSONObject().put("directory", dir.absolutePath).put("scope", scope)
                        val key = "memory:" + scope + ":" + dir.absolutePath
                        if (operation == "memory") remember(key, host.call("/api/local/claude/storage/memory", body))
                        else host.call("/api/local/claude/storage/memory", body.put("expected_revision", prior(key).getString("revision"))
                            .put("content", args.getString("content"))).also { remember(key, it) }
                    }
                    "provider-fetch" -> host.call("/api/local/claude/storage/providers/fetch",
                        args.put("config_dir", config.absolutePath), 100).getJSONObject("data")
                    "provider-test" -> host.call("/api/local/claude/storage/providers/test",
                        args.put("config_dir", config.absolutePath), 130)
                    "provider-restart" -> host.call("/api/local/claude/storage/providers/restart",
                        args.put("config_dir", config.absolutePath), 60)
                    "provider-import" -> host.call("/api/local/claude/storage/providers/import", configBody).also {
                        revisions.remove(runtime.identity.id + ":settings")
                        revisions.remove(runtime.identity.id + ":providers")
                    }
                    "providers" -> remember("providers", host.call("/api/local/claude/storage/providers/list", configBody))
                    "save-provider", "delete-provider" -> {
                        val old = prior("providers")
                        val provider = args.optJSONObject("provider")
                        val id = args.optString("id").ifBlank {
                            check(provider != null)
                            "p-" + java.util.UUID.randomUUID().toString().replace("-", "")
                        }
                        host.call("/api/local/claude/storage/providers/change", configBody
                            .put("id", id).put("expected_revision", old.getString("revision"))
                            .put("provider", provider ?: JSONObject.NULL)).also {
                            remember("providers", host.call("/api/local/claude/storage/providers/list",
                                JSONObject().put("config_dir", config.absolutePath)))
                        }
                    }
                    "auto-memory", "delete-auto-memory" -> {
                        // Native auto memory is shared by a repository, not by
                        // each worktree. Refuse ambiguous worktree/custom mappings
                        // instead of deleting a guessed file in another project.
                        val dir = workspace()
                        val repo = generateSequence(dir) { it.parentFile }.takeWhile { candidate ->
                            linux == null || runCatching { RustClaudeLinux.guestForHost(context, linux, candidate) }.isSuccess
                        }.firstOrNull { File(it, ".git").exists() }
                        check(repo == null || File(repo, ".git").isDirectory) { "该工作树需要 Claude 原生记忆目录解析。" }
                        val project = repo ?: dir
                        val settingsFiles = listOf(File(config, "settings.json"), File(project, ".claude/settings.json"),
                            File(project, ".claude/settings.local.json"), File(dir, ".claude/settings.json"),
                            File(dir, ".claude/settings.local.json"))
                        check(settingsFiles.none { it.isFile && JSONObject(it.readText()).has("autoMemoryDirectory") }) {
                            "自定义自动记忆目录请通过 Claude 原生 /memory 管理。"
                        }
                        val environment = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
                        check(environment["CLAUDE_CONFIG_DIR"].isNullOrBlank() && environment["CLAUDE_CODE_PROJECT_DIR_NAME"].isNullOrBlank()) {
                            "自定义 Claude 配置映射需要原生目录解析。"
                        }
                        val mapped = if (linux != null) RustClaudeLinux.guestForHost(context, linux, project) else project.absolutePath
                        val encoded = mapped.replace(Regex("[^A-Za-z0-9]"), "-")
                        check(encoded.length <= 200) { "长项目路径需要 Claude 原生记忆目录解析。" }
                        val memory = File(config, "projects/" + encoded + "/memory")
                        check(memory.canonicalFile == memory.absoluteFile)
                        val body = JSONObject().put("directory", memory.absolutePath)
                        val key = "auto-memory:" + memory.absolutePath
                        if (operation == "auto-memory") remember(key, host.call("/api/local/claude/storage/auto-memory", body))
                        else {
                            val name = args.getString("name")
                            val files = prior(key).getJSONArray("files")
                            val row = (0 until files.length()).map { files.getJSONObject(it) }.singleOrNull { it.optString("name") == name }
                                ?: error("记忆文件已变化，请刷新。")
                            check(!row.isNull("revision")) { "请使用 Claude 原生文件管理删除大文件。" }
                            host.call("/api/local/claude/storage/auto-memory/delete", body.put("name", name)
                                .put("expected_revision", row.getString("revision"))).also {
                                remember(key, host.call("/api/local/claude/storage/auto-memory", JSONObject().put("directory", memory.absolutePath)))
                            }
                        }
                    }
                    "history-list" -> host.call("/api/local/claude/history/list", configBody).also { catalog ->
                        val rows = catalog.getJSONArray("sessions")
                        val prefs = ownerPrefs(context, runtime)
                        val edit = prefs.edit()
                        // Only remove catalog-derived observations; never discard claimed ownership.
                        prefs.all.keys.filter { it.startsWith("listed:") }.forEach { edit.remove(it) }
                        for (i in 0 until rows.length()) {
                            val id = rows.getJSONObject(i).getString("id")
                            edit.putBoolean("listed:$id", true)
                        }
                        check(edit.commit())
                    }
                    "offline-history" -> {
                        val id = args.getString("id")
                        if (id.startsWith("agent-")) {
                            val catalog = host.call("/api/local/claude/history/list", configBody)
                            host.call("/api/local/claude/history/read", historyRequest(catalog, id))
                        } else host.call("/api/local/claude/history/session",
                            JSONObject().put("config_dir", config.absolutePath).put("session", id))
                    }
                    "rename", "delete", "fork", "rewind" -> {
                        val id = args.getString("id")
                        if (!ownsChat(context, id, runtime)) check(claimLocked(context, runtime, host, id)) { "Claude session ownership unavailable." }
                        check(marker(context, id, runtime)?.isDirectory == true)
                        val previous = ownerPrefs(context, runtime).getString(id, null)
                        check(previous == host.generation || priorCleanupConfirmed(context, runtime, id, previous)) {
                            "Claude 原 Host 清理未确认，无法修改历史。"
                        }
                        val body = JSONObject().put("config_dir", config.absolutePath).put("session", id)
                        for (key in listOf("title", "before", "new_id")) if (args.has(key)) body.put(key, args.getString(key))
                        if (operation == "fork") {
                            val destination = args.getString("new_id")
                            check(sessionRuntime(context, destination) == null && claimLocked(context, runtime, host, destination)) {
                                "Claude 分叉目标所有权交接失败。"
                            }
                        }
                        host.call("/api/local/claude/history/mutate/$operation", body, 30).also {
                            if (operation == "rewind" || operation == "delete") bindings.remove(id)
                        }
                    }
                    "archive" -> {
                        val id = args.getString("id")
                        if (!ownsChat(context, id, runtime)) check(claimLocked(context, runtime, host, id)) { "Claude session ownership unavailable." }
                        val catalog = host.call("/api/local/claude/history/list", configBody)
                        val body = historyRequest(catalog, args.getString("id"))
                        require(!body.has("agent"))
                        host.call("/api/local/claude/history/archive", body.put("archived", args.getBoolean("archived"))
                            .put("expected_revision", catalog.getString("archiveRevision")))
                    }
                    else -> error("Unknown Claude management operation")
                }
                check(LocalServerManager.isCurrentRustHost(host) && selected(context, runtime.id)?.identity == runtime.identity)
                result.toString()
                } finally { use?.close() }
            }
        }

    /**
     * Null means the legacy route is still the selected owner. Once a Rust
     * read has been selected, transport errors are propagated, never silently
     * retried on Go. All calls use the authenticated current host.
     */
    suspend fun read(operation: String, cwd: String? = null, sessionId: String? = null,
        targetRuntimeId: String? = null): String? = withContext(Dispatchers.IO) {
        require(operation in setOf("status", "info", "usage", "mcp", "settings"))
        val context = app ?: return@withContext null
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        val origin = if (sessionId != null) sessionRuntime(context, sessionId)
            ?: error("Claude 会话所属运行环境尚未确认，请刷新会话列表。")
            else selected(context, targetRuntimeId) ?: return@withContext null
        check(targetRuntimeId == null || origin.id == targetRuntimeId) {
            "Claude 会话归属与指定运行环境不一致。"
        }
        gate.withLock {
            val runtime = selected(context, origin.id) ?: error("Claude 运行环境不可用。")
            fun stillRuntime(): Boolean =
                selected(context, if (sessionId != null || targetRuntimeId != null) origin.id else null)?.identity == runtime.identity
            if (runtime is RuntimeEnvironment.IndependentLinux) {
                if (operation != "status") {
                    val use = LinuxEnvironmentLease.use(context, runtime.distro)
                    try {
                        val host = LocalServerManager.ensureRustHost(context)
                        check("claude-stream-preview" in host.capabilities)
                        val config = File(hostHome(context, runtime), ".claude")
                        check(config.isDirectory || config.mkdirs())
                        check(config.canonicalFile == config.absoluteFile)
                        if (operation == "settings") return@withLock host.call("/api/local/claude/control/settings/read",
                            JSONObject().put("config_dir", config.absolutePath)).toString()
                        val guestCwd = guestPath(context, runtime, cwd?.takeIf { it.isNotBlank() } ?: runtime.homePath)
                        val plan = RustClaudeLinux.launch(runtime, guestCwd)
                        val result = RustClaudeLinux.management(context, runtime, host, plan) {
                            host.call("/api/local/claude/control/query/$operation", it, 110)
                        }
                        if (operation == "info") {
                            val settings = host.call("/api/local/claude/control/settings/read", JSONObject().put("config_dir", config.absolutePath))
                            val mode = settings.optJSONObject("settings")?.optJSONObject("permissions")?.optString("defaultMode")
                            result.put("default_mode", mode?.takeIf { it.isNotBlank() && it != "bypassPermissions" } ?: "auto")
                        }
                        check(stillRuntime() && LocalServerManager.isCurrentRustHost(host))
                        return@withLock result.toString()
                    } finally { use.close() }
                }
                val executable = try { RustClaudeLinux.executable(runtime) } catch (_: java.io.IOException) {
                    return@withLock JSONObject().put("success", true).put("installed", false).toString()
                }
                val version = runtime.executeArgv(listOf(executable, "--version"), timeoutSeconds = 15)
                check(version.exitCode == 0) { "Claude version probe failed." }
                val auth = runtime.executeArgv(listOf(executable, "auth", "status"), timeoutSeconds = 20)
                check(auth.exitCode in setOf(0, 1)) { "Claude authentication status failed." }
                check(stillRuntime())
                return@withLock JSONObject().put("success", true).put("installed", true)
                    .put("version", version.output.trim()).put("bin_path", executable).put("auth", JSONObject(auth.output)).toString()
            }
            val home = File(runtime.homePath).canonicalFile
            val host = LocalServerManager.ensureRustHost(context)
            check("claude-stream-preview" in host.capabilities) { "Rust Claude management is unavailable in this host." }
            fun stillSelected() {
                check(stillRuntime() &&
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
            val configured = termuxClaudeExecutable(context)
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
                val version = runtime.executeArgv(listOf(executable.absolutePath, "--version"),
                    timeoutSeconds = 15, workingDir = directory.absolutePath, environment = environment)
                check(version.exitCode == 0 && version.output.trim().length in 1..512) { "Claude version probe failed." }
                val auth = runtime.executeArgv(listOf(executable.absolutePath, "auth", "status"),
                    timeoutSeconds = 20, workingDir = directory.absolutePath, environment = environment)
                check(auth.exitCode in setOf(0, 1)) { "Claude authentication status failed." }
                JSONObject().put("success", true).put("installed", true)
                    .put("version", version.output.trim()).put("auth", JSONObject(auth.output))
                    .put("bin_path", executable.absolutePath)
            } else {
                RustClaudeLinux.management(context, runtime, host, plan) {
                    host.call("/api/local/claude/control/query/$operation", it, 110)
                }.apply {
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
