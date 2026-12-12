package ai.antigem.data.agent.acp

import ai.antigem.core.resources.R
import android.app.Application
import android.util.Base64
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RustAcpSocket
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.AcpConnection
import ai.antigem.protocol.acp.AcpRpcException
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import ai.antigem.data.agent.acp.AcpChatBackend.*
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str

/** Account evidence from the owning native session, independent of the settings selection. */
internal fun AcpChatBackend.sessionAgyAccountImpl(session: SessionState): AgyAcpAccount? {
    val record = session.transcript
    if (record.provider.id != "agy") return null
    val runtimeId = record.runtimeId ?: RuntimeEnvironments.appRuntime(app).id
    val auth = record.authentication ?: return null
    val state = auth.str("state")
    val email = accountIdentity(auth, legacyEmail = true)
    val verified = session.connected && state == "authenticated" &&
        email != null && email == record.accountIdentity
    return AgyAcpAccount(runtimeId, state.takeIf { session.connected || it == "unauthenticated" },
        email.takeIf { verified }, offersGoogleLogin = false, canLogout = false,
        version = null, verifiedSession = verified)
}

internal suspend fun AcpChatBackend.activeAgyAccountClient(runtime: RuntimeEnvironment): AcpClient? =
    withContext(Dispatchers.Main.immediate) {
        val key = agyTransportKey(runtime, "")
        val existing = if (agyTransports.containsKey(key) && !agyAuthBusy(runtime.id)) {
            agyTransportLocks.getValue(key).withLock {
                agyTransports[key]?.client?.takeIf { it.isOpen }
            }
        } else null
        existing ?: agyTransports.values.firstNotNullOfOrNull {
            it.client?.takeIf { client -> it.key.runtimeId == runtime.id && client.isOpen }
        }
    }

internal suspend fun AcpChatBackend.probeAgyAccountImpl(targetRuntimeId: String? = null): AgyAcpAccount {
    val owner = targetRuntimeId ?: RuntimeEnvironments.current(app).id
    val runtime = checkNotNull(RuntimeEnvironments.byId(app, owner)) { "原运行环境不可用。" }
    executionUnavailable(runtime)?.let { error(it) }
    val existing = activeAgyAccountClient(runtime)
    val client = withContext(Dispatchers.Main.immediate) {
        val transport = agyTransports.values.firstOrNull { it.client === existing }
        existing?.takeUnless { transport != null && discardIdleRejectedAgyTransport(transport, includeUnverified = true) }
    } ?: return nativeAgyAccount(owner, "status").also { publishAgyAccount(it) }
    return withContext(Dispatchers.IO) {
        var verificationError: String? = null
        val auth = try { readAgyAuthStatus(client) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            verificationError = "无法确认 AGY 账号状态，请刷新或在原生终端检查。"
            null
        }
        checkAgyAccountRuntime(runtime)
        if (auth != null) withContext(Dispatchers.Main.immediate) {
            agyTransports.values.firstOrNull { it.client === client }?.let { transport ->
                transport.authentication = auth
                transportMembers(transport).keys.forEach { id -> updateAuth(id, auth) }
            }
        }
        val state = auth?.str("state")
        val email = auth?.let { accountIdentity(it, legacyEmail = true) }
        // Only real connected conversations supply session verification.
        // Account discovery never creates a temporary native conversation.
        val verified = state == "authenticated" && email != null &&
            sessions.value.values.any { session ->
                sessionAgyAccount(session)?.let {
                    it.runtimeId == owner && it.email == email && it.verifiedSession
                } == true
            }
        accountSnapshot(client, owner, auth, state, verified).copy(verificationError = verificationError)
    }.also { publishAgyAccount(it) }
}

internal fun AcpChatBackend.publishAgyAccount(next: AgyAcpAccount) {
    // This flow is the selected environment's settings/account view, not a
    // shared account cache for all live ACP sessions.
    if (AuthPreferences.currentRemoteMode || RuntimeEnvironments.current(app).id != next.runtimeId) return
    val previous = mutableAgyAcpAccount.value
    if (previous?.runtimeId != next.runtimeId || previous?.email != next.email || previous?.state != next.state) {
        quotaJob?.cancel()
        mutableQuota.value = QuotaState()
    }
    mutableAgyAcpAccount.value = next
}

