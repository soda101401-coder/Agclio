package ai.antigem

import ai.antigem.data.local.*
import ai.antigem.data.agent.acp.AcpSessionFacade
import ai.antigem.data.preferences.AuthPreferences
import android.app.Application
import org.json.JSONObject

/** Platform capabilities for Rust's existing CLI drivers. No session ownership or UI dependencies. */
internal object AndroidCliHost {
    suspend fun execute(app: Application, request: JSONObject): RuntimeBridgeHooks.SessionHostReceipt {
        fun JSONObject.string(name: String) = optString(name).takeUnless { isNull(name) || it.isBlank() }
        val profile = request.getString("profile")
        val provider = request.getString("provider")
        val kind = request.getString("kind")
        val intent = request.getJSONObject("intent")
        val id = request.string("conversationId")
        val requestedRuntime = request.string("runtimeId")
        val ownerGeneration = LocalServerManager.rustHostConnection().generation ?: error("Rust host unavailable")
        check(id == null || requestedRuntime != null || !intent.optBoolean("existing", true)) { "Session has no confirmed runtime" }
        val runtime = if (requestedRuntime == null) RuntimeEnvironments.current(app) else
            checkNotNull(RuntimeEnvironments.byId(app, requestedRuntime)) { "Runtime unavailable" }
        // The Android owner initiates resident prepare from actual enable
        // and installation state. The same native launch path serves explicit
        // session operations; no second daemon or default runtime fallback.
        val resident = kind == "prepare" && intent.optBoolean("resident", false)
        val prepareAgent = if (kind == "prepare") ai.antigem.domain.model.AgentKind.entries
            .singleOrNull { it.name.equals(provider, ignoreCase = true) } else null
        fun prepareAllowed() = (prepareAgent == null || prepareAgent in ai.antigem.data.agent.AgentPreferences.enabledSync(app)) &&
            (!resident || (prepareAgent != null && !LocalAgentLifecycleSignal.isStopped(app, prepareAgent, runtime.id) &&
                RuntimeEnvironments.isAgentCliInstalledSync(runtime, prepareAgent)))
        fun current() = prepareAllowed() && !AuthPreferences.isRemoteEndpoint() && AgentPersistentStorage.activeProfile(app) == profile &&
            LocalServerManager.rustHostConnection().generation == ownerGeneration &&
            (if (requestedRuntime == null) RuntimeEnvironments.current(app).identity else RuntimeEnvironments.byId(app, runtime.id)?.identity) == runtime.identity
        check(current()) { "Platform scope changed" }
        val result = JSONObject().put("runtimeId", runtime.id)
        var release: suspend () -> Unit = {}
        suspend fun executeAgy(args: List<String>, timeout: Long) {
            val executable = RuntimeEnvironments.resolveManagedCli(runtime, "agy")
                ?: runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
            check(current())
            val linuxProfile = profile.takeIf { RuntimeEnvironments.independentDistro(runtime) != null }
            val mounts = linuxProfile?.let { mapOf("XDG_CONFIG_HOME" to
                AgentPersistentStorage.guestXdgConfigDir(app, runtime, it)) }.orEmpty()
            val native = runtime.executeArgv(listOf(executable) + args, timeoutSeconds = timeout,
                workingDir = runtime.homePath, environment = mounts, storageProfile = linuxProfile,
                maxOutputBytes = 512 * 1024)
            check(current())
            result.put("exitCode", native.exitCode).put("output", native.output)
        }
        when (kind) {
            "githubCiRead" -> {
                check(id == null && requestedRuntime == null && runtime.id == intent.getString("expectedRuntimeId"))
                val native = GitHubCiHost.read(app, runtime, profile, intent, ::current)
                for (key in native.keys()) result.put(key, native.get(key))
            }
            "workspaceGit"->{
                val native=WorkspaceGitHost.execute(runtime,profile,ownerGeneration,intent,::current)
                for(key in native.keys()) result.put(key,native.get(key))
            }
            "providerSelection"->{
                LocalServerManager.projectProviderSelection(app,intent.getJSONArray("enabled"));check(current()){ "Provider selection scope changed" };result.put("revision",intent.getLong("revision")).put("projected",true)
            }
            "prepare" -> when (provider) {
                "codex" -> {
                    val bound = checkNotNull(RustCodexRuntime.bindForRuntime(app, runtime.id))
                    check(bound.profile == profile && bound.runtime.id == runtime.id && bound.session.generation == ownerGeneration)
                    result.put("generation", bound.generation)
                }
                "opencode" -> {
                    val bound = RustOpenCodeRuntime.bindForRuntime(app, runtime.id)
                    check(bound.host.generation == ownerGeneration && bound.runtimeId == runtime.id)
                    result.put("generation", bound.generation)
                }
                "agy" -> {
                    check(LocalServerManager.prepareAgyChat(app,runtime.id)==runtime.id)
                    val bound=checkNotNull(LocalServerManager.currentAgyHubRpcBinding(runtime.id))
                    check(bound.hostGeneration==ownerGeneration && bound.runtimeId==runtime.id)
                    result.put("generation",bound.generation)
                }
                "dsh" -> {
                    val bound = DshLocalRuntime.ensureStarted(app, autoInstallIfMissing = false,
                        userInitiated = !resident, runtimeId = runtime.id, resident = resident, stillRequested = ::current)
                    check(bound.runtimeId == runtime.id && bound.profile == profile)
                    result.put("generation", bound.generation)
                }
                "paseo" -> RustPaseoRuntime.ensureStarted(app, runtime)
                "acp" -> {
                    val bound = checkNotNull(AcpSessionFacade.get(app).prepareNativeLaunch(profile,
                        intent.getString("providerId"), intent.string("cwd"), runtime.id))
                    release = bound.release
                    if (bound.runtimeId != runtime.id || bound.hostGeneration != ownerGeneration || !current()) {
                        release(); error("ACP host owner changed")
                    }
                    result.put("executionId", bound.executionId).put("cwd", bound.cwd)
                }
                "claude" -> {
                    val sessionId=checkNotNull(id)
                    RustClaudeRuntime.prepareSend(sessionId,intent.optJSONObject("options") ?: intent,intent.optBoolean("existing", false),expectedProfile=profile,expectedRuntimeId=runtime.id)
                    val bound=checkNotNull(RustClaudeRuntime.chatBinding(sessionId));check(bound.isCurrent())
                    result.put("generation",bound.generation)
                }
                else -> error("Unsupported platform capability")
            }
            "nativeStorageScope" -> {
                check(provider == "agy" && requestedRuntime == null && intent.getString("scope") == "agyNativeConfig")
                check(runtime.id == intent.getString("expectedRuntimeId"))
                val receipt = NativeStorageScope.agyNativeConfig(app,runtime,profile,intent.getString("base"),
                    intent.string("workspace"),intent.optBoolean("cache"))
                for (key in receipt.keys()) result.put(key, receipt.get(key))
            }
            "nativeMemoryExec" -> {
                check(provider == "opencode" && id == null && requestedRuntime == null)
                check(runtime.id == intent.getString("expectedRuntimeId") && current())
                // User's explicit memory setting is independent of whether
                // OpenCode is enabled as a chat Agent.
                val policy = checkNotNull(RuntimeBridgeHooks.confirmedDetachedMemoryPolicy()) {
                    "Android native memory extraction is not currently enabled"
                }
                val models = policy.models
                val requested = intent.getJSONArray("models")
                check((0 until requested.length()).map { requested.getString(it) } == models)
                if (!intent.optBoolean("test")) check(intent.getString("agent") in policy.writingAgents)
                val scope = checkNotNull(OpenCodeExtractionScope.capture(app, RustPublicServices.sharedMemoryScope()))
                check(scope.profile == profile && scope.runtimeId == runtime.id && current())
                val native = scope.executeModel(intent.getString("model").also { check(it in models) }, intent.getString("prompt"))
                check(current() && RuntimeBridgeHooks.confirmedDetachedMemoryPolicy() == policy)
                result.put("exitCode", native.exitCode).put("output", native.output)
            }
            "nativeCliExec" -> {
                check(provider == "agy" && id == null && runtime.id == intent.getString("expectedRuntimeId"))
                check(runtime.isInstalled && runtime.supportsStdio && current())
                val args = intent.getJSONArray("argv")
                check(args.length() in 1..8)
                val argv = (0 until args.length()).map { args.getString(it).also { value ->
                    check(value.length in 1..512 && value.none(Char::isISOControl))
                } }
                val timeout = intent.getLong("timeoutSeconds")
                check(timeout in 1L..90L)
                executeAgy(argv,timeout)
            }
            "nativeOpenCodePluginInstall" -> {
                check(provider=="opencode" && id==null && requestedRuntime==runtime.id &&
                    runtime.isInstalled && runtime.supportsStdio && current() &&
                    RuntimeEnvironments.current(app).identity==runtime.identity)
                val generation=intent.getString("generation")
                suspend fun ownerCurrent()=current() && RuntimeEnvironments.current(app).identity==runtime.identity &&
                    RustOpenCodeRuntime.activeConnection(app,runtime.id)?.generation==generation
                val directory=intent.getString("directory")
                check(directory.startsWith("/") && directory!="/" && directory.length<=4096 &&
                    directory.none(Char::isISOControl) && directory.split('/').none { it=="." || it==".." })
                val pkg=intent.getString("package")
                check(pkg.length<=214 && pkg.matches(Regex("^(@[a-z0-9~-][a-z0-9._~-]*/)?[a-z0-9~][a-z0-9._~-]*(@[A-Za-z0-9._^~-]+)?$")))
                val native=RuntimeEnvironments.withUse(runtime){
                    check(ownerCurrent())
                    val program=RuntimeEnvironments.resolveManagedCli(runtime,"opencode")
                        ?: runtime.resolveExecutable("opencode",runtime.homePath,emptyMap())
                    val mounts=RustOpenCodeRuntime.nativePluginEnvironment(app,runtime,profile)
                    runtime.executeArgv(listOf(program,"plugin","add",pkg),timeoutSeconds=180,
                        workingDir=directory,environment=mounts,storageProfile=profile.takeIf{RuntimeEnvironments.independentDistro(runtime)!=null},
                        maxOutputBytes=512*1024).also{check(ownerCurrent())}
                }
                result.put("profile",profile).put("generation",generation).put("directory",directory).put("exitCode",native.exitCode)
            }
            "nativePluginImport" -> {
                check(provider=="agy" && id==null && runtime.id==intent.getString("expectedRuntimeId") &&
                    runtime.isInstalled && runtime.supportsStdio && current() && RuntimeEnvironments.current(app).identity==runtime.identity)
                val kindOfSource=intent.getString("sourceKind")
                val source=intent.getString("source")
                val phase=intent.getString("phase")
                val timeout=intent.getLong("timeoutSeconds")
                check(timeout in 1L..180L && (phase=="install" || phase=="validate" && kindOfSource=="feedback"))
                when(kindOfSource) {
                    "repository" -> {
                        val parts=source.removePrefix("https://github.com/").split('/')
                        check(source.startsWith("https://github.com/") && parts.size==2 &&
                            parts.all { it!="." && it!=".." && it.matches(Regex("[A-Za-z0-9_.-]{1,100}")) })
                        executeAgy(listOf("plugin","install",source),timeout)
                    }
                    "stage","feedback" -> AgyNativePluginImportScope.use(app,runtime,profile,ownerGeneration,source,kindOfSource=="feedback") { path ->
                        check(current() && RuntimeEnvironments.current(app).identity==runtime.identity)
                        executeAgy(listOf("plugin",phase,path),timeout)
                    }
                    else -> error("Unknown native plugin import source")
                }
            }
            "nativeGuestConfig" -> {
                check(provider=="agy" && id==null && runtime.id==intent.getString("expectedRuntimeId"))
                val native=NativeGuestConfigHost.execute(app,runtime,profile,ownerGeneration,intent,::current)
                for(key in native.keys()) result.put(key,native.get(key))
            }
            "sharedMcpCredentials"->{check(provider=="acp");result.put("definitions",SharedMcpCatalogStore.revealGrantedRecords(intent.getJSONArray("definitions")))}
            "sharedMcpNative"->result.put("observation",ai.antigem.data.agent.extensions.executeSharedMcpNative(app,runtime,profile,provider,intent,::current))
            "controlCatalog", "authStatus", "authAction" -> {
                check(provider == "claude") { "Provider owns its native operation" }
                val op = intent.string("operation") ?: if (kind == "authStatus") "status" else "info"
                suspend fun read(operation: String): JSONObject = JSONObject(checkNotNull(RustClaudeRuntime.read(operation,
                    cwd = intent.string("cwd"), sessionId = id, targetRuntimeId = runtime.id, expectedProfile = profile)))
                fun merge(native: JSONObject) { for (key in native.keys()) if (key != "runtimeId") result.put(key, native.get(key)) }
                when (kind) {
                    "controlCatalog" -> {
                        check(op == "info" || op == "mcp" || op == "settings")
                        merge(read(op))
                    }
                    "authStatus" -> when (op) {
                        "usage" -> merge(read("usage"))
                        "status" -> {
                            val status = read("status")
                            result.put("status", status)
                            if (intent.optBoolean("includeUsage") && status.optJSONObject("auth")?.optBoolean("loggedIn") == true) {
                                try { merge(read("usage")) }
                                catch(cancelled:kotlinx.coroutines.CancellationException){throw cancelled}
                                catch(_:Exception){ /* Native usage absent; preserve confirmed auth. */ }
                            }
                        }
                        else -> error("Unsupported Claude auth observation")
                    }
                    "authAction" -> {
                        check(op == "login-start" || op == "login-state" || op == "login-code" || op == "login-cancel" || op == "logout")
                        val args = JSONObject()
                        for (name in listOf("method", "id", "code")) intent.string(name)?.let { args.put(name, it) }
                        merge(JSONObject(checkNotNull(RustClaudeRuntime.manage(op, cwd = intent.string("cwd"),
                            args = args, targetRuntimeId = runtime.id, expectedProfile = profile))))
                    }
                }
            }
            else -> error("Unsupported host operation")
        }
        if (!current()) { release(); error("Platform host scope changed") }
        return RuntimeBridgeHooks.SessionHostReceipt(result, release)
    }
}
