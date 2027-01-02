package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONObject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow

/** Launch AGY Hub in the selected runtime using the Rust host. */
internal object RustAgyHubRuntime {

    class Plan(
        val environment: RuntimeEnvironment,
        val argv: List<String>,
        val cwd: File,
        val accountHome: File,
        val profile: String,
        val env: Map<String, String>,
        val port: Int,
        val framedToken: String,
        val ticket: RuntimeEnvironments.SupervisedTicket? = null,
        val guestSource: File? = null,
        val guestDestination: File? = null,
        val imageArgIndex: Int = 0,
        val componentVersion: String? = null,
        val cliPath: String = "",
        val executor: String = "",
        val cliResolveMs: Long = 0L,
    ) {
        val runtime: RuntimeEnvironmentIdentity get() = environment.identity
        val runtimeLabel: String get() = when (val rt = environment) {
            is RuntimeEnvironment.Termux -> "Termux"
            is RuntimeEnvironment.IndependentLinux -> "${rt.distro.title} (${executor.ifBlank { "linux" }})"
            is RuntimeEnvironment.Native -> "Android Native"
        }

        fun abandon() { ticket?.close() }

        fun finishFromRecord() { ticket?.finishFromRecord() }

        fun observe(status: JSONObject) {
            when (status.optString("phase")) {
                "failed" -> ticket?.close()
                "stopped" -> ticket?.finish(143)
                "exited" -> ticket?.finish(status.getInt("exitCode"))
            }
        }
    }