internal fun AcpChatBackend.rpcCode(failure: AcpRpcException): Int? =
    ((failure.error as? JsonObject)?.get("code") as? JsonPrimitive)?.intOrNull

internal suspend fun AcpChatBackend.readAgyAuthStatus(client: AcpClient): JsonObject? =
    try { client.authenticationStatus() } catch (failure: AcpRpcException) {
        when (rpcCode(failure)) {
            -32601 -> null
            else -> throw failure
        }
    }

internal fun AcpChatBackend.accountSnapshot(client: AcpClient, runtimeId: String, auth: JsonObject?, state: String?, verified: Boolean = false) =
    accountSnapshot(client.initialization, runtimeId, auth, state, verified)

// Cold account RPCs and connected ACP sessions expose the same native
// initialization and authentication results.
internal fun AcpChatBackend.accountSnapshot(init: JsonObject, runtimeId: String, auth: JsonObject?,
    state: String?, verified: Boolean = false): AgyAcpAccount {
    val browserMethods = (init["authMethods"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .filter { it["type"] == null || it["type"] == JsonPrimitive("agent") }
    val offersLogin = browserMethods.any { it["id"] == JsonPrimitive("oauth-personal") }
    return AgyAcpAccount(runtimeId, state,
        auth?.takeIf { state != "unauthenticated" }?.let { accountIdentity(it, legacyEmail = true) },
        offersLogin, init.obj("agentCapabilities")?.obj("auth")?.obj("logout") != null,
        init.obj("agentInfo")?.str("version"), verified,
        offersEnterpriseLogin = browserMethods.any { it["id"] == JsonPrimitive("oauth-business") })
}

internal fun AcpChatBackend.beginAgyAuthentication(): String {
    val runtimeId = RuntimeEnvironments.current(app).id
    check(!agyAuthBusy(runtimeId) && !AgyAccounts.busyForRuntime(runtimeId)) { "AGY 账号操作正在进行" }
    val affected = sessions.value.values.filter {
        it.transcript.provider.usesManagedAgyAccount && it.transcript.runtimeId == runtimeId
    }
    check(!AgyAccounts.replyRunningForRuntime(runtimeId) && affected.none {
        it.busy || it.generating
    }) { "请先结束当前环境正在运行的 AGY 任务" }
    val id = UUID.randomUUID().toString()
    agyAuthOperations[runtimeId] = id
    closeAgyTransports(runtimeId)
    affected.forEach { disconnect(it.transcript.conversation.id) }
    mutableAgyAcpAccount.value = null
    mutableAgyLoginUrl.value = null
    quotaJob?.cancel()
    mutableQuota.value = QuotaState()
    if (sessionQuota.value.runtimeId == runtimeId) clearSessionQuota()
    return id
}

internal suspend fun AcpChatBackend.applySelectedAgyReleaseImpl(origin: ai.antigem.data.local.RuntimeEnvironmentIdentity,
    startIfStopped: Boolean = false) =
    withContext(Dispatchers.Main.immediate) {
        check(RuntimeEnvironments.current(app).identity == origin) { "运行环境已切换，请重新检查" }
        val operation = beginAgyAuthentication()
        AgyAccounts.versionChanging = true
        try {
            withContext(NonCancellable) {
                ai.antigem.data.local.LocalServerManager.applySelectedAgyRelease(app, origin, startIfStopped)
            }
            Unit
        } finally {
            AgyAccounts.versionChanging = false
            finishAgyTerminalLogin(operation)
        }
    }

internal fun AcpChatBackend.finishAgyTerminalLoginImpl(id: String) {
    val runtimeId = agyAuthOperations.entries.firstOrNull { it.value == id }?.key ?: return
    if (agyAuthOperations.remove(runtimeId, id) && RuntimeEnvironments.current(app).id == runtimeId)
        mutableAgyLoginUrl.value = null
}

/** Account-only operations use the same native ACP connection as chats. */
internal suspend fun AcpChatBackend.nativeAgyAccount(runtimeId: String, action: String,
    authMethod: String = "oauth-personal",
    onDiagnostic: (String) -> Unit = {}): AgyAcpAccount = withContext(Dispatchers.IO) {
    val runtime = checkNotNull(RuntimeEnvironments.byId(app, runtimeId)) { "原运行环境不可用。" }
    executionUnavailable(runtime)?.let { error(it) }
    val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
    val result = nativeAccountOperation(runtime, provider, "", action, applyPermissionMode = false,
        authMethod = authMethod, onAuthUrl = onDiagnostic, onDiagnostic = onDiagnostic)
    val init = checkNotNull(result.obj("initialization")) { "AGY 未返回原生初始化结果" }
    val auth = result.obj("authentication")
    val statusError = result["statusError"]?.let {
        (it as? JsonObject)?.str("message") ?: (it as? JsonPrimitive)?.contentOrNull
    }
    val inferredState = auth?.str("state") ?: when {
        statusError != null -> null
        action == "login" -> "authenticated"
        action == "logout" -> "unauthenticated"
        else -> null
    }
    checkAgyAccountRuntime(runtime)
    accountSnapshot(init, runtimeId, auth, inferredState).copy(
        verificationError = statusError)
}

internal fun AcpChatBackend.checkAgyAccountRuntime(runtime: RuntimeEnvironment) {
    val current = RuntimeEnvironments.byId(app, runtime.id)
    check(current != null && current.identity == runtime.identity && current.isInstalled &&
        !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()) {
        "原运行环境不可用"
    }
}

internal suspend fun AcpChatBackend.nativeAccountOperation(runtime: RuntimeEnvironment, provider: AcpProvider,
    selection: String, action: String, applyPermissionMode: Boolean = true,
    authMethod: String = "oauth-personal",
    onAuthUrl: (String) -> Unit = {},
    onDiagnostic: (String) -> Unit = {}): JsonObject {
    val transport = launch(runtime, provider, selection, applyPermissionMode = applyPermissionMode,
        accountMutation = action == "login" || action == "logout")
    var pushedAuthStatus: JsonObject? = null
    val connection = AcpConnection(
        transport,
        onNotification = { envelope ->
            val method = envelope.str("method")
            if (method == "auth/status_update" || method == "_auth/status_update") {
                envelope.obj("params")?.let { pushedAuthStatus = it }
            }
            if (action == "login") {
                extractSignInUrlFromJson(envelope)?.let(onAuthUrl)
            }
        },
        onPermission = { permissionResult(null) },
        onDiagnostic = onDiagnostic,
        onElicitation = if (action == "login") { message ->
            val params = message.obj("params")
            if (params?.str("mode") == "url") {
                extractSignInUrlFromJson(params)?.let(onAuthUrl)
                buildJsonObject { put("action", "accept") }
            } else {
                buildJsonObject { put("action", "decline") }
            }
        } else null,
        urlElicitation = action == "login",
    )
    try {
        val client = AcpClient.initialize(
            connection,
            supportsTerminalAuth = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio,
        )
        val authRpcResult = when (action) {
            "login" -> client.authenticate(authMethod)
            "logout" -> {
                client.logout()
                null
            }
            else -> null
        }
        if (action == "login") {
            authRpcResult?.let { extractSignInUrlFromJson(it) }?.let(onAuthUrl)
            val authObj = authRpcResult as? JsonObject
            if (authObj?.get("success") == JsonPrimitive(false)) {
                val detail = authObj.str("message")
                    ?: authObj.str("error")
                    ?: authObj.str("reason")
                    ?: "认证未完成，请重试或改用终端登录"
                throw java.io.IOException("登录失败：$detail")
            }
        }
        var statusError: JsonElement? = null
        val protocolAuth = try {
            client.authenticationStatus() ?: pushedAuthStatus
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AcpRpcException) {
            if (action != "probe" && rpcCode(failure) != -32601) statusError = failure.error
            pushedAuthStatus
        } catch (failure: Exception) {
            if (action == "probe") throw failure
            statusError = JsonPrimitive(failure.message ?: "ACP 账户状态不可用")
            pushedAuthStatus
        }
        val rawAuth = protocolAuth ?: if (
            AcpCliAuthProbe.identifyCli(provider) == AcpCliAuthProbe.CliFamily.CODEBUDDY
        ) {
            runCatching { client.requestExtension("_codebuddy.ai/getUserInfo") }
                .getOrNull()
                ?.let(::parseCodeBuddyUserInfoAuth)
        } else null
        val auth = rawAuth ?: if (action == "login" && statusError == null) {
            val identity = authRpcResult?.let(::extractAcpAuthIdentity)
            val authObj = authRpcResult as? JsonObject
            val explicitSuccess = authObj?.get("success") == JsonPrimitive(true) ||
                authObj?.get("authenticated") == JsonPrimitive(true)
            // ACP v1 `authenticate` returns `{}` (or user metadata) on success; only `success == false` fails.
            if (identity != null || explicitSuccess || authObj != null) {
                buildJsonObject {
                    put("state", "authenticated")
                    if (!identity.isNullOrBlank()) put("email", identity)
                }
            } else null
        } else null
        return buildJsonObject {
            put("initialization", client.initialization)
            put("authentication", auth ?: JsonNull)
            statusError?.let { put("statusError", it) }
        }
    } finally {
        connection.close()
    }
}

internal suspend fun AcpChatBackend.signInAgyImpl(methodId: String = "oauth-personal"): AgyAcpAccount = withContext(Dispatchers.Main.immediate) {
    require(methodId in setOf("oauth-personal", "oauth-business")) { "不支持此 AGY 浏览器登录方式" }
    val runtimeId = RuntimeEnvironments.current(app).id
    val operation = beginAgyAuthentication()
    try {
        nativeAgyAccount(runtimeId, "login", authMethod = methodId) { line ->
            googleSignInUrl(line)?.let { url ->
                scope.launch {
                    if (agyAuthOperations[runtimeId] == operation && RuntimeEnvironments.current(app).id == runtimeId) {
                        mutableAgyLoginUrl.value = url
                    }
                }
            }
        }.also { publishAgyAccount(it) }
    } finally {
        finishAgyTerminalLogin(operation)
    }
}

internal suspend fun AcpChatBackend.signOutAgyImpl(): AgyAcpAccount = withContext(Dispatchers.Main.immediate) {
    val runtimeId = RuntimeEnvironments.current(app).id
    val operation = beginAgyAuthentication()
    try {
        nativeAgyAccount(runtimeId, "logout").also { publishAgyAccount(it) }
    } finally {
        finishAgyTerminalLogin(operation)
    }
}

internal fun AcpChatBackend.googleSignInUrl(line: String): String? {
    val pattern = Regex("""https://accounts\.google\.com/[^\s"'<>\u001b]+""")
    return pattern.findAll(line).map { it.value }.firstOrNull { url ->
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        uri?.scheme == "https" && uri.host == "accounts.google.com" && uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)
    }
}

internal fun AcpChatBackend.probeCacheKey(runtimeId: String, providerId: String) = "$runtimeId:$providerId"

internal fun AcpChatBackend.cacheProbe(runtimeId: String, providerId: String, probe: Probe): Probe {
    mutableProviderProbes.update { it + (probeCacheKey(runtimeId, providerId) to probe) }
    return probe
}

internal fun AcpChatBackend.parseAuthMethodEnv(element: JsonElement?): Map<String, String> = when (element) {
    is JsonObject -> element.entries.mapNotNull { (k, v) ->
        val value = (v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        if (k.isBlank()) null else k to value
    }.toMap()
    is JsonArray -> element.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val value = obj.str("value") ?: return@mapNotNull null
        name to value
    }.toMap()
    else -> emptyMap()
}

internal fun AcpChatBackend.parseProbeResult(
    result: JsonObject,
    cliFallback: AcpCliAuthProbe.CliAuthStatus? = null,
): Probe {
    val init = checkNotNull(result.obj("initialization")) { "ACP 未返回原生初始化结果" }
    val auth = result.obj("authentication")
    val methods = (init["authMethods"] as? JsonArray).orEmpty().mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val metaTerminal = obj.obj("_meta")?.obj("terminal-auth")
        val rawType = obj.str("type")?.takeIf { it.isNotBlank() }
        val type = when {
            rawType == "terminal" || rawType == "terminal-auth" -> "terminal"
            rawType == null && metaTerminal != null -> "terminal"
            else -> rawType ?: "agent"
        }
        val name = obj.str("name")?.takeIf { it.isNotBlank() }
            ?: metaTerminal?.str("label")?.takeIf { it.isNotBlank() }
            ?: id
        val desc = obj.str("description").orEmpty()
        val argsSource = (obj["args"] as? JsonArray) ?: (metaTerminal?.get("args") as? JsonArray)
        val args = argsSource.orEmpty().mapNotNull { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
        val env = parseAuthMethodEnv(obj["env"] ?: metaTerminal?.get("env"))
        val command = metaTerminal?.str("command")?.takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
        AuthMethod(
            id = id,
            name = name,
            description = desc,
            type = type,
            args = args,
            env = env,
            command = command,
        )
    }
    val authCaps = init.obj("agentCapabilities")?.obj("auth")
    val canLogout = authCaps?.obj("logout") != null
    val supportsProtocolAuthStatus = authCaps?.obj("status") != null
    val protocolState = auth?.str("state")
    val effectiveState = protocolState ?: cliFallback?.state
    val effectiveLabel = auth?.let { accountIdentity(it, legacyEmail = true) }
        ?: cliFallback?.accountLabel?.takeIf { effectiveState.equals("authenticated", ignoreCase = true) }
    return Probe(
        protocol = init["protocolVersion"].toString(),
        version = init.obj("agentInfo")?.str("version"),
        authState = effectiveState,
        offersLogin = methods.isNotEmpty(),
        authMethods = methods,
        canLogout = canLogout,
        accountLabel = effectiveLabel,
        supportsProtocolAuthStatus = supportsProtocolAuthStatus,
    )
}

internal fun AcpChatBackend.extractSignInUrl(line: String): String? = extractAcpSignInUrl(line)

internal fun AcpChatBackend.extractSignInUrlFromJson(element: JsonElement): String? = extractAcpSignInUrl(element)

internal suspend fun AcpChatBackend.resolveCliFallback(
    runtime: RuntimeEnvironment,
    provider: AcpProvider,
    result: JsonObject,
): AcpCliAuthProbe.CliAuthStatus? {
    if (result.obj("authentication")?.str("state") != null) return null
    val directory = runCatching { resolveDirectory(provider.directory, runtime) }.getOrDefault(runtime.homePath)
    val mergedEnv = runCatching { launchConfig(runtime, provider, directory, applyPermissionMode = false).environment }
        .getOrDefault(provider.environment)
    return AcpCliAuthProbe.probeStatus(runtime, provider, mergedEnv, context = app)
}

/** Recheck CLI credentials cheaply when they can confirm login; otherwise ask the native Agent. */
internal suspend fun AcpChatBackend.refreshProviderAuthImpl(provider: AcpProvider): Probe = withContext(Dispatchers.IO) {
    val runtime = RuntimeEnvironments.current(app)
    executionUnavailable(runtime)?.let { error(it) }
    val updated = refreshAcpAuthStatus(
        cached = cachedProbe(runtime.id, provider.id),
        checkCli = { AcpCliAuthProbe.probeStatus(runtime, provider, provider.environment, context = app) },
        checkNative = { nativeProviderProbe(runtime, provider) },
    )
    cacheProbe(runtime.id, provider.id, updated)
}

internal suspend fun AcpChatBackend.probeImpl(provider: AcpProvider): Probe = withContext(Dispatchers.IO) {
    val runtime = RuntimeEnvironments.current(app)
    executionUnavailable(runtime)?.let { error(it) }
    cacheProbe(runtime.id, provider.id, nativeProviderProbe(runtime, provider))
}

internal suspend fun AcpChatBackend.nativeProviderProbe(runtime: RuntimeEnvironment, provider: AcpProvider): Probe {
    val result = nativeAccountOperation(runtime, provider, provider.directory, "probe")
    return parseProbeResult(result, resolveCliFallback(runtime, provider, result))
}

internal suspend fun AcpChatBackend.signInProviderImpl(
    provider: AcpProvider,
    methodId: String,
    onAuthUrl: (String) -> Unit = {},
): Probe = withContext(Dispatchers.IO) {
    val runtime = RuntimeEnvironments.current(app)
    executionUnavailable(runtime)?.let { error(it) }
    val urlLock = Any()
    var lastUrl: String? = null
    fun emitUrl(url: String) {
        val shouldEmit = synchronized(urlLock) {
            if (url != lastUrl) {
                lastUrl = url
                true
            } else false
        }
        if (shouldEmit) onAuthUrl(url)
    }
    val result = nativeAccountOperation(
        runtime = runtime,
        provider = provider,
        selection = provider.directory,
        action = "login",
        applyPermissionMode = false,
        authMethod = methodId,
        onAuthUrl = ::emitUrl,
    ) { line ->
        extractSignInUrl(line)?.let(::emitUrl)
    }
    val fallback = resolveCliFallback(runtime, provider, result)
    cacheProbe(runtime.id, provider.id, parseProbeResult(result, fallback))
}

internal suspend fun AcpChatBackend.signOutProviderImpl(provider: AcpProvider): Probe = withContext(Dispatchers.IO) {
    val runtime = RuntimeEnvironments.current(app)
    executionUnavailable(runtime)?.let { error(it) }
    val result = nativeAccountOperation(
        runtime = runtime,
        provider = provider,
        selection = provider.directory,
        action = "logout",
        applyPermissionMode = false,
    )
    val fallback = resolveCliFallback(runtime, provider, result)
    cacheProbe(runtime.id, provider.id, parseProbeResult(result, fallback))
}

/**
 * Build the shell command for ACP v1 `auth.terminal` login (or manual interactive login fallback).
 * Per ACP v1 spec, terminal auth runs the configured agent invocation with `method.args` appended
 * and `method.env` overriding same-named base environment variables.
 */
internal suspend fun AcpChatBackend.buildTerminalLoginCommandImpl(
    runtime: RuntimeEnvironment,
    provider: AcpProvider,
    method: AuthMethod? = null,
): String = withContext(Dispatchers.IO) {
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    val envNameRegex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    val workdir = runCatching { resolveDirectory(provider.directory, runtime) }.getOrDefault(runtime.homePath)
    val baseEnv = buildMap {
        provider.environment.forEach { (k, v) -> if (envNameRegex.matches(k)) put(k, v) }
        method?.env?.forEach { (k, v) -> if (envNameRegex.matches(k)) put(k, v) }
    }
    val withTermux = AcpCliAuthProbe.withTermuxBrowserIfAvailable(runtime, workdir, baseEnv)
    val mergedEnv = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX &&
        !withTermux.containsKey("DISPLAY") && !withTermux.containsKey("WAYLAND_DISPLAY")
    ) {
        withTermux + ("DISPLAY" to ":0")
    } else withTermux
    val exports = mergedEnv.entries.joinToString("; ") { (k, v) -> "export $k=${shellQuote(v)}" }
    fun wrapKeepOpenOnFailure(execCmd: String): String {
        val runCmd = execCmd.removePrefix("exec ")
        val errNotice = shellQuote("\n[Agclio] 登录命令已退出，已保留终端以便查看报错或手动操作。\n\n")
        return "$runCmd; __st=\$?; if [ \"\$__st\" -ne 0 ]; then printf '%s' $errNotice; exec \"\${SHELL:-/bin/sh}\" -i; fi"
    }
    if (method != null && (method.command.isNotEmpty() || provider.command.isNotEmpty())) {
        val targetCommand = if (method.command.isNotEmpty()) method.command else provider.command
        val rawBin = targetCommand.first()
        val resolvedBin = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX) {
            // Independent Linux launches via `/bin/sh -c` with full guest PATH already injected;
            // avoid spawning an extra PRoot/Crest container solely for `command -v`.
            rawBin
        } else if (rawBin.startsWith("/") &&
            runCatching { RuntimeEnvironments.guestHostFile(app, runtime, rawBin)?.exists() == true }.getOrDefault(false)
        ) {
            rawBin
        } else {
            runCatching { runtime.resolveExecutable(rawBin, workdir, mergedEnv) }.getOrDefault(rawBin)
        }
        val fullCommand = AcpCliAuthProbe.terminalCommandForAuthMethod(
            providerCommand = provider.command,
            methodCommand = method.command,
            methodArgs = method.args,
            resolvedBin = resolvedBin,
        )
        val execCmd = wrapKeepOpenOnFailure(
            RuntimeEnvironments.nativeCliPtyCommand(runtime, fullCommand.first(), fullCommand.drop(1))
        )
        if (exports.isNotBlank()) "$exports; $execCmd" else execCmd
    } else {
        val loginSpec = AcpCliAuthProbe.resolveTerminalLoginSpec(runtime, provider, workdir, mergedEnv, context = app)
        if (loginSpec != null && loginSpec.command.isNotEmpty()) {
            val execCmd = wrapKeepOpenOnFailure(
                RuntimeEnvironments.nativeCliPtyCommand(
                    runtime,
                    loginSpec.command.first(),
                    loginSpec.command.drop(1),
                )
            )
            val banner = loginSpec.hint?.let { "printf '%s' ${shellQuote(it)}" }
            listOfNotNull(exports.takeIf { it.isNotBlank() }, banner, execCmd).joinToString("; ")
        } else {
            val message = AcpCliAuthProbe.manualTerminalHint(provider)
            val banner = "printf '%s' ${shellQuote(message)}"
            listOf(exports, banner, "exec \"\${SHELL:-/bin/sh}\" -i").filter { it.isNotBlank() }.joinToString("; ")
        }
    }
}

