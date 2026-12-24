package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
    private val controlGate = Mutex()
    private val bindings = ConcurrentHashMap<String, RustClaudeSessionBinding>()
    private val revisions = mutableMapOf<String, Pair<String, JSONObject>>()
    private data class LoginOwner(val id: String, val hostGeneration: String, val runtimeId: String, val profile: String)
    private var nativeLogin: LoginOwner? = null

    internal fun initialize(context: Context) { app = context.applicationContext }

    private fun selected(context: Context, runtimeId: String? = null): RuntimeEnvironment? {
        if (!localEnabled(context)) return null
        val target = if (runtimeId == null) RuntimeEnvironments.current(context)
            else RuntimeEnvironments.byId(context, runtimeId) ?: return null
        val runtime = target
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
        if (configured == prefs.getDefaultClaudeBinaryPath()) return "claude"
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
                    File(cwd), env).absolutePath
            }
            TerminalTarget(runtime, executable)
        }

    private fun hostHome(context: Context, runtime: RuntimeEnvironment): File =
        if (runtime is RuntimeEnvironment.IndependentLinux) RustClaudeLinux.hostPath(context, runtime, runtime.homePath)
        else File(runtime.homePath).canonicalFile

    private fun claudeConfigDir(context: Context, runtime: RuntimeEnvironment,
        profile: String = AgentPersistentStorage.configuredProfile(context)): File {
        check(AgentPersistentStorage.configuredProfile(context) == profile) { "Claude storage profile changed; refresh." }
        AgentPersistentStorage.ensureMigrated(context, runtime, AgentPersistentStorage.AgentScope.CLAUDE, profile)
        return AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CLAUDE, profile).canonicalFile
    }

    private fun guestClaudeConfigDir(context: Context, runtime: RuntimeEnvironment): String =
        AgentPersistentStorage.guestAgentDir(context, runtime, AgentPersistentStorage.AgentScope.CLAUDE)

    private fun guestPath(context: Context, runtime: RuntimeEnvironment, path: String): String =
        if (runtime is RuntimeEnvironment.IndependentLinux) RustClaudeLinux.guestPath(context, runtime, path)
        else File(path).canonicalPath

    private fun hostPath(context: Context, runtime: RuntimeEnvironment, path: String): File =
        if (runtime is RuntimeEnvironment.IndependentLinux) RustClaudeLinux.hostPath(context, runtime, path)
        else File(path).canonicalFile

    fun managesLocal(): Boolean = app?.let { selected(it) != null } == true

    private fun marker(context: Context, id: String, runtime: RuntimeEnvironment): File? {
        if (!id.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) return null
        if (AuthPreferences.isRemoteEndpoint()) return null
        if (runtime !is RuntimeEnvironment.Termux && runtime !is RuntimeEnvironment.IndependentLinux) return null
        return File(claudeConfigDir(context, runtime), "agclio-rust-owned-v1/${id.lowercase()}")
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
        })

    // Reuse the existing per-environment durable ownership store. Native history
    // may also establish identity without claiming process ownership.
    private fun sessionRuntime(context: Context, id: String): RuntimeEnvironment? {
        if (!localEnabled(context)) return null
        val live = bindings[id]?.runtime?.id
        if (live != null) return selected(context, live)
            ?: error("Claude 会话所属运行环境不可用。")
        val prefOwners = supportedRuntimes(context).filter { runtime ->
            val prefs = ownerPrefs(context, runtime)
            prefs.contains(id) || prefs.getBoolean("listed:$id", false)
        }
        val activePrefOwner = prefOwners.firstOrNull { selected(context, it.id) != null }
        if (activePrefOwner != null) {
            return selected(context, activePrefOwner.id)
        }
        val current = selected(context)
        if (current != null && marker(context, id, current)?.exists() == true) {
            return current
        }
        return null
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

    // The shared Host now awaits the same native Claude cleanup used by
    // quiesce. Only a successful native shutdown may record retirement.
    internal fun recordHostRetirement(host: RustLocalBridge.Session) {
        val context = app ?: return
        check(retiredHosts(context).edit().putBoolean(host.generation, true).commit())
    }

    /**
     * Explicit send boundary. A local conversation binds only after retirement
     * of its previous manager. Reconnect never invokes this operation.
     * Returns true only when a new native generation was bound.
     */
    suspend fun prepareSend(id: String, options: JSONObject, existing: Boolean, expectedProfile: String? = null, expectedRuntimeId: String? = null, trustedTeamMcpConfig: JSONObject? = null): Boolean {
        if (AuthPreferences.isRemoteEndpoint()) return false
        val context = checkNotNull(app) { "Claude local runtime is not initialized" }
        fun checkProfile() {
            if (expectedProfile != null) check(AgentPersistentStorage.configuredProfile(context) == expectedProfile) {
                "Claude active storage profile changed."
            }
        }
        checkProfile()
        val origin = if (expectedRuntimeId != null) {
            // Rust's confirmed session owner selects this host target. The host
            // still validates actual process receipts/guest mappings below.
            selected(context, expectedRuntimeId) ?: error("Claude 会话所属运行环境不可用。")
        } else if (existing) sessionRuntime(context, id)
            ?: error("Claude 会话所属运行环境尚未确认，请刷新会话列表。")
            else sessionRuntime(context, id) ?: selected(context) ?: error("Claude Rust 运行环境不可用。")
        return withContext(Dispatchers.IO) {
            gate.withLock {
                val runtime = selected(context, origin.id) ?: error("Claude 会话所属运行环境不可用。")
                check(bindings[id]?.runtime?.id?.let { it == runtime.id } != false) { "Claude 原运行环境未清理。" }
                check(localEnabled(context)) { "Claude Rust 运行环境不可用。" }
                val host = LocalServerManager.ensureRustHost(context)
                checkProfile()
                check(LocalServerManager.isCurrentRustHost(host))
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
                checkProfile()
                bindClaimedLocked(context, runtime, host, id, options, trustedTeamMcpConfig)
                true
            }
        }
    }

    private fun claimLocked(context: Context, runtime: RuntimeEnvironment, host: RustLocalBridge.Session, id: String): Boolean {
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

    fun chatBinding(id: String): RustClaudeSessionBinding? {
        if (!ownsChat(id)) return null
        return checkNotNull(bindings[id]) { "Rust Claude binding not confirmed; explicit recovery required." }
            .also { check(it.isCurrent()) { "Rust Claude binding changed; explicit recovery required." } }
    }

    private fun bindClaimedLocked(context: Context, runtime: RuntimeEnvironment, host: RustLocalBridge.Session, id: String, options: JSONObject, trustedTeamMcpConfig: JSONObject?): RustClaudeSessionBinding {
        check(marker(context, id, runtime)?.isDirectory == true)
        check(LocalServerManager.isCurrentRustHost(host))
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        val use = linux?.let { LinuxEnvironmentLease.use(context, it.distro) }
        try {
        val home = hostHome(context, runtime)
        val cwd = guestPath(context, runtime, options.optString("cwd").ifBlank { runtime.projectsPath })
        val directory = hostPath(context, runtime, cwd)
        require(directory.isDirectory && directory.canExecute())
        val config = claudeConfigDir(context, runtime)
        val guestConfig = guestClaudeConfigDir(context, runtime)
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
        val plan = if (linux != null) RustClaudeLinux.launch(context, linux, cwd)
        else RustClaudeLinux.protocolPlan(runtime.buildLaunchPlan(RuntimeLaunchRequest(
            listOf(termuxClaudeExecutable(context)), directory.absolutePath)))
        plan.optJSONObject("env")?.let { env ->
            env.put("CLAUDE_CONFIG_DIR", guestConfig)
            env.put(
                "AGCLIO_LOCAL_CLI_SANDBOX",
                if (LocalCliSandboxPrefs.isEnabled(context, LocalCliSandboxAgent.CLAUDE)) "1" else "0"
            )
            // Claude Code v2.1.268+ disables TaskCreate/TaskUpdate/TodoWrite by default on newer/custom models.
            if (!env.has("CLAUDE_CODE_ENABLE_TODO_TOOLS")) {
                env.put("CLAUDE_CODE_ENABLE_TODO_TOOLS", "1")
            }
            if (!env.has("NODE_COMPILE_CACHE")) {
                env.put("NODE_COMPILE_CACHE", AgentPersistentStorage.guestClaudeNodeCompileCacheDir(context, runtime))
            }
        }
        val guestHome = if (linux != null) runtime.homePath else home.absolutePath
        plan.put("resume", nativeFile.isFile).put("transcript_dir", transcriptDir.absolutePath)
            .put("provider_config", JSONObject().put("host_config", config.absolutePath).put("guest_config", guestConfig))
        val attachmentDir = directDir(File(home, ".agclio/claude-attachments/$id"))
        plan.put("attachments", JSONObject().put("host_dir", attachmentDir.absolutePath).put("guest_dir", "$guestHome/.agclio/claude-attachments/$id"))
        val shared = listOf(guestPath(context, runtime, runtime.projectsPath), "$guestHome/.agclio/uploads", "$guestHome/.agclio/memory").distinct()
        shared.forEach { directDir(hostPath(context, runtime, it)) }
        plan.put("shared_dirs", JSONArray(shared))
        for (key in listOf("model", "effort", "thinking", "system_prompt", "setting_sources")) {
            options.optString(key).takeIf { it.isNotBlank() && !(key in setOf("model", "effort") && it == "default") }
                ?.let { plan.put(key, it) }
        }
        trustedTeamMcpConfig?.let { plan.put("mcp_config", it) }
        options.optJSONArray("disallowed_tools")?.takeIf { it.length() > 0 }?.let { plan.put("disallowed_tools", it) }
        if (options.optBoolean("disable_slash_commands", false)) {
            plan.put("disable_slash_commands", true)
        }
        // Preserve the user's explicit intent; Rust resolves a missing native
        // default against its existing authenticated settings reader.
        options.optString("permissionMode").ifBlank { options.optString("permission_mode") }
            .takeIf(String::isNotBlank)?.let { plan.put("permissionMode", it) }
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
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) =
        stopForRuntime(previousRuntime?.id) { AuthPreferences.currentRemoteMode }

    internal suspend fun stopForRuntime(runtimeId: String?, shouldStop: () -> Boolean = { true }) = withContext(Dispatchers.IO) {
        runCatching {
            gate.withLock {
                if (!shouldStop()) return@withLock
                val staleIds = bindings.entries
                    .filter { runtimeId == null || it.value.runtime.id == runtimeId }
                    .map { it.key to it.value }
                val host = LocalServerManager.localHostForCleanup()
                if (host != null) {
                    nativeLogin?.takeIf { it.hostGeneration == host.generation &&
                        (runtimeId == null || it.runtimeId == runtimeId) }?.let { login ->
                        runCatching {
                            val path = "/api/local/claude/control/login/" + login.id
                            if (host.call(path).optJSONObject("login")?.optString("state") == "pending")
                                host.call(path + "/cancel", JSONObject())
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
            check(marker(context, id, runtime) != null) { "Claude 会话不可用。" }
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
            val catalog = checkNotNull(manageResult("history-list", targetRuntimeId = runtime.id) { it })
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
    suspend fun manage(operation: String, cwd: String? = null, args: JSONObject = JSONObject(), targetRuntimeId: String? = null, expectedProfile: String? = null): String? =
        manageResult(operation, cwd, args, targetRuntimeId, expectedProfile, JSONObject::toString)

    private suspend fun <T> manageResult(
        operation: String,
        cwd: String? = null,
        args: JSONObject = JSONObject(),
        targetRuntimeId: String? = null,
        expectedProfile: String? = null,
        resultOf: (JSONObject) -> T,
    ): T? =
        withContext(Dispatchers.IO) {
            val context = app ?: return@withContext null
            if (AuthPreferences.isRemoteEndpoint()) return@withContext null
            val profile = AgentPersistentStorage.configuredProfile(context)
            check(expectedProfile == null || expectedProfile == profile) { "Claude storage profile changed; refresh." }
            fun checkProfile() = check(AgentPersistentStorage.configuredProfile(context) == profile) { "Claude storage profile changed; refresh." }
            val sessionOperation = operation in setOf("offline-history", "rename", "delete", "fork", "rewind", "archive")
            val origin = if (sessionOperation) sessionRuntime(context, args.getString("id"))
                ?: error("Claude 会话所属运行环境尚未确认，请刷新会话列表。")
                else selected(context, targetRuntimeId) ?: error("Claude 运行环境不可用。")
            check(targetRuntimeId == null || targetRuntimeId == origin.id) { "Claude session runtime changed; refresh." }
            gate.withLock {
                checkProfile()
                val runtime = selected(context, origin.id) ?: error("Claude 运行环境不可用。")
                check(selected(context, runtime.id)?.identity == runtime.identity) { "Claude 运行环境不可用。" }
                val linux = runtime as? RuntimeEnvironment.IndependentLinux
                val use = linux?.let { LinuxEnvironmentLease.use(context, it.distro) }
                try {
                val host = LocalServerManager.ensureRustHost(context)
                check(LocalServerManager.isCurrentRustHost(host))
                val home = hostHome(context, runtime)
                checkProfile()
                val config = claudeConfigDir(context, runtime, profile)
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
                    if (linux != null) return RustClaudeLinux.launch(context, linux,
                        guestPath(context, runtime, cwd?.takeIf { it.isNotBlank() } ?: runtime.homePath), profile)
                    return RustClaudeLinux.protocolPlan(runtime.buildLaunchPlan(RuntimeLaunchRequest(
                        listOf(termuxClaudeExecutable(context)), dir.absolutePath,
                        AgentPersistentStorage.guestAgentEnvironment(context, runtime, profile), storageProfile = profile)))
                }
                fun control(path: String, timeout: Long, wrap: (JSONObject) -> JSONObject = { it }): JSONObject {
                    checkProfile()
                    val launch = plan()
                    checkProfile()
                    return RustClaudeLinux.management(context, runtime, host, launch) { native ->
                        host.call(path, wrap(native), timeout)
                    }
                }
                fun remember(key: String, value: JSONObject): JSONObject =
                    value.also { revisions[profile + ":" + runtime.identity.id + ":" + key] = host.generation to it }
                fun prior(key: String): JSONObject = revisions[profile + ":" + runtime.identity.id + ":" + key]?.takeIf { it.first == host.generation }?.second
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
                                nativeLogin = LoginOwner(id, host.generation, runtime.identity.id, profile)
                            }
                    }
                    "login-state", "login-code", "login-cancel" -> {
                        val id = args.getString("id")
                        require(id.toLongOrNull()?.let { it > 0 } == true)
                        check(nativeLogin == LoginOwner(id, host.generation, runtime.identity.id, profile)) { "Claude 登录会话已失效，请重新登录。" }
                        val path = "/api/local/claude/control/login/" + id
                        when (operation) {
                            "login-state" -> host.call(path)
                            "login-code" -> host.call(path + "/code", JSONObject().put("code", args.getString("code")), 70)
                            else -> host.call(path + "/cancel", JSONObject()).also { nativeLogin = null }
                        }
                    }
                    "logout" -> {
                        nativeLogin?.takeIf { it.hostGeneration == host.generation &&
                            (it.runtimeId != runtime.id || it.profile != profile) }?.let { other ->
                            val state = host.call("/api/local/claude/control/login/" + other.id)
                                .getJSONObject("login").getString("state")
                            check(state != "pending") { "Another Claude profile has a pending login." }
                            nativeLogin = null
                        }
                        control("/api/local/claude/control/logout", 40)
                    }
                    "sandbox" -> JSONObject().put("success", true)
                        .put("enabled", false).put("available", false).put("verified", false)
                        .put("reason", "Android 本地运行使用应用权限边界，不启动 CLI 嵌套沙箱。")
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
                    "save-chat-default" -> host.call("/api/local/claude/control/settings/patch", configBody
                        .put("expected_revision", prior("settings").getString("revision"))
                        .put("chat_default", args.getJSONObject("chat_default"))).also { remember("settings", it) }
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
                        val managedConfigDir = guestClaudeConfigDir(context, runtime)
                        val configuredDir = environment["CLAUDE_CONFIG_DIR"]
                        check((configuredDir.isNullOrBlank() || configuredDir == managedConfigDir) && environment["CLAUDE_CODE_PROJECT_DIR_NAME"].isNullOrBlank()) {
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
                        // Only write changes to the catalog observations. Claimed
                        // ownership is independent and remains untouched.
                        val old = prefs.all.filterKeys { it.startsWith("listed:") }
                        val listed = (0 until rows.length()).mapTo(HashSet()) {
                            "listed:${rows.getJSONObject(it).getString("id")}"
                        }
                        val removed = old.keys - listed
                        val added = listed.filter { old[it] != true }
                        if (removed.isNotEmpty() || added.isNotEmpty()) {
                            val edit = prefs.edit()
                            removed.forEach { edit.remove(it) }
                            added.forEach { edit.putBoolean(it, true) }
                            check(edit.commit())
                        }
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
                checkProfile()
                resultOf(result)
                } finally { use?.close() }
            }
        }

    /**
     * Null means the legacy route is still the selected owner. Once a Rust
     * read has been selected, transport errors are propagated, never silently
     * retried on Go. All calls use the authenticated current host.
     */
    suspend fun read(operation: String, cwd: String? = null, sessionId: String? = null,
        targetRuntimeId: String? = null, expectedProfile: String? = null): String? = withContext(Dispatchers.IO) {
        require(operation in setOf("status", "info", "usage", "mcp", "settings"))
        val context = app ?: return@withContext null
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        val profile = AgentPersistentStorage.configuredProfile(context)
        check(expectedProfile == null || expectedProfile == profile) { "Claude storage profile changed; refresh." }
        val origin = if (sessionId != null) sessionRuntime(context, sessionId)
            ?: error("Claude 会话所属运行环境尚未确认，请刷新会话列表。")
            else selected(context, targetRuntimeId) ?: return@withContext null
        check(targetRuntimeId == null || origin.id == targetRuntimeId) {
            "Claude 会话归属与指定运行环境不一致。"
        }
        controlGate.withLock {
            val runtime = selected(context, origin.id) ?: error("Claude 运行环境不可用。")
            fun stillRuntime(): Boolean =
                AgentPersistentStorage.configuredProfile(context) == profile && selected(context, if (sessionId != null || targetRuntimeId != null) origin.id else null)?.identity == runtime.identity
            check(stillRuntime())
            suspend fun scopedArgv(argv: List<String>, timeoutSeconds: Long,
                workingDir: String = runtime.homePath, environment: Map<String, String> = emptyMap()): LocalCommandResult {
                check(stillRuntime())
                val started = System.nanoTime()
                val execution = runtime.start(RuntimeLaunchRequest(argv, workingDir, environment,
                    redirectErrorStream = true, storageProfile = profile))
                return collectRuntimeCommand(execution, started, timeoutSeconds, trimOutput = true) {}
            }
            if (runtime is RuntimeEnvironment.IndependentLinux) {
                if (operation != "status") {
                    val use = LinuxEnvironmentLease.use(context, runtime.distro)
                    try {
                        val host = LocalServerManager.ensureRustHost(context)
                        val config = claudeConfigDir(context, runtime, profile)
                        check(config.isDirectory || config.mkdirs())
                        check(config.canonicalFile == config.absoluteFile)
                        if (operation == "settings") {
                            val result = host.call("/api/local/claude/control/settings/read", JSONObject().put("config_dir", config.absolutePath))
                            check(stillRuntime() && LocalServerManager.isCurrentRustHost(host))
                            return@withLock result.toString()
                        }
                        val guestCwd = guestPath(context, runtime, cwd?.takeIf { it.isNotBlank() } ?: runtime.homePath)
                        val plan = RustClaudeLinux.launch(context, runtime, guestCwd, profile)
                        check(stillRuntime() && LocalServerManager.isCurrentRustHost(host))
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
                    check(stillRuntime())
                    return@withLock JSONObject().put("success", true).put("installed", false).toString()
                }
                val (version, auth) = coroutineScope {
                    val versionDeferred = async { scopedArgv(listOf(executable, "--version"), timeoutSeconds = 15) }
                    val authDeferred = async { scopedArgv(listOf(executable, "auth", "status"), timeoutSeconds = 20) }
                    versionDeferred.await() to authDeferred.await()
                }
                check(version.exitCode == 0) { "Claude version probe failed." }
                check(auth.exitCode in setOf(0, 1)) { "Claude authentication status failed." }
                check(stillRuntime())
                return@withLock JSONObject().put("success", true).put("installed", true)
                    .put("version", version.output.trim()).put("bin_path", executable).put("auth", JSONObject(auth.output)).toString()
            }
            val home = File(runtime.homePath).canonicalFile
            val host = LocalServerManager.ensureRustHost(context)
            fun stillSelected() {
                check(stillRuntime() &&
                    LocalServerManager.isCurrentRustHost(host)) { "Claude runtime or host changed; refresh." }
            }
            stillSelected()
            val config = claudeConfigDir(context, runtime, profile)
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
            val environment = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults() +
                AgentPersistentStorage.guestAgentEnvironment(context, runtime, profile)
            val executable = try {
                TermuxProcessEnvironment.resolveStdioExecutable(context, configured, directory, environment)
            } catch (e: java.io.IOException) {
                if (operation != "status") throw e
                stillSelected()
                return@withLock JSONObject().put("success", true).put("installed", false)
                    .put("error", "Claude executable not found in the selected runtime.").toString()
            }
            val result = if (operation == "status") {
                val (version, auth) = coroutineScope {
                    val versionDeferred = async {
                        scopedArgv(listOf(executable.absolutePath, "--version"),
                            timeoutSeconds = 15, workingDir = directory.absolutePath, environment = environment)
                    }
                    val authDeferred = async {
                        scopedArgv(listOf(executable.absolutePath, "auth", "status"),
                            timeoutSeconds = 20, workingDir = directory.absolutePath, environment = environment)
                    }
                    versionDeferred.await() to authDeferred.await()
                }
                check(version.exitCode == 0 && version.output.trim().length in 1..512) { "Claude version probe failed." }
                check(auth.exitCode in setOf(0, 1)) { "Claude authentication status failed." }
                JSONObject().put("success", true).put("installed", true)
                    .put("version", version.output.trim()).put("auth", JSONObject(auth.output))
                    .put("bin_path", executable.absolutePath)
            } else {
                val plan = RustClaudeLinux.protocolPlan(runtime.buildLaunchPlan(RuntimeLaunchRequest(
                    listOf(executable.absolutePath), directory.absolutePath, environment, storageProfile = profile)))
                stillSelected()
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
