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

    private fun selected(context: Context): RuntimeEnvironment? {
        if (AuthPreferences.isRemoteEndpoint() || !RustLocalBridge.packaged(context)) return null
        if (AgentPreferences.hasChosenSync(context) &&
            AgentKind.CLAUDE !in AgentPreferences.enabledSync(context)) return null
        val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(context))
        if (runtime !is RuntimeEnvironment.Termux && runtime !is RuntimeEnvironment.IndependentLinux) return null
        return runtime.takeIf { it.isInstalled && it.supportsStdio }
    }

    internal fun bindingSelected(context: Context, identity: RuntimeEnvironmentIdentity): Boolean =
        selected(context)?.identity == identity

    private fun termuxClaudeExecutable(context: Context): String {
        val prefs = AuthPreferences.getInstance(context)
        val configured = prefs.getClaudeBinaryPathSync().trim()
            .ifBlank { prefs.getDefaultClaudeBinaryPath() }
        val home = LocalEnvironmentManager.getHomeDir(context)
        if (configured == prefs.getDefaultClaudeBinaryPath()) {
            val selected = SharedTools.configuredCliVersion(context, "claude")
            if (selected != null && SharedTools.portableClaudeBinary(context)?.parentFile?.name != selected)
                throw java.io.IOException("Selected Claude component is unavailable in Termux")
            // The component installer publishes the release, not the Termux
            // launcher. Prepare the existing wrapper without starting Go.
            check(LocalEnvironmentManager.ensureGlibcEnvironment(context)) {
                "Claude 需要可用的 Termux glibc 运行环境。"
            }
            LocalEnvironmentManager.ensureClaudeWrapper(context)
            val wrapper = LocalEnvironmentManager.getClaudeWrapperFile(context)
            if (!wrapper.isFile || !wrapper.canExecute())
                throw java.io.IOException("Claude Termux launcher is unavailable")
            return wrapper.absolutePath
        }
        // Direct argv resolution does not perform shell HOME expansion.
        return if (configured.startsWith("~/")) File(home, configured.removePrefix("~/")).absolutePath
            else configured
    }

    data class TerminalTarget(val runtime: RuntimeEnvironment, val executable: String)

    /** Resolve the native TUI with the same environment and executable policy as Claude stdio. */
    suspend fun terminalTarget(context: Context, workingDir: String?): TerminalTarget =
        withContext(Dispatchers.IO) {
            val runtime = checkNotNull(selected(context)) { "Claude runtime is unavailable." }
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

    private fun retired(context: Context): Boolean = selected(context) != null &&
        ownerPrefs(context).getBoolean("manager_retired_v1", false)

    fun routesNativeChat(id: String): Boolean = ownsChat(id) || app?.let(::retired) == true

    private fun marker(context: Context, id: String): File? {
        if (!id.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))) return null
        if (AuthPreferences.isRemoteEndpoint()) return null
        val runtime = RuntimeEnvironments.current(context)
        if (runtime !is RuntimeEnvironment.Termux && runtime !is RuntimeEnvironment.IndependentLinux) return null
        return File(hostHome(context, runtime), ".claude/agclio-rust-owned-v1/${id.lowercase()}")
    }

    /** A durable claimed chat cannot fall back to Go after process death. */
    fun ownsChat(id: String): Boolean {
        val context = app ?: return false
        val path = marker(context, id) ?: return false
        return ownerPrefs(context).contains(id) || path.exists()
    }

    private fun ownerPrefs(context: Context): android.content.SharedPreferences {
        val runtime = RuntimeEnvironments.current(context)
        val suffix = if (runtime is RuntimeEnvironment.IndependentLinux) "_" + runtime.distro.container else ""
        return context.getSharedPreferences("claude_rust_session_owners_v1" + suffix, Context.MODE_PRIVATE)
    }

    private fun retiredHosts(context: Context) =
        context.getSharedPreferences("claude_rust_clean_hosts_v1", Context.MODE_PRIVATE)

    private fun recordKey(id: String) = "runtime_record:$id"

    private fun publishRecord(context: Context, id: String, generation: String, executionId: String) {
        val prefs = ownerPrefs(context)
        check(prefs.getString(id, null) == generation)
        check(prefs.edit().putString(recordKey(id), "$generation:$executionId").commit())
    }

    private fun recordCleanupConfirmed(context: Context, id: String, generation: String): Boolean {
        val entry = ownerPrefs(context).getString(recordKey(id), null) ?: return false
        if (!entry.startsWith("$generation:")) return false
        val record = entry.substringAfter(':')
        if (!record.matches(Regex("[0-9a-f]{32}"))) return false
        return runCatching {
            val snapshot = RustTerminalRuntime.inspectStdio(context, record) ?: return@runCatching false
            snapshot.confirmsCleanup(record, snapshot.exitCode, true)
        }.getOrDefault(false)
    }

    private fun priorCleanupConfirmed(context: Context, id: String, generation: String?): Boolean =
        generation != null && (retiredHosts(context).getBoolean(generation, false) ||
            recordCleanupConfirmed(context, id, generation))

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
        check(ownsChat(id) || acceptsNewChats(context)) { "Claude Rust 运行环境不可用。" }
        return withContext(Dispatchers.IO) {
            gate.withLock {
                check(selected(context) != null) { "Claude Rust 运行环境已变化。" }
                check(managerRetiredLocked(context)) { "Claude 旧管理器尚未完成退役。" }
                val host = LocalServerManager.ensureRustHost(context)
                check("claude-stream-preview" in host.capabilities && LocalServerManager.isCurrentRustHost(host))
                val prefs = ownerPrefs(context)
                if (ownsChat(id)) {
                    check(selected(context) != null) { "Rust Claude 会话需要原运行环境。" }
                    val previous = prefs.getString(id, null)
                    if (previous != host.generation) {
                        check(priorCleanupConfirmed(context, id, previous) &&
                            marker(context, id)?.isDirectory == true) {
                            "Claude 原 Host 清理未确认；未重新发送消息。"
                        }
                        bindings.remove(id)
                        check(prefs.edit().putString(id, host.generation).remove(recordKey(id)).commit())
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
                        // A failed bind may have launched a supervisor before publishing its binding.
                        // Do not replace that execution record without cleanup evidence.
                        if (prefs.contains(recordKey(id))) check(recordCleanupConfirmed(context, id, host.generation)) {
                            "Claude 上次执行清理未确认；未重新发送消息。"
                        }
                        bindings.remove(id)
                    }
                } else {
                    claimLocked(context, host, id)
                }
                check(marker(context, id)?.isDirectory == true) { "Rust 所有权标记未确认。" }
                check(LocalServerManager.isCurrentRustHost(host) && selected(context) != null)
                bindClaimedLocked(context, host, id, options)
                true
            }
        }
    }

    private fun standaloneRetired(context: Context, runtime: RuntimeEnvironment): Boolean {
        val port = java.net.URI(AuthPreferences.currentBridgeHttpUrl).port
        return selected(context)?.identity == runtime.identity &&
            when (runtime) {
                is RuntimeEnvironment.Termux -> LocalServerManager.standaloneTermuxWithoutLegacy(context, port)
                is RuntimeEnvironment.IndependentLinux -> LocalServerManager.standaloneLinuxWithoutLegacy(context, port)
                else -> false
            }
    }

    /** Check the retired Bridge and its former stream-json writers before
     * adopting existing native history. The Linux use lease also excludes
     * unfinished guest execution tickets and concurrent maintenance. */
    private fun admitStandaloneWithoutGo(context: Context): Boolean {
        val runtime = selected(context) ?: return false
        fun stillRetired(): Boolean = standaloneRetired(context, runtime)
        if (!stillRetired()) return false
        val lease = if (runtime is RuntimeEnvironment.IndependentLinux) {
            try { LinuxEnvironmentLease.use(context, runtime.distro) }
            catch (_: Exception) { return false }
        } else null
        try {
            if (!claudeWritersAbsent() || !stillRetired()) return false
            check(ownerPrefs(context).edit().putBoolean("manager_retired_v1", true).commit())
            return true
        } finally { lease?.close() }
    }

    private fun claudeWritersAbsent(): Boolean {
        if (File("/proc").listFiles() == null) return false
        return AppRuntimeProcesses.list().none { process ->
            val title = process.title()
            if (title == null) return@none AppRuntimeProcesses.find(process.pid) != null
            val args = title.split('\u0000')
            val bridge = args.any { it.substringAfterLast('/') == "agy_ide_bridge" }
            fun stream(flag: String): Boolean = args.any { it == "$flag=stream-json" } ||
                args.zipWithNext().any { (key, value) -> key == flag && value == "stream-json" }
            bridge || stream("--input-format") && stream("--output-format")
        }
    }

    private fun managerRetiredLocked(context: Context): Boolean {
        val runtime = selected(context) ?: return false
        // A durable claim does not authorize a reappearing compatibility writer.
        return if (retired(context)) standaloneRetired(context, runtime)
            else admitStandaloneWithoutGo(context)
    }

    suspend fun nativeManagerRetired(): Boolean = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext false
        if (selected(context) == null) return@withContext false
        gate.withLock {
            if (selected(context) == null) return@withLock false
            managerRetiredLocked(context)
        }
    }

    private fun claimRetired(context: Context, host: RustLocalBridge.Session, id: String): Boolean {
        check(retired(context))
        val runtime = checkNotNull(selected(context))
        val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let { LinuxEnvironmentLease.use(context, it.distro) }
        try {
        val marker = checkNotNull(marker(context, id))
        check(id == id.lowercase())
        val parent = checkNotNull(marker.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        check(parent.canonicalFile == parent.absoluteFile)
        check(!marker.exists()) { "Claude session already has an ownership marker." }
        check(ownerPrefs(context).edit().putString(id, host.generation).commit())
        java.nio.file.Files.createDirectory(marker.toPath())
        android.system.Os.chmod(marker.absolutePath, 448)
        syncDirectory(parent.toPath())
        return true
        } finally { lease?.close() }
    }

    private fun claimLocked(context: Context, host: RustLocalBridge.Session, id: String): Boolean {
        check(managerRetiredLocked(context)) { "Claude 旧管理器尚未完成退役，不能启动本地会话。" }
        return claimRetired(context, host, id)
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
            publishRecord(context, id, host.generation, it)
        }
        val generation = state.getLong("generation")
        check(generation > 0 && LocalServerManager.isCurrentRustHost(host))
        return RustClaudeSessionBinding(context, host, id, generation, runtime.identity, state.getLong("bufferStartSeq"))
            .also { bindings[id] = it }
        } finally { use?.close() }
    }

    internal suspend fun applyRuntimeSelection(apply: suspend () -> Unit) = withContext(Dispatchers.IO) {
        gate.withLock {
            val context = app
            // Stop the actual host inventory, not only UI-attached bindings.
            // A missing/retired host cannot prove cleanup of an old generation.
            if (context != null && LocalServerManager.rustHostConnection().generation != null) {
                val host = LocalServerManager.ensureRustHost(context)
                if ("claude-stream-preview" in host.capabilities) {
                    nativeLogin?.takeIf { it.second == host.generation }?.let { login ->
                        val path = "/api/local/claude/control/login/" + login.first
                        if (host.call(path).optJSONObject("login")?.optString("state") == "pending")
                            host.call(path + "/cancel", JSONObject())
                    }
                    nativeLogin = null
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

    suspend fun stopIdleOrBound(id: String, restart: Boolean): String = withContext(Dispatchers.IO) {
        val context = checkNotNull(app)
        gate.withLock {
            check(routesNativeChat(id) && selected(context) != null)
            val host = LocalServerManager.ensureRustHost(context)
            val previous = ownerPrefs(context).getString(id, null)
            if (ownsChat(id)) check(previous == host.generation || priorCleanupConfirmed(context, id, previous)) {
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
            val runtime = checkNotNull(selected(context))
            check(marker(context, id) != null && managerRetiredLocked(context)) {
                "Claude 会话或本地管理器不可用。"
            }
            val host = LocalServerManager.ensureRustHost(context)
            val prefs = ownerPrefs(context)
            val previous = prefs.getString(id, null)
            if (ownsChat(id)) check(previous == host.generation ||
                priorCleanupConfirmed(context, id, previous)) {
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
                check(recordCleanupConfirmed(context, id, host.generation)) {
                    "Claude 上次执行清理未确认。"
                }
            }
            check(selected(context)?.identity == runtime.identity &&
                LocalServerManager.isCurrentRustHost(host)) { "Claude 运行环境已切换。" }
            bindings.remove(id)
            Unit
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
     * Existing management pages use the existing Rust control/storage routes.
     * Null means the local Rust runtime is not selected, never a failed write.
     */
    suspend fun manage(operation: String, cwd: String? = null, args: JSONObject = JSONObject()): String? =
        withContext(Dispatchers.IO) {
            val context = app ?: return@withContext null
            if (selected(context) == null) return@withContext null
            gate.withLock {
                val runtime = selected(context) ?: return@withLock null
                // Fresh guest admission may require an exclusive maintenance
                // lease; establish it before taking this operation's use lease.
                if (operation in setOf("rename", "delete", "fork", "rewind", "archive") &&
                    (!ownsChat(args.getString("id")) || operation == "fork")) {
                    check(managerRetiredLocked(context)) { "Claude 旧管理器尚未完成退役，不能修改历史。" }
                }
                check(selected(context)?.identity == runtime.identity) { "Claude 运行环境已切换。" }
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
                    "history-list" -> host.call("/api/local/claude/history/list", configBody)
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
                        if (!ownsChat(id)) check(claimLocked(context, host, id)) { "Claude session ownership unavailable." }
                        check(marker(context, id)?.isDirectory == true)
                        val previous = ownerPrefs(context).getString(id, null)
                        check(previous == host.generation || priorCleanupConfirmed(context, id, previous)) {
                            "Claude 原 Host 清理未确认，无法修改历史。"
                        }
                        val body = JSONObject().put("config_dir", config.absolutePath).put("session", id)
                        for (key in listOf("title", "before", "new_id")) if (args.has(key)) body.put(key, args.getString(key))
                        if (operation == "fork") {
                            val destination = args.getString("new_id")
                            check(!ownsChat(destination) && claimLocked(context, host, destination)) {
                                "Claude 分叉目标所有权交接失败。"
                            }
                        }
                        host.call("/api/local/claude/history/mutate/$operation", body, 30).also {
                            if (operation == "rewind" || operation == "delete") bindings.remove(id)
                        }
                    }
                    "archive" -> {
                        val id = args.getString("id")
                        if (!ownsChat(id)) check(claimLocked(context, host, id)) { "Claude session ownership unavailable." }
                        val catalog = host.call("/api/local/claude/history/list", configBody)
                        val body = historyRequest(catalog, args.getString("id"))
                        require(!body.has("agent"))
                        host.call("/api/local/claude/history/archive", body.put("archived", args.getBoolean("archived"))
                            .put("expected_revision", catalog.getString("archiveRevision")))
                    }
                    else -> error("Unknown Claude management operation")
                }
                check(LocalServerManager.isCurrentRustHost(host) && selected(context)?.identity == runtime.identity)
                result.toString()
                } finally { use?.close() }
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
                        check(selected(context)?.identity == runtime.identity && LocalServerManager.isCurrentRustHost(host))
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
                check(selected(context)?.identity == runtime.identity)
                return@withLock JSONObject().put("success", true).put("installed", true)
                    .put("version", version.output.trim()).put("bin_path", executable).put("auth", JSONObject(auth.output)).toString()
            }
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
