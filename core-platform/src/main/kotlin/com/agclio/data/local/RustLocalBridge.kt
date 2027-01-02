package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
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
    private const val TAG = "RustLocalBridge"
    private const val LIBRARY = "libagclio_local_bridge.so"
    private const val PROTOCOL = "agclio-bridge-v1"
    private const val READY_LIMIT = 16 * 1024
    private val readyTimer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "rust-bridge-ready-timer").apply { isDaemon = true }
    }

    internal data class CodexBindResult(
        val generation: Long, val executionId: String?, val executable: String,
        val sharedServerUrl: String?, val componentVersion: String?, val profile: String,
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
        private val handle: RuntimeExecutionHandle?,
        val mode: String = "standalone",
        val capabilities: List<String> = emptyList(),
        val generation: String = UUID.randomUUID().toString().replace("-", ""),
        private val hostControlSecret: String? = null,
        private val serviceOwner: RuntimeSharedBridgeConnection? = null,
        private val clientContext: Context? = null,
        val unixSocketPath: String? = null,
    ) : AutoCloseable {
        init {
            LocalBridgeUnixSockets.register(baseUrl, unixSocketPath)
        }
        private val closing = AtomicBoolean()
        internal val serviceOwned: Boolean get() = serviceOwner != null
        private fun observedSameOwner(): RuntimeSharedBridgeConnection? {
            val expected = serviceOwner ?: return null
            return RuntimeHostClient.bridgeOwner.value?.takeIf {
                it.serviceGeneration == expected.serviceGeneration && it.ownerRequest == expected.ownerRequest
            }
        }
        val isAlive: Boolean get() = !closing.get() && (handle?.process?.isAlive
            ?: observedSameOwner()?.let { it.phase == RuntimeSharedBridgePhase.RUNNING && it.bridgeGeneration == generation } ?: false)
        internal val processExited: Boolean get() = handle?.let { !it.process.isAlive }
            ?: RuntimeHostClient.bridgeOwner.value?.let {
                it.serviceGeneration != serviceOwner?.serviceGeneration || it.ownerRequest != serviceOwner?.ownerRequest ||
                    it.phase == RuntimeSharedBridgePhase.IDLE || it.phase == RuntimeSharedBridgePhase.FAILED
            } ?: false
        internal val confirmedCleanExit: Boolean get() = handle?.let {
            !it.process.isAlive && runCatching { it.process.exitValue() == 0 }.getOrDefault(false)
        } ?: observedSameOwner()?.phase?.let { it == RuntimeSharedBridgePhase.IDLE } ?: false

        internal fun awaitExit() {
            val native = handle
            if (native != null) runCatching { native.process.waitFor() }
            else while (!processExited && !closing.get()) Thread.sleep(250)
        }

        private fun serviceOperation(kind: String, profile: String, payload: JSONObject, seconds: Long): JSONObject =
            RuntimeHostClient.sharedBridgeOperation(checkNotNull(clientContext), checkNotNull(serviceOwner), kind, profile, payload, seconds)


        // A public /health alone cannot identify the process that owns the
        // current port. The per-launch credential and status contract can.
        internal fun healthyVersion(): String? =
            if (!isAlive) null else
                healthClient.newCall(Request.Builder().url("$baseUrl/api/status")
                    .header(authHeaderName, "1").build()).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    JSONObject(response.body?.string().orEmpty()).let {
                        // The authenticated startup receipt already established the host's mode
                        // and capabilities. A version read does not renegotiate them.
                        it.optString("version").takeIf { version ->
                            isAlive && it.optString("status") == "ok" && version.isNotBlank()
                        }
                    }
                }

        /** A lost transport response may replay only the same native execution ID. */
        internal inline fun <T> replayBind(checkActive: () -> Unit = {}, bind: () -> T): T =
            try { bind() } catch (failure: IOException) {
                checkActive()
                if (!isAlive) throw failure
                bind()
            }

        internal fun bindCodex(plan: LocalPtyLaunch, executable: String, guestHome: String, hostHome: File,
                               instanceId: String, profile: String, executionId: String, restart: Boolean,
                               sharedServerUrl: String?, componentVersion: String?, sandboxEnabled: Boolean): CodexBindResult {
            val result = call("/api/local/codex/bind", JSONObject()
                .put("instance_id", instanceId)
                .put("profile", profile)
                .put("restart", restart)
                .put("argv", JSONArray(plan.execArgv))
                .put("cwd", plan.cwd)
                .put("env", JSONObject(plan.envMap + mapOf(
                    "AGCLIO_LOCAL_CLI_SANDBOX" to if (sandboxEnabled) "1" else "0",
                )))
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
                result.optString("component_version").takeUnless { result.isNull("component_version") },
                result.optString("profile", AgentPersistentStorage.DEFAULT_PROFILE))

        private fun agyHubPath(runtimeId: String, operation: String): String =
            if (runtimeId == "app:termux") "/api/local/agy/hub/$operation"
            else {
                val distro = LinuxTerminalRuntime.entries.firstOrNull {
                    runtimeId == "app:linux:${it.container}"
                } ?: error("Unsupported AGY runtime: $runtimeId")
                "/api/local/agy/hub/${distro.container}/$operation"
            }

        internal fun bindAgyHub(plan: RustAgyHubRuntime.Plan, expectedDigest: String, restart: Boolean): AgyHubBindResult {
            val result = call(agyHubPath(plan.runtime.id, "bind"), JSONObject()
                .put("plan", JSONObject().put("argv", JSONArray(plan.argv))
                    .put("cwd", plan.cwd.absolutePath).put("env", JSONObject(plan.env))
                    .put("port", plan.port))
                .put("source_sha256", expectedDigest).put("framed_token", plan.framedToken)
                .put("account_home", plan.accountHome.absolutePath)
                .put("image_arg_index", plan.imageArgIndex).put("restart", restart)
                .apply {
                    val executionId = checkNotNull(plan.ticket).executionId
                    val linux = plan.environment as? RuntimeEnvironment.IndependentLinux
                    if (linux == null) put("execution_id", executionId)
                    else put("guest", JSONObject().put("distro", linux.distro.container)
                        .put("source", checkNotNull(plan.guestSource).absolutePath)
                        .put("destination", checkNotNull(plan.guestDestination).absolutePath)
                        .put("execution_id", executionId))
                }, timeoutSeconds = 90)
            return agyHubBindResult(result)
        }

        internal fun agyHubBinding(plan: RustAgyHubRuntime.Plan): JSONObject =
            call(agyHubPath(plan.runtime.id, "binding"),
                JSONObject().put("execution_id", checkNotNull(plan.ticket).executionId), timeoutSeconds = 90)

        internal fun agyHubBindResult(result: JSONObject): AgyHubBindResult {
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
            require(operation in setOf("stop", "probe", "diagnostics", "reserve-store", "release-store") && generation > 0)
            val body = JSONObject().put("generation", generation)
            if (operation == "probe") body.put("include_account_identity", includeAccountIdentity)
            return call(agyHubPath(runtimeId, operation), body, timeoutSeconds = 12L.takeIf { operation == "probe" })
                .also { check(it.optLong("generation", -1L) == generation) { "Hub binding changed" } }
        }

        internal fun agyHubAuthRequest(runtimeId: String, generation: Long, login: Boolean): Request {
            check(isAlive)
            val action = if (login) "login" else "logout"
            return Request.Builder()
                .url("$baseUrl${agyHubPath(runtimeId, "auth")}?generation=$generation&action=$action")
                .header(authHeaderName, "1")
                .build()
        }

        internal fun agyHubAccounts(generation: Long, action: String, body: JSONObject,
                                    rpc: LocalServerManager.AgyHubRpcBinding, prepareOnly: Boolean = false): JSONObject {
            require(generation > 0 && action in setOf("state", "save", "switch", "clear", "delete"))
            val request = JSONObject().put("generation", generation).put("action", action)
                .put("email", body.optString("email")).put("saveCurrent", body.optBoolean("saveCurrent"))
                .put("force", body.optBoolean("force")).put("prepareOnly", prepareOnly)
                .put("nativeSignedIn", checkNotNull(rpc.loggedIn) { "AGY 原生登录状态尚未确认" })
            rpc.accountIdentity?.let { request.put("expectedAccount", it) }
            val response = call(agyHubPath(rpc.runtimeId, "accounts"), request)
            check(response.getLong("generation") == generation) { "Hub binding changed" }
            return response.getJSONObject("result")
        }

        /** Read the native owner table without starting or probing any CLI. */
        internal fun serviceInventory(): JSONObject =
            call("/api/local/services/inventory", timeoutSeconds = 3).also {
                check(isAlive)
            }

        internal fun retireIfIdle(profile: String): Boolean =
            "runtime-idle-retire-v1" in capabilities &&
                call("/api/local/session-host/idle-retire", JSONObject().put("profile",profile), 8, hostControlHeaders())
                    .optBoolean("accepted")

        internal data class StopIdleResult(val stopped: Int, val busy: Boolean)

        internal fun stopIdleCli(
            provider: String,
            runtimeId: String,
            generation: String,
            profile: String,
            idleAfterMs: Long = 0L,
        ): StopIdleResult {
            if ("cli-stop-idle-v1" !in capabilities) return StopIdleResult(stopped = 0, busy = false)
            val body = JSONObject()
                .put("provider", provider)
                .put("idleAfterMs", idleAfterMs.coerceAtLeast(0L))
            body.put("runtimeId", runtimeId).put("generation", generation).put("profile", profile)
            val resp = call("/api/local/cli/stop-idle", body, 10)
            return StopIdleResult(
                stopped = resp.optInt("stopped", 0),
                busy = resp.optBoolean("busy", false),
            )
        }

        internal fun phoneTicket(profile: String): JSONObject =
            if (serviceOwned) serviceOperation("phoneTicket", profile, JSONObject(), 8)
            else call("/api/local/phone/ticket", JSONObject().put("profile", profile), 5, hostControlHeaders())

        internal fun browserTicket(profile: String): JSONObject =
            if (serviceOwned) serviceOperation("browserTicket", profile, JSONObject(), 8)
            else call("/api/local/browser/ticket", JSONObject().put("profile", profile), 5, hostControlHeaders())

        /** Only the private platform owner can claim or finish a native video export. */
        suspend fun claimVideoJob(workerId: String, kind: String = "export"): JSONObject? =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                call("/api/video/jobs/claim", JSONObject().put("workerId", workerId).put("kind", kind), 15, hostControlHeaders())
                    .optJSONObject("job")
            }

        suspend fun videoJobStatus(jobId: String): JSONObject =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                call("/api/video/jobs/$jobId", timeoutSeconds = 10).getJSONObject("job")
            }

        suspend fun finishVideoJob(jobId: String, receipt: JSONObject): JSONObject =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                call("/api/video/jobs/$jobId/finish", receipt, 15, hostControlHeaders())
            }

        suspend fun getVideoSessionSnapshot(planId: String): JSONObject =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                call("/api/video/sessions/$planId", timeoutSeconds = 10)
            }

        suspend fun getVideoSessionPlan(planId: String): JSONObject? =
            getVideoSessionSnapshot(planId).optJSONObject("plan")

        internal fun publishHostActivity(body:JSONObject):Boolean = call("/api/local/session-host/activity",body,8,hostControlHeaders()).optBoolean("success")

        internal fun nextSessionHostRequest(): JSONObject? = call("/api/local/session-host/next", JSONObject(), 25, hostControlHeaders()).optJSONObject("item")

        internal fun completeSessionHostRequest(id: Long, success: Boolean, result: JSONObject?, error: String?): Boolean =
            call("/api/local/session-host/receipt", JSONObject().put("requestId", id).put("success", success)
                .put("result", result ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL), 10, hostControlHeaders()).optBoolean("accepted")

        internal fun bindVoiceEndpoint(profile:String,slot:String,leaseId:String,endpoint:JSONObject?):JSONObject {
            val payload = JSONObject().put("slot",slot).put("leaseId",leaseId).put("endpoint",endpoint?:JSONObject.NULL)
            return if (serviceOwned) serviceOperation("voiceEndpoint", profile, payload, 12) else
                call("/api/v2/voice/configure",payload, timeoutSeconds=8,
                    headers=hostControlHeaders()+mapOf("X-Agclio-Persistence-Environment" to profile))
        }

        internal fun publishVoiceDevice(profile:String,body:JSONObject):JSONObject =
            if (serviceOwned) serviceOperation("voiceDevice", profile, body, 12)
            else call("/api/v2/voice/device",body,8,hostControlHeaders()+mapOf("X-Agclio-Persistence-Environment" to profile))

        internal suspend fun voiceWorker(profile: String, command: VoiceWorkerCommand, body: JSONObject): JSONObject =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                if (serviceOwned) serviceOperation(command.hostName, profile, body, command.timeoutSeconds + 5)
                else call(command.path, body, command.timeoutSeconds,
                    hostControlHeaders() + mapOf("X-Agclio-Persistence-Environment" to profile))
            }

        internal suspend fun executeScheduledTurn(profile: String, body: JSONObject): JSONObject =
            if (serviceOwned) kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                serviceOperation("scheduleExecute", profile, body, body.getLong("timeoutMs").coerceIn(0, 1_800_000) / 1000 + 35)
            } else kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                check(isAlive) { "Rust host is unavailable" }
                val request = Request.Builder().url(baseUrl + "/api/local/automation/execute")
                    .header(authHeaderName,"1")
                    .header("x-agclio-host-control",checkNotNull(hostControlSecret))
                    .header("X-Agclio-Persistence-Environment",profile)
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                val timeout = (body.getLong("timeoutMs") / 1000L)+30L
                val pending = hostClient.newBuilder().callTimeout(timeout,TimeUnit.SECONDS)
                    .readTimeout(timeout,TimeUnit.SECONDS).build().newCall(request)
                continuation.invokeOnCancellation { pending.cancel() }
                pending.enqueue(object:okhttp3.Callback{
                    override fun onFailure(call:okhttp3.Call,e:IOException) {
                        continuation.resumeWith(Result.failure(e))
                    }
                    override fun onResponse(call:okhttp3.Call,response:okhttp3.Response) {
                        val result=runCatching { response.use {
                            val receipt=JSONObject(it.body?.string().orEmpty())
                            check(it.isSuccessful && receipt.optBoolean("success")) { "Rust scheduled request was not confirmed" }
                            receipt
                        }}
                        continuation.resumeWith(result)
                    }
                })
            }

        internal suspend fun cancelScheduledTurn(profile:String, runId:String): JSONObject =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val payload=JSONObject().put("profile",profile).put("runId",runId)
                if(serviceOwned) serviceOperation("scheduleCancel",profile,payload,20)
                else call("/api/local/automation/cancel",payload,
                    timeoutSeconds=15,headers=hostControlHeaders()+mapOf("X-Agclio-Persistence-Environment" to profile))
            }

        internal suspend fun externalMcp(profile: String, body: JSONObject): JSONObject =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                if (serviceOwned) serviceOperation("externalMcp", profile, body, 45)
                else call("/api/local/external-mcp", body, timeoutSeconds = 40,
                    headers = hostControlHeaders() + mapOf("X-Agclio-Persistence-Environment" to profile))
            }

        internal suspend fun deviceTokenUsage(profile: String, command: JSONObject): JSONObject =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                if (serviceOwned) serviceOperation("deviceTokenUsage", profile, command, 20)
                else call("/api/local/usage/statistics",
                    JSONObject().put("profile", profile).put("command", command),
                    timeoutSeconds = 14, headers = hostControlHeaders() +
                        mapOf("X-Agclio-Persistence-Environment" to profile))
            }

        internal suspend fun pricingCatalog(refresh: Boolean = true, force: Boolean = false): String =
            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                val q = buildList { if (refresh) add("refresh=true"); if (force) add("force=true") }.joinToString("&")
                call(if (q.isEmpty()) "/api/v2/pricing" else "/api/v2/pricing?$q", body = null, timeoutSeconds = 20).toString()
            }

        private fun hostControlHeaders() = mapOf("x-agclio-host-control" to checkNotNull(hostControlSecret))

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
                check(response.isSuccessful && (result.optBoolean("success") || result.optBoolean("ok"))) {
                    result.optString("error").ifBlank { "Rust host request failed: ${response.code}" }
                }
                result
            }
        }

        /** A zero exit after native shutdown attests the shared Host's cleanup. */
        @Synchronized
        internal fun shutdown(): Boolean {
            if (serviceOwner != null) {
                val ctx = checkNotNull(clientContext)
                val observed = RuntimeHostClient.sharedBridgeOwner(ctx)
                if (observed.serviceGeneration != serviceOwner.serviceGeneration ||
                    observed.ownerRequest != serviceOwner.ownerRequest) return false
                RuntimeHostClient.stopSharedBridgeOwner(ctx, serviceOwner)
                val result = RuntimeHostClient.awaitSharedBridge(ctx, serviceOwner, allowStopping = true)
                closing.set(true)
                return result.ownerRequest == serviceOwner.ownerRequest && result.phase == RuntimeSharedBridgePhase.IDLE
            }
            if (isAlive) runCatching { call("/api/shutdown", JSONObject(), timeoutSeconds = 3) }
            return closeProcess()
        }

        @Synchronized
        override fun close() {
            LocalBridgeUnixSockets.unregister(baseUrl, unixSocketPath)
            if (serviceOwned) closing.set(true) else closeProcess()
        }

        private fun closeProcess(): Boolean {
            val handle = checkNotNull(handle)
            if (!closing.compareAndSet(false, true) && processExited) return false
            try {
                if (processExited) return handle.process.exitValue() == 0
                handle.process.outputStream.close()
                // Native owners close in parallel. Allow their longest existing
                // cleanup window (12s), plus HTTP teardown and supervisor reaping.
                if (handle.process.waitFor(15, TimeUnit.SECONDS)) return handle.process.exitValue() == 0
                return false
            } finally {
                if (handle.process.isAlive) {
                    handle.terminateTree()
                    check(handle.process.waitFor(5, TimeUnit.SECONDS)) { "Rust bridge process exit is not confirmed" }
                }
            }
        }
    }

    private val hostClientDelegate = lazy {
        SharedHttpClient.root.newBuilder().proxy(Proxy.NO_PROXY)
            .connectionPool(SharedHttpClient.loopbackConnectionPool)
            .retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(65, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(65, TimeUnit.SECONDS).build()
    }
    private val hostClient by hostClientDelegate

    internal fun evictIdleConnections() {
        SharedHttpClient.loopbackConnectionPool.evictAll()
    }

    // Health probes must not inherit the long app-server RPC timeout,
    // while still tolerating brief Android wake/Doze scheduling jitter.
    internal val healthClient by lazy {
        hostClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    internal val localWsClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .connectionPool(SharedHttpClient.loopbackConnectionPool)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    /** Browser handoff can await the user for ten minutes; the native
     * browser broker owns the deadline, not a phone transport timeout. */
    internal val browserWsClient: OkHttpClient by lazy {
        localWsClient.newBuilder().readTimeout(0, TimeUnit.SECONDS).build()
    }

    fun packaged(context: Context): Boolean = RustProcessRuntime.packaged(context) && executable(context).canExecute()

    /** Verified Rust executable; component commands share the same Rust store as HTTP. */
    fun componentExecutable(context: Context): File {
        check(packaged(context)) { "Rust local bridge is unavailable in this APK" }
        return executable(context)
    }

    internal fun attach(context: Context, owner: RuntimeSharedBridgeConnection): Session {
        require(owner.phase == RuntimeSharedBridgePhase.RUNNING)
        return Session(checkNotNull(owner.baseUrl), checkNotNull(owner.authHeaderName), null,
            capabilities = owner.capabilities, generation = checkNotNull(owner.bridgeGeneration),
            serviceOwner = owner, clientContext = context.applicationContext,
            unixSocketPath = owner.unixSocketPath)
    }

    /** Start the single Android Rust host. Only the private Android runtime Service may call this. */
    fun start(context: Context): Session {
        val app = context.applicationContext
        check(RuntimeHostService.isRuntimeProcess(app)) { "Android Bridge must be started by the private runtime Service" }
        check(packaged(app)) { "Rust local bridge is unavailable in this APK" }
        val home = app.filesDir.canonicalFile
        val projects = File(home, "home/projects")
        check(projects.canonicalFile == projects) { "Shared projects directory must not be redirected" }
        check(projects.isDirectory || projects.mkdirs()) { "Cannot prepare shared projects directory" }
        RustAgyHubRuntime.ownerDirectory(app)
        val token = AuthPreferences.generateRandomToken()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val startMs = SystemClock.elapsedRealtime()
        val cache = app.cacheDir.canonicalFile
        val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val launchFiles = mutableListOf<File>()
        fun privateFile(prefix: String): File = Files.createTempFile(cache.toPath(), prefix, null, privateMode)
            .toFile().also(launchFiles::add)
        val hostControlSecret = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "")
        try {
            val tokenFile = privateFile("rust-bridge-token-").apply { writeText(token) }
            val hostControlFile = privateFile("rust-host-control-").apply { writeText(hostControlSecret) }
            val bootstrap = privateFile("rust-bridge-bootstrap-").apply {
                writeText(JSONObject()
                    .put("version", 1)
                    .put("ownerGeneration", nonce)
                    .put("filesDir", home.path)
                    .put("cacheDir", cache.path)
                    .put("noBackupDir", app.noBackupFilesDir.canonicalPath)
                    .put("nativeLibraryDir", File(app.applicationInfo.nativeLibraryDir).canonicalPath)
                    .put("runtimeCore", checkNotNull(RustProcessRuntime.executable(app)).canonicalPath)
                    .put("bridgeTokenFile", tokenFile.path)
                    .put("hostControlFile", hostControlFile.path)
                    .put("providerSelection", JSONObject()
                        .put("chosen", com.agclio.data.agent.AgentPreferences.hasChosenSync(app))
                        .put("enabled", JSONArray(com.agclio.data.agent.AgentPreferences.enabledSync(app)
                            .map { it.name.lowercase(Locale.ROOT) }))
                        .put("selectable", JSONArray(com.agclio.domain.model.AgentKind.entries
                            .map { it.name.lowercase(Locale.ROOT) })))
                    .toString())
            }
            val argv = listOf(executable(app).absolutePath, "--android-bootstrap", bootstrap.path)
            // Only ordinary child environment entries remain; the launch contract has one authority.
            val env = mapOf("HOME" to home.path, "PATH" to "/system/bin", "WORKSPACE_DIR" to projects.path)
            val spawnStartMs = SystemClock.elapsedRealtime()
            val handle = RuntimeExecutions.start(runtimeId = "app:android",
                owner = RuntimeExecutionOwner(RuntimeExecutionRole.SHARED_BRIDGE)) {
                RustProcessRuntime.start(
                    app,
                    argv,
                    app.filesDir, env, redirectErrorStream = false, ownedTree = true
                )
            }
            val spawnMs = SystemClock.elapsedRealtime() - spawnStartMs
            val process = handle.process
            val stderrTail = StringBuilder()
            Thread({
                runCatching { process.errorStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > 0) {
                            val chunk = String(buffer, 0, n, Charsets.UTF_8)
                            synchronized(stderrTail) {
                                stderrTail.append(chunk)
                                if (stderrTail.length > 4096) {
                                    stderrTail.delete(0, stderrTail.length - 4096)
                                }
                            }
                        }
                    }
                } }
            }, "rust-bridge-stderr").apply { isDaemon = true }.start()
            try {
                val readyStartMs = SystemClock.elapsedRealtime()
                val ready = readReady(handle.process, nonce, 25_000)
                val readyMs = SystemClock.elapsedRealtime() - readyStartMs
                val totalMs = SystemClock.elapsedRealtime() - startMs
                Log.d(TAG, "[RustHostTiming] spawnMs=$spawnMs readyMs=$readyMs totalMs=$totalMs port=${ready.getInt("port")}")
                val header = AuthPreferences.buildFramedHeader(token)
                val mode = ready.optString("mode")
                val caps = ready.optJSONArray("capabilities")
                val capabilities = buildList {
                    if (caps != null) for (i in 0 until caps.length()) {
                        caps.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                    }
                }
                val unixSocket = ready.optString("unixSocket").takeIf { it.isNotBlank() }
                return Session("http://127.0.0.1:${ready.getInt("port")}", header, handle, mode, capabilities,
                    generation = nonce, hostControlSecret = hostControlSecret, unixSocketPath = unixSocket)
            } catch (failure: Exception) {
                handle.terminateTree()
                val tail = synchronized(stderrTail) { stderrTail.toString().trim() }
                if (tail.isNotEmpty() && failure.message?.contains(tail.take(40)) != true) {
                    throw IllegalStateException("${failure.message ?: "Rust local bridge start failed"} | stderr: ${tail.takeLast(600)}", failure)
                }
                throw failure
            }
        } finally {
            launchFiles.forEach { it.delete() }
        }
    }

    private fun executable(context: Context): File = File(context.applicationInfo.nativeLibraryDir, LIBRARY)

    private fun readReady(process: Process, nonce: String, timeoutMs: Long): JSONObject {
        val stream = process.inputStream
        val line = ByteArrayOutputStream()
        val timedOut = AtomicBoolean(false)
        val timeoutTask = readyTimer.schedule({
            if (timedOut.compareAndSet(false, true)) {
                runCatching { process.destroy() }
                runCatching { stream.close() }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS)
        try {
            while (line.size() < READY_LIMIT) {
                when (val byte = stream.read()) {
                    -1 -> throw IOException(
                        if (timedOut.get()) "Rust local bridge did not become ready"
                        else "Rust local bridge closed its readiness pipe"
                    )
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
        } catch (failure: IOException) {
            if (timedOut.get()) throw IOException("Rust local bridge did not become ready", failure)
            throw failure
        } finally {
            timeoutTask.cancel(false)
        }
        throw IOException("Rust local bridge readiness message exceeded its limit")
    }
}
