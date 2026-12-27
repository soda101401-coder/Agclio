package ai.antigem.data.remote

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.runAgyNativeAuthStream
import ai.antigem.data.remote.AgyBridgeService.HubUpgradeRejected
import ai.antigem.data.remote.AgyBridgeService.RemoteHubBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal suspend fun AgyBridgeService.remoteHubCall(
    path: String, body: JSONObject? = null, accountOperation: Boolean = false
): JSONObject =
    withContext(Dispatchers.IO) {
        check(RemoteServerManager.usesManagedRustAgy())
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val header = AuthPreferences.currentFramedHeader
        val request = Request.Builder().url("$base/api/agy/hub/$path").apply {
            if (body == null) get() else post(body.toString().toRequestBody("application/json".toMediaType()))
        }.build()
        val http = when {
            accountOperation -> client.newBuilder().retryOnConnectionFailure(false)
                .readTimeout(60, TimeUnit.SECONDS).build()
            path == "login-url" -> fastClient.newBuilder().readTimeout(12, TimeUnit.SECONDS).build()
            else -> fastClient
        }
        http.newCall(request).execute().use { response ->
            val value = JSONObject(response.body?.string().orEmpty())
            check(response.isSuccessful && value.optBoolean("success")) { value.optString("error", "远程 Hub 请求未确认") }
            check(RemoteServerManager.usesManagedRustAgy() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                header == AuthPreferences.currentFramedHeader) { "远程 Hub 连接已变化" }
            value
        }
    }

internal fun AgyBridgeService.isCurrentRemoteHubBindingImpl(binding: RemoteHubBinding, strictAccount: Boolean): Boolean {
    val current = remoteBinding ?: return false
    return binding.selected() && current.selected() &&
        current.generation == binding.generation && current.csrf == binding.csrf &&
        (!strictAccount || current.auth == binding.auth)
}

