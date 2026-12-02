package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Proxy

/** Explicit local probe for the Rust bridge before switching any existing server routes. */
object RustLocalBridge {
    private const val LIBRARY = "libagclio_local_bridge.so"
    private const val PROTOCOL = "agclio-bridge-v1"
    private const val READY_LIMIT = 16 * 1024

    internal data class CodexBindResult(
        val generation: Long, val executionId: String?, val executable: String,
        val sharedServerUrl: String?, val componentVersion: String?
    )

    internal data class AgyHubBindResult(
        val generation: Long,
        val port: Int,
        val ownerPid: Long = 0L,
        val imagePrepareMs: Long = 0L,
        val coreHandshakeMs: Long = 0L,
        val imageCacheHit: Boolean = false,
        val sourceSha256: String = "",
    )

    class Session internal constructor(
        val baseUrl: String,
        val authHeaderName: String,
        private val handle: RuntimeExecutionHandle,
        val mode: String = "standalone",
        val capabilities: List<String> = emptyList(),
        private val ownedOpenCodeEndpoints: File? = null,
        val generation: String = UUID.randomUUID().toString().replace("-", "")
    ) : AutoCloseable {
        private val closing = AtomicBoolean()
        val isAlive: Boolean get() = !closing.get() && handle.process.isAlive
        internal val processExited: Boolean get() = !handle.process.isAlive

        internal fun awaitExit() {
            runCatching { handle.process.waitFor() }
        }

        // A public /health alone cannot identify the process that owns the
        // current port. The per-launch credential and status contract can.
        internal fun healthy(): Boolean = healthyVersion() != null

        internal fun healthyVersion(): String? =
            if (!isAlive || mode != "standalone") null else
                healthClient.newCall(Request.Builder().url("$baseUrl/api/status")
                    .header(authHeaderName, "1").build()).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    JSONObject(response.body?.string().orEmpty()).let {
                        val valid = it.optString("backend") == "rust" && it.optString("mode") == mode &&
                            it.optString("status") == "ok" &&
                            it.optJSONArray("capabilities")?.let { advertised ->
                                (0 until advertised.length()).map { index -> advertised.getString(index) }.toSet()
                                    .containsAll(capabilities)
                            } == true && isAlive
                        it.optString("version").takeIf { version -> valid && version.isNotBlank() }
                    }
                }

        internal fun codexRunning(generation: Long): Boolean =
            call("/api/codex/status", headers = mapOf("x-agclio-codex-generation" to generation.toString()))
                .let { it.optBoolean("running") && it.optLong("generation", -1L) == generation }

        internal fun bindCodex(plan: LocalPtyLaunch, executable: String, guestHome: String, hostHome: File,
                               instanceId: String, executionId: String, restart: Boolean,
                               sharedServerUrl: String?, componentVersion: String?): CodexBindResult {
            val result = call("/api/local/codex/bind", JSONObject()
                .put("instance_id", instanceId)
                .put("restart", restart)
                .put("argv", JSONArray(listOf(plan.executable) + plan.args.drop(1)))
                .put("cwd", plan.cwd)
                .put("env", JSONObject(plan.environment.associate {
                    it.substringBefore('=') to it.substringAfter('=')
                }))
                .put("label", executable)
                .put("shared_server_url", sharedServerUrl ?: JSONObject.NULL)
                .put("component_version", componentVersion ?: JSONObject.NULL)
                .put("rollout", JSONObject().put("guest", guestHome).put("host", hostHome.absolutePath))
                .put("execution_id", executionId), timeoutSeconds = 60)
            return codexBindingResult(result)
        }

        internal fun codexBinding(instanceId: String): CodexBindResult? {
            val result = call("/api/local/codex/binding",
                JSONObject().put("instance_id", instanceId), timeoutSeconds = 60)
            return if (result.optBoolean("bound")) codexBindingResult(result) else null
        }