    class Binding(
        val session: RustLocalBridge.Session,
        val generation: Long,
        val plan: Plan,
        val bindMetrics: RustLocalBridge.AgyHubBindResult,
    ) {
        val port: Int get() = bindMetrics.port
        @Volatile var lsVersion: String? = null
            private set
        fun selectionMatches(context: Context): Boolean {
            return !AuthPreferences.isRemoteEndpoint() &&
                runCatching { AgentPersistentStorage.configuredProfile(context) == plan.profile }.getOrDefault(false) &&
                AuthPreferences.currentFramedHeader == AuthPreferences.buildFramedHeader(plan.framedToken) &&
                com.agclio.domain.model.AgentKind.AGY in com.agclio.data.agent.AgentPreferences.enabledSync(context)
        }

        /** Read the native RPC observation scoped to this Rust binding. */
        fun verifyRpc(includeAccountIdentity: Boolean = true, observation: JSONObject? = null): LocalServerManager.AgyHubRpcBinding? {
            val expectedHeader = AuthPreferences.buildFramedHeader(plan.framedToken)
            if (AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != expectedHeader) return null
            val observed = observation ?: probe(includeAccountIdentity)
            val phase = observed.optString("phase")
            val observedPort = observed.optInt("port", port)
            if ((phase.isNotEmpty() && phase != "starting") || observedPort != port) return null
            val candidate = observed.optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
            if (!observed.optBoolean("rpcReady")) return null
            if (!session.isAlive || AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != expectedHeader) return null
            observed.optString("lsVersion").takeIf {
                !observed.isNull("lsVersion") && it.isNotBlank()
            }?.let { lsVersion = it }
            return LocalServerManager.AgyHubRpcBinding(session.generation, generation,
                port, expectedHeader, candidate, observed.opt("loggedIn") as? Boolean,
                observed.opt("accountIdentity") as? String, plan.runtime.id,
                observed.optJSONArray("grantedScopes")?.let { scopes ->
                    (0 until scopes.length()).mapNotNull { scopes.opt(it) as? String }
                }.orEmpty())
        }

        fun status(): JSONObject = session.agyHubStatus(plan.runtime.id).also {
            check(it.optLong("generation", -1L) == generation) { "Hub binding changed" }
            plan.observe(it)
        }
        fun probe(includeAccountIdentity: Boolean): JSONObject =
            session.agyHubRequest(plan.runtime.id, "probe", generation, includeAccountIdentity).also { plan.observe(it) }
        fun observations() = callbackFlow<JSONObject> {
            val socket = RustLocalBridge.localWsClient.newWebSocket(
                session.agyHubWatchRequest(plan.runtime.id, generation),
                object : okhttp3.WebSocketListener() {
                    override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                        val observation = runCatching { JSONObject(text) }.getOrNull() ?: return
                        if (observation.optLong("generation", -1L) == generation) {
                            trySend(observation)
                        }
                    }
                    override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        channel.close(reason.takeIf { it.isNotBlank() }?.let { java.io.IOException(it) })
                    }
                    override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                        channel.close(reason.takeIf { it.isNotBlank() }?.let { java.io.IOException(it) })
                    }
                    override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                        channel.close(java.io.IOException(t.message ?: "Hub observation disconnected", t))
                    }
                }
            )
            awaitClose { socket.close(1000, null) }
        }.buffer(Channel.CONFLATED)

        fun stop() = session.agyHubRequest(plan.runtime.id, "stop", generation).also {
            plan.observe(it)
            check(it.optString("phase") in setOf("stopped", "exited")) { "Hub stop not confirmed" }
        }
    }

    fun ownerDirectory(context: Context): File {
        val directory = File(context.filesDir.canonicalFile, "agy-hub-preview")
        if (!directory.exists()) {
            try {
                Files.createDirectory(directory.toPath(),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        check(directory.isDirectory && directory.canonicalFile == directory)
        return directory
    }

    // The CLI component belongs to the selected execution environment, not
    // to the legacy Go bridge executable or its installation status.
    fun cliName(context: Context, runtime: RuntimeEnvironment): String = when (runtime) {
        is RuntimeEnvironment.Termux -> AuthPreferences.getInstance(context).getAgyBinaryPathSync().trim()
            .ifBlank { AuthPreferences.DEFAULT_AGY_BINARY_PATH }.let { configured ->
                if (configured == AuthPreferences.DEFAULT_AGY_BINARY_PATH || configured == "agy")
                    RuntimeEnvironments.resolveManagedCli(runtime, "agy") ?: configured
                else configured
            }
        is RuntimeEnvironment.IndependentLinux -> "agy"
        else -> error("Unsupported Rust Hub execution environment")
    }

    private fun executableWithElf(runtime: RuntimeEnvironment, name: String): Pair<File, RuntimeElf?> {
        check(runtime is RuntimeEnvironment.Termux && runtime.isInstalled) {
            "Hub preview requires the installed Termux runtime"
        }
        val configured = name.ifBlank { "agy" }
        val expanded = if (configured.startsWith("~/")) File(runtime.homePath, configured.removePrefix("~/")).path
            else configured
        val source = File(runtime.resolveExecutable(expanded, runtime.homePath)).canonicalFile
        val elf = runCatching { RuntimeElf.read(source) }.getOrNull()
        return source to elf
    }

    fun executable(runtime: RuntimeEnvironment, name: String): File =
        executableWithElf(runtime, name).first

    /** Resolve the CLI in the selected environment. Rust prepares the Hub image. */
    fun plan(context: Context, runtime: RuntimeEnvironment, name: String, port: Int, freshCliView: Boolean = false): Plan {
        require(port in 1..65535)
        val profile = AgentPersistentStorage.configuredProfile(context)
        if (runtime is RuntimeEnvironment.IndependentLinux) return linuxPlan(context, runtime, name, port, profile, freshCliView)
        check(runtime is RuntimeEnvironment.Termux)
        check(profile == AgentPersistentStorage.DEFAULT_PROFILE) { "Termux AGY Hub uses the default profile" }
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        try {
            val resolveStart = SystemClock.elapsedRealtime()
            val (source, sourceElf) = executableWithElf(runtime, name)
            val home = File(runtime.homePath).canonicalFile
            AgyLocalSandbox.apply(context, runtime)
            val defaults = runtime.hubEnvironmentDefaults()
            val env = defaults + mapOf(
                "HOME" to home.absolutePath, "USERPROFILE" to home.absolutePath,
                "PATH" to defaults["PATH"].orEmpty(),
                "AGY_ENABLE_HUB" to "1", "ANTIGRAVITY_VSCODE_HOST" to "1",
                "ANTIGRAVITY_AUTH_SUCCESS_APP" to "vscode", "CI" to "1",
                "AGY_NO_UPDATE_PROMPT" to "1", "AGY_CLI_DISABLE_AUTO_UPDATE" to "true",
                "DEBIAN_FRONTEND" to "noninteractive",
            )
            val args = buildList {
                addAll(listOf(source.absolutePath, "--hub", "--hub-port=$port", "--app_data_dir=antigravity-cli"))
                val workspace = File(runtime.projectsPath)
                if (workspace.isDirectory) add("--add-dir="+workspace.canonicalPath)
                for (relative in listOf(".agclio/uploads", ".agclio/memory")) {
                    val directory = File(home, relative)
                    check(directory.canonicalFile.toPath().startsWith(home.toPath()))
                    check(directory.isDirectory || directory.mkdirs()) { "Cannot prepare Hub shared directory" }
                    add("--add-dir="+directory.canonicalPath)
                }
            }
            // Reuse the same validated glibc loader and syscall shim as ACP.
            // Only the AGY image argument is patched by the Rust host, never ld-linux.
            val loader = TermuxProcessEnvironment.glibcStdioPlan(context, source, args.drop(1), preReadElf = sourceElf)
            // AGY uses its own Go resolver; even an Android-targeted build may
            // fall back to localhost:53. Hub has a custom image launch and must
            // share the same runtime networking contract as ACP and stdio.
            val launchEnv = (TermuxProcessEnvironment.networkEnvironment(context, env,
                needsLinuxResolver = true) + env).toMutableMap().also { loader?.sanitize(it) }
            val cliResolveMs = SystemClock.elapsedRealtime() - resolveStart
            val token = AuthPreferences.getInstance(context).getSecurityTokenSync()
            return Plan(
                environment = runtime,
                argv = loader?.argv ?: args,
                cwd = home,
                accountHome = home,
                profile = profile,
                env = launchEnv,
                port = port,
                framedToken = token,
                ticket = ticket,
                imageArgIndex = if (loader == null) 0 else 3,
                componentVersion = SharedTools.versionForResolvedCli(runtime, "agy", source.absolutePath),
                cliPath = source.absolutePath,
                executor = if (loader != null) "termux-glibc" else "termux",
                cliResolveMs = cliResolveMs,
            )
        } catch (failure: Exception) {
            ticket.close()
            throw failure
        }
    }

    private fun privateDirectory(root: File, relative: String): File {
        var directory = root
        for (segment in relative.split('/')) {
            directory = File(directory, segment)
            check(directory.canonicalFile == directory) { "Redirected Hub guest directory" }
            if (!directory.exists()) {
                Files.createDirectory(directory.toPath(),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }
            check(directory.isDirectory && directory.canonicalFile == directory)
        }
        return directory
    }

    private fun linuxPlan(context: Context, runtime: RuntimeEnvironment.IndependentLinux,
                          name: String, port: Int, profile: String, freshCliView: Boolean): Plan {
        check(runtime.isInstalled && runtime.supportsStdio)
        val resolveStart = SystemClock.elapsedRealtime()
        val ticket = RuntimeEnvironments.acquireTicket(context, runtime)
        try {
            val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
            val installedSource = RuntimeEnvironments.resolveManagedCli(runtime, "agy")
            val guestSource = installedSource ?: try {
                runtime.resolveExecutable(name.ifBlank { "agy" }, runtime.homePath)
            } catch (_: RuntimeExecutableNotFound) {
                throw java.io.IOException("当前环境（${runtime.distro.title}）未安装 AGY CLI，请在「设置 → 公共组件」中从软件仓库导入。")
            }
            val source = LinuxRootfsIdentity.resolve(root, guestSource, SharedTools.root(context))
            check(source != null && source.isFile && source.canExecute()) {
                "当前环境（${runtime.distro.title}）未找到可执行的 AGY CLI：$guestSource"
            }
            val home = runtime.homePath.ifBlank { "/root" }
            val homeRelative = home.trimStart('/').ifBlank { "root" }
            AgyLocalSandbox.apply(context, runtime, profile)
            val guestDestination = privateDirectory(root, "$homeRelative/.agclio/agy-hub-preview")
            privateDirectory(root, "$homeRelative/.agclio/uploads")
            privateDirectory(root, "$homeRelative/.agclio/memory")
            val env = runtime.processEnvironmentDefaults() + mapOf(
                "HOME" to home, "USERPROFILE" to home,
                "AGY_ENABLE_HUB" to "1", "ANTIGRAVITY_VSCODE_HOST" to "1",
                "ANTIGRAVITY_AUTH_SUCCESS_APP" to "vscode", "CI" to "1",
                "AGY_NO_UPDATE_PROMPT" to "1", "AGY_CLI_DISABLE_AUTO_UPDATE" to "true",
                "DEBIAN_FRONTEND" to "noninteractive"
            )
            val guestImage = "$home/.agclio/agy-hub-preview/agy-hub"
            val args = listOf(guestImage, "--hub", "--hub-port=$port", "--app_data_dir=antigravity-cli",
                "--add-dir="+runtime.projectsPath, "--add-dir=$home/.agclio/uploads",
                "--add-dir=$home/.agclio/memory")
            val launch = runtime.plan(RuntimeLaunchRequest(args, home, env, storageProfile = profile))
            val hostArgv = launch.execArgv
            val executor = ticket.executor
            val cliResolveMs = SystemClock.elapsedRealtime() - resolveStart
            return Plan(
                environment = runtime,
                argv = hostArgv,
                cwd = File(launch.cwd),
                accountHome = AgentPersistentStorage.hostAgyHome(context, profile).canonicalFile,
                profile = profile,
                env = launch.envMap,
                port = port,
                framedToken = AuthPreferences.getInstance(context).getSecurityTokenSync(),
                ticket = ticket,
                guestSource = source,
                guestDestination = guestDestination,
                componentVersion = agyHubComponentVersion(
                    if (freshCliView && name == "agy" && installedSource != null) runtime.sharedToolView else null,
                    runtime.id, installedSource, guestSource, source,
                ) { SharedTools.versionForResolvedCli(runtime, "agy", guestSource) },
                cliPath = guestSource,
                executor = executor,
                cliResolveMs = cliResolveMs,
            )
        } catch (failure: Exception) {
            ticket.close()
            throw failure
        }
    }

    /** Attach to an already-running AGY Hub owned by the shared Rust host
     * (e.g. started by the :runtime service process) without issuing a new bind. */
    fun attach(
        context: Context,
        runtime: RuntimeEnvironment,
        session: RustLocalBridge.Session,
    ): Binding? {
        if (!session.isAlive) return null
        val status = runCatching { session.agyHubStatus(runtime.id) }.getOrNull() ?: return null
        if (status.optString("phase") != "starting") return null
        val generation = status.optLong("generation", -1L).takeIf { it > 0 } ?: return null
        val port = status.optInt("port", -1).takeIf { it in 1..65535 } ?: return null
        val configuredProfile = AgentPersistentStorage.configuredProfile(context)
        val ownerProfile = status.optString("profile").takeIf { it.isNotBlank() && it != "null" }
        if (ownerProfile != null && ownerProfile != configuredProfile) return null
        val cliPath = RuntimeEnvironments.resolveManagedCli(runtime, "agy").orEmpty()
        val accountHome = when (runtime) {
            is RuntimeEnvironment.IndependentLinux ->
                AgentPersistentStorage.hostAgyHome(context, configuredProfile).canonicalFile
            else -> File(runtime.homePath).canonicalFile
        }
        val plan = Plan(
            environment = runtime,
            argv = emptyList(),
            cwd = accountHome,
            accountHome = accountHome,
            profile = configuredProfile,
            env = emptyMap(),
            port = port,
            framedToken = AuthPreferences.getInstance(context).getSecurityTokenSync(),
            ticket = null,
            componentVersion = cliPath.takeIf { it.isNotBlank() }?.let {
                SharedTools.versionForResolvedCli(runtime, "agy", it)
            },
            cliPath = cliPath,
            executor = if (runtime is RuntimeEnvironment.IndependentLinux) "linux" else "termux",
        )
        val bindResult = RustLocalBridge.AgyHubBindResult(
            generation = generation,
            port = port,
            ownerPid = status.optLong("ownerPid", 0L),
            imagePrepareMs = 0L,
            coreHandshakeMs = status.optLong("coreHandshakeMs", 0L),
            imageCacheHit = status.optBoolean("imageCacheHit", false),
            sourceSha256 = status.optString("sourceSha256", ""),
        )
        return Binding(session, generation, plan, bindResult)
    }

    fun bind(session: RustLocalBridge.Session, plan: Plan, expectedDigest: String = "",
        restart: Boolean = false, beforeRequest: () -> Unit = {}): Binding {
        val ticket = checkNotNull(plan.ticket) { "Hub bind requires a supervised ticket" }
        var requested = false
        try {
            // Both a cold start and recovery must see the current listener
            // before the Hub reads the MCP file for this launch profile.
            val browser = try {
                RuntimeBridgeHooks.browserMcpEndpoint?.invoke()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                android.util.Log.w("AgyHub", "Browser MCP listener unavailable before launch")
                null
            }
            val prepare = JSONObject()
            if ("video-studio-v1" in session.capabilities) prepare.put("prepareVideo", true)
            browser?.let { prepare.put("prepareBrowser", it) }
            // The browser hook started the shared listener above. Read its real
            // authorized phone endpoint, not an assumed port or a later UI event.
            try {
                RuntimeBridgeHooks.agyPhoneMcpEndpoint?.invoke()?.let { prepare.put("preparePhone", it) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                android.util.Log.w("AgyHub", "Phone MCP endpoint unavailable before launch")
            }
            if (prepare.length() > 0) {
                try {
                    session.call("/api/mcp/config", prepare, 3, mapOf(
                        "x-agclio-agy-mcp-runtime" to plan.environment.id,
                        "x-agclio-persistence-environment" to plan.profile,
                    ))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    android.util.Log.w("AgyHub", "Built-in MCP configuration not confirmed before launch")
                }
            }
            ticket.arm()
            beforeRequest()
            requested = true
            val result = session.replayBind { session.bindAgyHub(plan, expectedDigest, restart) }
            return Binding(session, result.generation, plan, result)
        } catch (failure: Exception) {
            if (requested) ticket.watchUntilReaped(session, "agy-hub-stdio-lease")
            else plan.abandon()
            throw failure
        }
    }
}