internal suspend fun AgyBridgeService.currentRemoteHubBindingImpl(): RemoteHubBinding? = remoteBindingLock.withLock {
    val observed = try { observeRemoteHub(remoteHubCall("status")) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    publishRemoteBinding(observed)
    remoteBinding
}

internal fun AgyBridgeService.publishRemoteBinding(observed: RemoteHubBinding?) {
    val previous = remoteBinding
    remoteBinding = observed?.takeIf { it.selected() }
    if (previous != null && previous.selected() && remoteBinding != previous) {
        AgyAccounts.onNativeAccountChanged()
        notifyAgyAccountChanged()
    }
}

internal suspend fun AgyBridgeService.observeRemoteHub(state: JSONObject): RemoteHubBinding? {
    val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val endpoint = AuthPreferences.currentHubUrl
    val framed = AuthPreferences.currentFramedHeader
    val edge = AuthPreferences.edgeHeader()
    if (state.optString("phase") != "starting") return null
    val generation = state.getLong("generation")
    val query = JSONObject().put("generation", generation)
    val probe = remoteHubCall("probe", query)
    val candidate = probe.optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
    val observation = if (probe.has("rpcReady")) {
        if (!probe.optBoolean("rpcReady")) return null
        ai.antigem.data.local.RuntimeBridgeHooks.AgyAuthObservation(
            probe.opt("loggedIn") as? Boolean, probe.opt("accountIdentity") as? String)
    } else {
        ai.antigem.data.remote.services.AgyHubPreviewVerification.verify(endpoint, framed, candidate).also {
            check(remoteHubCall("probe", query).optString("csrfCandidate") == candidate) { "远程 Hub 代际已变化" }
        }
    }
    return RemoteHubBinding(base, framed, endpoint, edge, generation, state.optInt("port").toString(),
        candidate, observation).also { check(it.selected()) { "远程 Hub 代际已变化" } }
}

internal suspend fun AgyBridgeService.remoteRustHubStatus(): AgyHubStatus {
    val observed = currentRemoteHubBinding() ?: run {
        val state = remoteHubCall("status")
        val phase = state.optString("phase")
        return AgyHubStatus(status = when (phase) {
            "failed" -> "error"
            "starting" -> "starting"
            else -> "stopped"
        }, port = state.optInt("port").toString())
    }
    val port = observed.port
    observed.auth.loggedIn?.let {
        currentAuthState = it
        currentAuthChecking = false
    }
    return AgyHubStatus(status = "online", port = port, csrfToken = observed.csrf)
}

internal suspend fun AgyBridgeService.remoteHubAccountsImpl(action: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
    require(action in setOf("state", "save", "delete", "switch", "clear"))
    val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
    val header = AuthPreferences.currentFramedHeader
    fun verifySelection() {
        check(RemoteServerManager.usesManagedRustAgy() && base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
            header == AuthPreferences.currentFramedHeader) { "远程 Hub 连接已变化" }
    }
    fun digest(email: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(email.trim().lowercase(java.util.Locale.ROOT).toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    suspend fun request(observed: RemoteHubBinding, kind: String, args: JSONObject): JSONObject {
        verifySelection()
        val payload = JSONObject(args.toString()).put("generation", observed.generation).put("action", kind)
            .put("nativeSignedIn", observed.auth.loggedIn == true)
        observed.auth.accountIdentity?.let { payload.put("expectedAccount", it) }
        return remoteHubCall("accounts", JSONObject().put("csrf", observed.csrf).put("request", payload), accountOperation = true)
    }
    fun checkedState(value: JSONObject, observed: RemoteHubBinding): JSONObject {
        val current = value.optJSONObject("current")
        val nativeLoggedIn = observed.auth.loggedIn
        if (value.optBoolean("success") && current != null && nativeLoggedIn != null &&
            (current.optBoolean("signedIn") != nativeLoggedIn ||
                (nativeLoggedIn && (current.optString("email").isBlank() ||
                    digest(current.optString("email")) != observed.auth.accountIdentity)))) {
            value.put("supported", false)
            current.put("signedIn", nativeLoggedIn).put("saved", false)
            current.remove("email")
            current.put("error", "原生认证与远程账户文件不一致")
        }
        return value
    }
    val before = checkNotNull(observeRemoteHub(remoteHubCall("status"))) { "远程 Hub 原生账户尚未确认" }
    if (action in setOf("switch", "clear")) remoteBindingLock.withLock { remoteBinding = null }
    val args = if (action == "save") JSONObject(body.toString()).also {
        if (it.has("expectedSaveEmail")) {
            val expected = it.optString("expectedSaveEmail")
            it.remove("expectedSaveEmail")
            val expectedEndpoint = it.optString("expectedSaveEndpoint")
            val expectedHeader = it.optString("expectedSaveHeaderDigest")
            it.remove("expectedSaveEndpoint")
            it.remove("expectedSaveHeaderDigest")
            val headerDigest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(header.orEmpty().toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
            if (expectedEndpoint != base || expectedHeader != headerDigest || expected.isBlank() ||
                before.auth.loggedIn != true || digest(expected) != before.auth.accountIdentity)
                return@withContext JSONObject().put("success", false).put("error", "account_changed")
        }
    } else body
    val response = request(before, action, args)
    val value = response.getJSONObject("result")
    if (!value.optBoolean("success")) return@withContext value
    if (action !in setOf("switch", "clear")) return@withContext checkedState(value, before)
    clearRemoteCsrfToken()
    val generation = response.getLong("generation")
    val expected = if (action == "switch") digest(body.optString("email")) else null
    if (generation == before.generation) {
        val unchanged = checkNotNull(observeRemoteHub(remoteHubCall("status"))) { "远程 Hub 账户状态未确认" }
        check(unchanged.generation == generation && (if (expected == null) unchanged.auth.loggedIn == false
            else unchanged.auth.loggedIn == true && unchanged.auth.accountIdentity == expected)) { "远程 Hub 账户切换未确认" }
        return@withContext checkedState(value, unchanged)
    }
    val verified = withTimeoutOrNull(30_000L) {
        while (true) {
            verifySelection()
            val observed = try { observeRemoteHub(remoteHubCall("status")) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (observed != null && observed.generation == generation &&
                (if (expected == null) observed.auth.loggedIn == false
                 else observed.auth.loggedIn == true && observed.auth.accountIdentity == expected)) return@withTimeoutOrNull observed
            kotlinx.coroutines.delay(500)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }
    if (verified == null) return@withContext JSONObject().put("success", false)
        .put("error", "账户文件已更新，但远程原生登录尚未确认；请检查登录状态")
    checkedState(request(verified, "state", JSONObject()).getJSONObject("result"), verified)
}

internal suspend fun AgyBridgeService.managedAuthRpcImpl(
    expected: LocalServerManager.AgyHubRpcBinding?, login: Boolean, profile: String?
): JSONObject? {
    val request: Request
    val local = LocalServerManager.ownsAgyHub()
    val generation: Long
    val runtimeId: String?
    val current: () -> Boolean
    if (local) {
        val binding = expected ?: checkNotNull(LocalServerManager.currentAgyHubRpcBinding())
        generation = binding.generation
        runtimeId = binding.runtimeId
        current = { LocalServerManager.isCurrentAgyHubRpcBinding(binding) }
        request = LocalServerManager.agyHubAuthRequest(binding, login)
    } else {
        if (!RemoteServerManager.usesManagedRustAgy()) return null
        val binding = checkNotNull(remoteBinding?.takeIf { it.selected() } ?: currentRemoteHubBinding()) {
            "Remote Hub authentication binding unavailable"
        }
        generation = binding.generation
        runtimeId = null
        current = { isCurrentRemoteHubBinding(binding, strictAccount = false) }
        val status = remoteHubCall("status")
        check(current() && status.getLong("generation") == generation) { "Remote Hub binding changed" }
        if (!status.optBoolean("authRpcSupported")) return null
        val action = if (login) "login" else "logout"
        request = Request.Builder().url("${binding.base}/api/agy/hub/auth?generation=$generation&action=$action")
            .header(binding.header, "true").apply {
                binding.edge?.let { (name, value) -> header(name, value) }
            }.build()
    }
    if (profile != null && RustPublicServices.hasSharedBridgeCapability("agy-native-auth-stream-v2")) {
        // Both AGY chat and ACP now negotiate one native auth route. Old remote
        // hosts keep their existing native transport; never retry a started login.
        val receipt = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = 90)
            .runAgyNativeAuthStream(if (login) "login" else "logout", profile, runtimeId,
                mayDispatch = current, expectedGeneration = generation) { url -> _loginUrlEvents.tryEmit(url) }
        check(current() && receipt.generation == generation) { "Hub authentication binding changed" }
        return JSONObject().put("success", true).put("generation", receipt.generation)
            .put("response", receipt.native)
    }
    val result = try {
        // Current local hosts return the native RPC result directly. Older remote
        // hosts may still wait for a second confirmation.
        withTimeoutOrNull(if (!login) 35_000L else if (local) 125_000L else 260_000L) {
            hubSocketMessages(request, current).first { message ->
                check(current() && message.getLong("generation") == generation) { "Hub authentication binding changed" }
                if (login && message.optString("type") == "url") {
                    message.getString("url").takeIf { it.isNotBlank() }?.let { _loginUrlEvents.emit(it) }
                }
                message.optString("type") == "result"
            }
        } ?: error("Hub authentication timed out")
    } catch (rejected: HubUpgradeRejected) {
        // An HTTP response before upgrade proves the native auth socket never ran.
        if (!local && current() && rejected.code in setOf(400, 404, 405, 426)) return null
        throw rejected
    }
    check(result.optBoolean("success")) { result.optString("error", "Hub authentication not confirmed") }
    return result
}

internal suspend fun AgyBridgeService.beginLegacyRemoteLoginFeedbackImpl() {
    clearNativeLoginFeedback()
    val binding = checkNotNull(remoteBinding?.takeIf { it.selected() })
    val query = JSONObject().put("generation", binding.generation)
    val attempt = remoteHubCall("begin-login", query).getLong("attempt")
    query.put("attempt", attempt).put("wait", true)
    observeLoginUrl({ isCurrentRemoteHubBinding(binding, strictAccount = false) }) {
        val result = remoteHubCall("login-url", query)
        check(result.getLong("generation") == binding.generation && result.getLong("attempt") == attempt)
        result.optString("url").takeIf { !result.isNull("url") && it.isNotBlank() }
    }
}

private fun AgyBridgeService.observeLoginUrl(current: () -> Boolean, read: suspend () -> String?) {
    nativeLoginFeedback = loginFeedbackScope.launch {
        withTimeoutOrNull(120_000L) {
            while (current()) {
                val url = try { read() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: java.io.IOException) { null }
                catch (_: Exception) { return@withTimeoutOrNull }
                if (url != null) {
                    if (current()) _loginUrlEvents.emit(url)
                    return@withTimeoutOrNull
                }
                kotlinx.coroutines.delay(250)
            }
        }
    }
}

internal suspend fun AgyBridgeService.forwardLoginCallbackImpl(
    callbackUrl: String,
    httpBaseUrl: String
): Result<String> = withContext(Dispatchers.IO) {
    try {
        val payload = JSONObject().put("url", callbackUrl.trim()).toString()
        val rawRequest = Request.Builder()
            .url("${httpBaseUrl.trimEnd('/')}/api/auth/forward-callback")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        val request = if (AuthPreferences.isRemoteEndpoint()) {
            runCatching {
                RustPublicServices.routeSharedBridge(
                    rawRequest,
                    RustPublicServices.sharedBridgeScope(),
                    AgclioSessionClient.CAPABILITY,
                )
            }.getOrDefault(rawRequest)
        } else {
            rawRequest
        }
        client.newCall(request).execute().use { response ->
            val obj = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            if (obj?.optBoolean("success", false) == true) {
                Result.success(obj.optString("message", "Sign-in forwarded"))
            } else {
                Result.failure(Exception(obj?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"))
            }
        }
    } catch (e: Exception) {
        Result.failure(e)
    }
}