        private fun codexBindingResult(result: JSONObject): CodexBindResult =
            CodexBindResult(result.getLong("generation").also { require(it > 0) },
                result.optString("execution_id").takeUnless { result.isNull("execution_id") },
                result.getString("executable"),
                result.optString("shared_server_url").takeUnless { result.isNull("shared_server_url") },
                result.optString("component_version").takeUnless { result.isNull("component_version") })

        private fun agyHubPath(runtimeId: String, operation: String): String =
            if (runtimeId == "app:termux") "/api/local/agy/hub/$operation"
            else {
                val distro = LinuxTerminalRuntime.entries.firstOrNull {
                    runtimeId == "app:linux:${it.container}" && it.libc == RuntimeLibc.GLIBC
                } ?: error("Unsupported AGY runtime: $runtimeId")
                "/api/local/agy/hub/${distro.container}/$operation"
            }

        internal fun bindAgyHub(plan: RustAgyHubRuntime.Plan, expectedDigest: String, restart: Boolean): AgyHubBindResult {
            val result = call(agyHubPath(plan.runtime.id, "bind"), JSONObject()
                .put("plan", JSONObject().put("argv", JSONArray(plan.argv))
                    .put("cwd", plan.cwd.absolutePath).put("env", JSONObject(plan.env))
                    .put("port", plan.port))
                .put("source_sha256", expectedDigest).put("framed_token", plan.framedToken)
                .put("image_arg_index", plan.imageArgIndex).put("restart", restart)
                .apply {
                    val linux = plan.environment as? RuntimeEnvironment.IndependentLinux
                    if (linux == null) put("execution_id", plan.ticket.executionId)
                    else put("guest", JSONObject().put("distro", linux.distro.container)
                        .put("source", checkNotNull(plan.guestSource).absolutePath)
                        .put("execution_id", plan.ticket.executionId))
                }, timeoutSeconds = 90)
            return agyHubBindResult(result)
        }

        internal fun agyHubBinding(plan: RustAgyHubRuntime.Plan): AgyHubBindResult? {
            val result = call(agyHubPath(plan.runtime.id, "binding"),
                JSONObject().put("execution_id", plan.ticket.executionId), timeoutSeconds = 90)
            return if (result.optBoolean("bound")) agyHubBindResult(result) else null
        }

        private fun agyHubBindResult(result: JSONObject): AgyHubBindResult {
            val generation = result.getLong("generation").also { require(it > 0) }
            return AgyHubBindResult(
                generation = generation,
                port = result.getInt("port"),
                ownerPid = result.optLong("ownerPid", 0L),
                imagePrepareMs = result.optLong("imagePrepareMs", 0L),
                coreHandshakeMs = result.optLong("coreHandshakeMs", 0L),
                imageCacheHit = result.optBoolean("imageCacheHit", false),
                sourceSha256 = result.getString("sourceSha256"),
            )
        }

        internal fun agyHubStatus(runtimeId: String): JSONObject = call(agyHubPath(runtimeId, "status"))

        internal fun stopAgyHub(runtimeId: String): JSONObject =
            call(agyHubPath(runtimeId, "stop"), JSONObject(), timeoutSeconds = 90)

        internal fun agyHubWatchRequest(runtimeId: String, generation: Long): Request {
            require(generation > 0)
            return Request.Builder()
                .url("$baseUrl${agyHubPath(runtimeId, "watch")}?generation=$generation")
                .header(authHeaderName, "1")
                .build()
        }

        internal fun agyHubRequest(runtimeId: String, operation: String, generation: Long,
            includeAccountIdentity: Boolean = false): JSONObject {
            require(operation in setOf("stop", "probe", "diagnostics", "begin-login", "reserve-store", "release-store") && generation > 0)
            val body = JSONObject().put("generation", generation)
            if (operation == "probe") body.put("include_account_identity", includeAccountIdentity)
            return call(agyHubPath(runtimeId, operation), body, timeoutSeconds = 12L.takeIf { operation == "probe" })
                .also { check(it.optLong("generation", -1L) == generation) { "Hub binding changed" } }
        }