internal suspend fun AcpChatBackend.refreshAgentAccount(id: String, executor: Executor, client: AcpClient) {
    val revision = executor.authRevision
    val connectionRevision = executor.connectionRevision
    val auth = if (state(id).transcript.provider.id == "agy") readAgyAuthStatus(client)
        else try { client.authenticationStatus() } catch (_: AcpRpcException) { null }
    if (executors[id] === executor && executor.connectionRevision == connectionRevision && executor.authRevision == revision) {
        if (auth != null) updateAuth(id, auth)
        else change(id) { it.copy(transcript = it.transcript.copy(authentication = null)) }
    }
}

internal fun AcpChatBackend.updateAuth(id: String, auth: JsonObject) {
    val record = stateOrNull(id)?.transcript ?: return
    if (record.provider.id == "agy") {
        val runtimeId = runtimeForSession(id)?.id
        val previous = mutableAgyAcpAccount.value?.takeIf { it.runtimeId == runtimeId }
        if (previous != null && !agyAuthBusy(runtimeId) && record.runtimeId == runtimeId) {
            val authState = auth.str("state")
            val email = auth.takeIf { authState != "unauthenticated" }?.let { accountIdentity(it, legacyEmail = true) }
            publishAgyAccount(previous.copy(state = authState, email = email,
                verifiedSession = previous.verifiedSession && authState == "authenticated" && previous.email == email))
        }
    }
    change(id) { state ->
        val transcript = state.transcript
        state.copy(transcript = transcript.copy(
            authentication = auth,
            accountIdentity = transcript.accountIdentity ?: accountIdentity(auth, transcript.provider.id == "agy"),
        ))
    }
}