        internal fun agyHubLoginUrl(runtimeId: String, generation: Long, attempt: Long): String? {
            require(generation > 0 && attempt > 0)
            val value = call(agyHubPath(runtimeId, "login-url"),
                JSONObject().put("generation", generation).put("attempt", attempt).put("wait", true),
                timeoutSeconds = 12)
            check(value.getLong("generation") == generation && value.getLong("attempt") == attempt)
            return value.optString("url").takeIf { !value.isNull("url") && it.isNotBlank() }
        }

        internal fun agyHubAccounts(generation: Long, action: String, body: JSONObject,
                                    rpc: LocalServerManager.AgyHubRpcBinding, prepareOnly: Boolean = false): JSONObject {
            require(generation > 0 && action in setOf("state", "save", "switch", "clear", "delete"))
            val request = JSONObject().put("generation", generation).put("action", action)
                .put("email", body.optString("email")).put("saveCurrent", body.optBoolean("saveCurrent"))
                .put("force", body.optBoolean("force")).put("prepareOnly", prepareOnly)
                .put("nativeSignedIn", rpc.loggedIn == true)
            rpc.accountIdentity?.let { request.put("expectedAccount", it) }
            val response = call(agyHubPath(rpc.runtimeId, "accounts"), request)
            check(response.getLong("generation") == generation) { "Hub binding changed" }
            return response.getJSONObject("result")
        }

        internal fun stopCodex(generation: Long) {
            call("/api/local/codex/stop", JSONObject().put("generation", generation))
        }

        /** Fast metadata-only reads. No binding, restart, credentials or CLI dispatch. */
        internal fun readInventory(path: String): JSONObject {
            require(path in setOf("/api/local/services/inventory", "/api/local/codex/inventory", "/api/codex/status",
                "/api/local/claude/inventory", "/api/local/agy/hub/status", "/api/local/opencode/inventory"))
            check(isAlive)
            return healthClient.newCall(Request.Builder().url(baseUrl + path)
                .header(authHeaderName, "1").build()).execute().use { response ->
                check(response.isSuccessful && isAlive)
                val result = JSONObject(response.body?.string().orEmpty())
                check(result.opt("success") == true)
                result
            }
        }

        internal fun call(path: String, body: JSONObject? = null, timeoutSeconds: Long? = null,
            headers: Map<String, String> = emptyMap()): JSONObject {
            check(isAlive) { "Rust host is unavailable" }
            val request = Request.Builder().url(baseUrl + path)
            for ((name, value) in headers) request.header(name, value)
            request.header(authHeaderName, "1")
            if (body != null) request.post(body.toString().toRequestBody("application/json".toMediaType()))
            val client = timeoutSeconds?.let { hostClient.newBuilder().callTimeout(it, TimeUnit.SECONDS).readTimeout(it, TimeUnit.SECONDS).build() } ?: hostClient
            return client.newCall(request.build()).execute().use { response ->
                val result = JSONObject(response.body?.string().orEmpty())
                check(response.isSuccessful && result.optBoolean("success")) {
                    result.optString("error").ifBlank { "Rust host request failed: ${response.code}" }
                }
                result
            }
        }

        /** A zero exit after native shutdown attests the shared Host's cleanup. */
        @Synchronized
        internal fun shutdown(): Boolean {
            if (isAlive) runCatching { call("/api/shutdown", JSONObject(), timeoutSeconds = 3) }
            return closeProcess()
        }

        @Synchronized
        override fun close() { closeProcess() }

        private fun closeProcess(): Boolean {
            if (!closing.compareAndSet(false, true) && processExited) return false
            try {
                if (processExited) return handle.process.exitValue() == 0
                handle.process.outputStream.close()
                // Native owners close in parallel. Allow their longest existing
                // cleanup window (12s), plus HTTP teardown and supervisor reaping.
                if (handle.process.waitFor(15, TimeUnit.SECONDS)) return handle.process.exitValue() == 0
                return false
            } finally {
                try {
                    if (handle.process.isAlive) {
                        handle.terminateTree()
                        check(handle.process.waitFor(5, TimeUnit.SECONDS)) { "Rust bridge process exit is not confirmed" }
                    }
                } finally {
                    ownedOpenCodeEndpoints?.listFiles()?.forEach { it.delete() }
                    ownedOpenCodeEndpoints?.delete()
                }
            }
        }
    }

    private val hostClient by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(65, TimeUnit.SECONDS).build()
    }

    // Health probes must not inherit the long app-server RPC timeout.
    internal val healthClient by lazy {
        hostClient.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
    }

    fun packaged(context: Context): Boolean = RustProcessRuntime.packaged(context) && executable(context).canExecute()

    /** Verified Rust executable; component commands share the same Rust store as HTTP. */
    fun componentExecutable(context: Context): File {
        check(packaged(context)) { "Rust local bridge is unavailable in this APK" }
        return executable(context)
    }

    class OpenCodeUpstream(val port: Int, val passwordFile: File) {
        init {
            require(port in 1..65535) { "Invalid OpenCode port" }
            require(passwordFile.isAbsolute && passwordFile.isFile) { "Missing OpenCode password file" }
        }
    }

    fun start(
        context: Context,
        workspace: File? = null,
        opencode: OpenCodeUpstream? = null,
        opencodeEndpointFile: File? = null,
        port: Int = 0,
        homeDir: File? = null,
        projectsDir: File? = null,
        componentsDir: File? = null
    ): Session = startBridge(context, workspace, opencode, opencodeEndpointFile,
        port = port, homeDir = homeDir, projectsDir = projectsDir, componentsDir = componentsDir)

    internal fun startHost(context: Context): Session {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "rust-host-opencode-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).toFile()
        try {
            val projects = File(context.filesDir.canonicalFile, "home/projects")
            check(projects.canonicalFile == projects) { "Shared projects directory must not be redirected" }
            check(projects.isDirectory || projects.mkdirs()) { "Cannot prepare shared projects directory" }
            return startBridge(context, workspace = projects, projectsDir = projects,
                opencodeEndpointFile = directory, hostMode = true)
        } catch (failure: Exception) {
            directory.delete()
            throw failure
        }
    }

    /** Blocking startup. The caller owns the session and closes it on a worker thread. */
    private fun startBridge(
        context: Context,
        workspace: File? = null,
        opencode: OpenCodeUpstream? = null,
        opencodeEndpointFile: File? = null,
        hostMode: Boolean = false,
        port: Int = 0,
        homeDir: File? = null,
        projectsDir: File? = null,
        componentsDir: File? = null
    ): Session {
        val app = context.applicationContext
        check(packaged(app)) { "Rust local bridge is unavailable in this APK" }
        require(workspace == null || (workspace.isAbsolute && workspace.isDirectory)) { "Invalid bridge workspace" }
        require(opencodeEndpointFile == null || (opencode == null && opencodeEndpointFile.isAbsolute)) {
            "OpenCode requires one upstream source and an absolute endpoint path"
        }
        require(port in 0..65535)
        require(homeDir == null || (homeDir.isAbsolute && homeDir.isDirectory))
        require(projectsDir == null || projectsDir.isAbsolute)
        require(componentsDir == null || componentsDir.isAbsolute)
        val resolvedHome = homeDir ?: app.filesDir
        val resolvedComponents = componentsDir ?: SharedTools.root(app)
        val token = AuthPreferences.generateRandomToken()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val tokenFile = File.createTempFile("rust-bridge-", ".token", app.cacheDir)
        try {
            tokenFile.writeText(token)
            val env = buildMap {
                put("HOME", resolvedHome.absolutePath)
                put("AGCLIO_COMPONENTS_DIR", resolvedComponents.absolutePath)
                projectsDir?.let { put("AGCLIO_PROJECTS_DIR", it.absolutePath) }
                put("PATH", "/system/bin")
                put("AGCLIO_BRIDGE_READY_NONCE", nonce)
                workspace?.let { put("WORKSPACE_DIR", it.absolutePath) }
                if (hostMode) {
                    put("AGCLIO_RUNTIME_CORE", checkNotNull(RustProcessRuntime.executable(app)).absolutePath)
                    put("AGCLIO_CLAUDE_PREVIEW", "1")
                    val hub = RustAgyHubRuntime.ownerDirectory(app)
                    put("AGCLIO_AGY_HUB_PREVIEW_DIR", hub.absolutePath)
                    put("AGCLIO_SHARED_MCP_CATALOG", File(app.noBackupFilesDir.canonicalFile, "shared-mcp.json").absolutePath)
                    put("AGCLIO_PERSISTENCE_LEASE_ROOT", File(app.noBackupFilesDir.canonicalFile, "linux-environment-leases-v1").absolutePath)
                }
            }
            val argv = buildList {
                addAll(listOf(executable(app).absolutePath, "--port", port.toString(), "--token-file", tokenFile.absolutePath,
                    "--home-dir", resolvedHome.absolutePath, "--components-dir", resolvedComponents.absolutePath))
                workspace?.let { addAll(listOf("--workspace-dir", it.absolutePath)) }
                projectsDir?.let { addAll(listOf("--projects-dir", it.absolutePath)) }
                opencodeEndpointFile?.let { addAll(listOf("--opencode-endpoint-file", it.absolutePath)) }
                opencode?.let {
                    addAll(listOf("--opencode-port", it.port.toString(), "--opencode-password-file", it.passwordFile.absolutePath))
                }
            }
            val handle = RuntimeExecutions.start(runtimeId = "app:android",
                owner = RuntimeExecutionOwner(RuntimeExecutionRole.SHARED_BRIDGE)) {
                RustProcessRuntime.start(
                    app,
                    argv,
                    app.filesDir, env, redirectErrorStream = false, ownedTree = true
                )
            }
            val process = handle.process
            Thread({
                runCatching { process.errorStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (input.read(buffer) >= 0) Unit
                } }
            }, "rust-bridge-stderr").apply { isDaemon = true }.start()
            try {
                val ready = readReady(handle.process, nonce, 5_000)
                val header = AuthPreferences.buildFramedHeader(token)
                val mode = ready.optString("mode")
                check(mode == "standalone") { "Rust local bridge must use standalone mode" }
                val caps = ready.optJSONArray("capabilities")
                val capabilities = buildList {
                    if (caps != null) for (i in 0 until caps.length()) {
                        caps.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
                return Session("http://127.0.0.1:${ready.getInt("port")}", header, handle, mode, capabilities,
                    ownedOpenCodeEndpoints = opencodeEndpointFile.takeIf { hostMode }, generation = nonce)
            } catch (failure: Exception) {
                handle.terminateTree()
                throw failure
            }
        } finally {
            tokenFile.delete()
        }
    }

    private fun executable(context: Context): File = File(context.applicationInfo.nativeLibraryDir, LIBRARY)

    private fun readReady(process: Process, nonce: String, timeoutMs: Long): JSONObject {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val stream = process.inputStream
        val line = ByteArrayOutputStream()
        while (line.size() < READY_LIMIT) {
            if (SystemClock.elapsedRealtime() >= deadline || !process.isAlive) {
                throw IOException("Rust local bridge did not become ready")
            }
            if (stream.available() == 0) {
                Thread.sleep(10)
                continue
            }
            when (val byte = stream.read()) {
                -1 -> throw IOException("Rust local bridge closed its readiness pipe")
                '\n'.code -> {
                    val ready = JSONObject(line.toString(Charsets.UTF_8.name()))
                    val port = ready.optInt("port")
                    if (ready.optString("protocol") != PROTOCOL || ready.optString("nonce") != nonce ||
                        ready.optLong("pid") <= 1 || port !in 1..65535) {
                        throw IOException("Invalid Rust local bridge readiness message")
                    }
                    return ready
                }
                else -> line.write(byte)
            }
        }
        throw IOException("Rust local bridge readiness message exceeded its limit")
    }
}