internal suspend fun AcpChatBackend.checkAccount(id: String, refreshAgy: Boolean = false) {
    val transcript = state(id).transcript
    if (transcript.provider.usesManagedAgyAccount) check(!agyAuthBusy(transcript.runtimeId)) { "AGY 账号操作正在进行" }
    if (transcript.provider.usesManagedAgyAccount && transcript.provider.id != "agy") {
        val executor = executors[id] ?: error("ACP 会话已关闭")
        if (refreshAgy) {
            check(!AgyAccounts.busy.value) { "AGY 正在切换账号，请稍后重试" }
            executor.verifiedAgyGeneration = AgyAccounts.executionGeneration
            executor.verifiedAgyAccount = try {
                AgyAccounts.currentForExecution()?.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        check(!AgyAccounts.busy.value) { "AGY 正在切换账号，请稍后重试" }
        check(executor.verifiedAgyGeneration == AgyAccounts.executionGeneration) { "AGY 账号已切换，请重新确认并连接" }
        val account = executor.verifiedAgyAccount
        check(transcript.accountIdentity == null || transcript.accountIdentity == account) {
            "当前 AGY 账号与该会话绑定的账号不同"
        }
        if (transcript.accountIdentity == null && account != null) change(id, persist = true) {
            it.copy(transcript = it.transcript.copy(accountIdentity = account))
        }
        return
    }
    val auth = transcript.authentication
    check(auth != null || transcript.accountIdentity == null) { "无法确认已绑定的 ACP 账号" }
    if (auth == null) return
    if (auth.str("state") == "unauthenticated") {
        if (transcript.provider.id == "agy") {
            mutableAgyAcpAccount.value?.takeIf { it.runtimeId == runtimeForSession(id)?.id }?.let {
                publishAgyAccount(it.copy(state = "unauthenticated", email = null, verifiedSession = false))
            }
        }
        error("请先在 Agent 账号管理中登录，再连接 ACP")
    }
    val expected = transcript.accountIdentity
    val current = accountIdentity(auth, transcript.provider.id == "agy")
    check(expected == null || expected == current) { "当前 ACP 账号与该会话绑定的账号不同" }
}

internal fun AcpChatBackend.accountIdentity(auth: JsonObject, legacyEmail: Boolean = false): String? {
    if (auth.str("state") == "unauthenticated") return null
    val account = (auth["accounts"] as? JsonArray)?.filterIsInstance<JsonObject>()
        ?.firstOrNull { it["active"] == JsonPrimitive(true) }
    if (account != null) {
        val email = account.str("email") ?: return null
        return if (legacyEmail) email else listOf(email, account["organization"]?.toString().orEmpty()).joinToString("|")
    }
    return if (legacyEmail) auth.str("email")?.takeIf { it.isNotBlank() } else null
}

private val ACP_AUTH_URL_KEYS = listOf(
    "authUrl",
    "auth_url",
    "loginUrl",
    "login_url",
    "authorizeUrl",
    "authorize_url",
    "verificationUriComplete",
    "verification_uri_complete",
    "verificationUri",
    "verification_uri",
    "url",
    "uri",
    "link",
)

internal fun extractAcpSignInUrl(line: String): String? {
    val pattern = Regex("""https?://[^\s"'<>\u001b\])}]+""")
    return pattern.findAll(line).map { it.value.trimEnd('.', ',', ';') }.firstOrNull { url ->
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val scheme = uri?.scheme
        val host = uri?.host
        uri != null && uri.userInfo == null && !host.isNullOrBlank() &&
            (scheme == "https" || (scheme == "http" && host in setOf("127.0.0.1", "localhost")))
    }
}

internal fun extractAcpSignInUrl(element: JsonElement, depth: Int = 0): String? {
    if (depth > 8) return null
    return when (element) {
        is JsonPrimitive -> if (element.isString) extractAcpSignInUrl(element.content) else null
        is JsonObject -> {
            for (key in ACP_AUTH_URL_KEYS) {
                element[key]?.let { value ->
                    extractAcpSignInUrl(value, depth + 1)?.let { return it }
                }
            }
            for ((key, value) in element) {
                if (key == "jsonrpc" || key == "method" || key == "id" || key in ACP_AUTH_URL_KEYS) continue
                extractAcpSignInUrl(value, depth + 1)?.let { return it }
            }
            null
        }
        is JsonArray -> {
            for (item in element) {
                extractAcpSignInUrl(item, depth + 1)?.let { return it }
            }
            null
        }
        else -> null
    }
}

private val ACP_AUTH_IDENTITY_KEYS = listOf(
    "userNickname",
    "nickname",
    "userName",
    "username",
    "displayName",
    "email",
    "account",
    "login",
    "uid",
    "userId",
    "name",
)

internal fun extractAcpAuthIdentity(element: JsonElement, depth: Int = 0): String? {
    if (depth > 4) return null
    val obj = element as? JsonObject ?: return null
    for (key in ACP_AUTH_IDENTITY_KEYS) {
        val value = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        if (!value.isNullOrBlank()) return value
    }
    for (nestedKey in listOf("user", "userInfo", "account", "data", "profile")) {
        obj[nestedKey]?.let { nested ->
            extractAcpAuthIdentity(nested, depth + 1)?.let { return it }
        }
    }
    return null
}

internal fun parseCodeBuddyUserInfoAuth(element: JsonElement): JsonObject? {
    val obj = element as? JsonObject ?: return null
    val loggedInFlag = (obj["isLoggedIn"] as? JsonPrimitive)?.booleanOrNull
        ?: (obj["loggedIn"] as? JsonPrimitive)?.booleanOrNull
        ?: (obj["authenticated"] as? JsonPrimitive)?.booleanOrNull
    val hasToken = listOf("token", "accessToken", "access_token").any { key ->
        val top = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() == true
        val nested = (obj["data"] as? JsonObject)?.get(key)?.let {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.isNotBlank() == true
        } == true
        top || nested
    }
    val identity = extractAcpAuthIdentity(obj)
    val authenticated = when {
        loggedInFlag == false -> false
        loggedInFlag == true -> true
        hasToken || identity != null -> true
        else -> false
    }
    return buildJsonObject {
        put("state", if (authenticated) "authenticated" else "unauthenticated")
        if (authenticated && !identity.isNullOrBlank()) put("email", identity)
    }
}
