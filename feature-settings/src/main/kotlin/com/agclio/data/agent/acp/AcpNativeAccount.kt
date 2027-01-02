package com.agclio.data.agent.acp

import android.content.Context
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.ProviderId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class AcpCliAuthStatus(
    val state: String,
    val accountLabel: String? = null,
)

internal data class AcpNativeSignInMethod(val id: String, val name: String, val description: String?)

internal data class AcpNativeTerminalMethod(
    val id: String,
    val name: String,
    val description: String?,
    val args: List<String>,
)

internal class AcpNativeAccountTarget(
    val profile: String,
    val providerId: String,
    val runtimeId: String,
    val runtime: RuntimeEnvironment,
    val provider: AcpProvider,
    val client: AgclioV2ServicesClient,
    val isCurrent: () -> Boolean,
)

internal data class AcpNativeAccountReceipt(
    val target: AcpNativeAccountTarget,
    val executionId: String,
    val cwd: String,
    val methods: List<AcpNativeSignInMethod>,
    val terminalMethods: List<AcpNativeTerminalMethod> = emptyList(),
    val state: String?,
    val accountLabel: String?,
    val accepted: Boolean,
)

private const val NATIVE_ACP_AUTH_TIMEOUT_SECONDS = 135L
private val nativeAcpSignIn = Mutex()

private val PROBE_PATH_ENV_KEYS = setOf(
    "CODEBUDDY_CONFIG_DIR",
    "CODEX_HOME",
    "CLAUDE_CONFIG_DIR",
    "DSH_HOME",
    "GH_CONFIG_DIR",
    "XDG_DATA_HOME",
    "XDG_CONFIG_HOME",
)

private fun hostPathForGuest(
    context: Context,
    runtime: RuntimeEnvironment,
    guestPath: String,
): String? {
    val trimmed = guestPath.trim()
    if (trimmed.isEmpty()) return null
    val homeGuest = runtime.homePath.trimEnd('/')
    val expanded = when {
        trimmed == "~" && homeGuest.isNotEmpty() -> homeGuest
        trimmed.startsWith("~/") && homeGuest.isNotEmpty() -> "$homeGuest/${trimmed.removePrefix("~/")}"
        else -> trimmed
    }
    return runCatching {
        RuntimeEnvironments.guestHostFile(context, runtime, expanded)?.absolutePath
    }.getOrNull()
}

private fun familyHostExtraDirs(
    context: Context,
    runtime: RuntimeEnvironment,
    provider: AcpProvider,
    guestEnv: Map<String, String>,
): List<String> {
    val homeGuest = runtime.homePath.trimEnd('/')
    if (homeGuest.isBlank()) return emptyList()
    val reg = provider.registryId?.trim()?.lowercase().orEmpty()
    val bin = provider.command.firstOrNull()?.substringAfterLast('/')?.trim()?.lowercase().orEmpty()
    val name = provider.name.trim().lowercase()
    val guestDirs = buildList {
        when {
            reg in setOf("codebuddy", "codebuddy-code") || bin in setOf("codebuddy", "cbc") || "codebuddy" in name -> {
                guestEnv["CODEBUDDY_CONFIG_DIR"]?.let(::add)
                add("$homeGuest/.codebuddy")
                guestEnv["XDG_DATA_HOME"]?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { add("$it/codebuddy") }
                add("$homeGuest/.local/share/codebuddy")
            }
            reg in setOf("deepseek-harness", "dsh") || bin in setOf("dsh", "dsh-acp") || "deepseek" in name -> {
                guestEnv["DSH_HOME"]?.let(::add)
                add("$homeGuest/.dsh")
            }
            reg in setOf("claude-acp", "claude") || bin in setOf("claude", "claude-agent-acp", "claude-code-acp") -> {
                guestEnv["CLAUDE_CONFIG_DIR"]?.let(::add)
                add("$homeGuest/.claude")
            }
            reg == "gemini" || bin == "gemini" -> {
                add("$homeGuest/.gemini")
            }
            reg in setOf("codex", "codex-acp") || bin in setOf("codex", "codex-acp") -> {
                guestEnv["CODEX_HOME"]?.let(::add)
                add("$homeGuest/.codex")
            }
            reg in setOf("qwen-code", "qwen") || bin == "qwen" -> {
                add("$homeGuest/.qwen")
            }
            reg == "kimi" || bin == "kimi" -> {
                add("$homeGuest/.kimi")
            }
            reg == "opencode" || bin == "opencode" -> {
                guestEnv["XDG_DATA_HOME"]?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { add("$it/opencode") }
                add("$homeGuest/.local/share/opencode")
            }
            reg == "github-copilot" || bin == "copilot" -> {
                guestEnv["XDG_CONFIG_HOME"]?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let {
                    add("$it/github-copilot")
                    add("$it/gh")
                }
                guestEnv["GH_CONFIG_DIR"]?.let(::add)
                add("$homeGuest/.config/github-copilot")
                add("$homeGuest/.config/gh")
            }
        }
    }
    return guestDirs.mapNotNull { hostPathForGuest(context, runtime, it) }.distinct()
}

private fun JsonObjectBuilder.putCliProbeHints(
    context: Context,
    runtime: RuntimeEnvironment?,
    provider: AcpProvider,
    profile: String,
    hostOnly: Boolean? = null,
) {
    provider.registryId?.takeIf { it.isNotBlank() }?.let { put("registryId", it) }
    provider.name.takeIf { it.isNotBlank() }?.let { put("name", it) }
    if (provider.command.isNotEmpty()) {
        put("command", buildJsonArray { provider.command.forEach { add(JsonPrimitive(it)) } })
    }
    val guestEnv = if (runtime != null) {
        runCatching {
            AgentPersistentStorage.guestAgentEnvironment(context, runtime, profile)
        }.getOrDefault(emptyMap()) + provider.environment
    } else {
        provider.environment
    }
    val probeEnv = if (runtime != null) {
        guestEnv.mapValues { (k, v) ->
            if (k in PROBE_PATH_ENV_KEYS) hostPathForGuest(context, runtime, v) ?: v else v
        }
    } else {
        guestEnv
    }
    if (probeEnv.isNotEmpty()) {
        put("env", buildJsonObject { probeEnv.forEach { (k, v) -> put(k, v) } })
    }
    if (runtime != null) {
        val hostHome = runtime.homePath.takeIf { it.startsWith('/') }?.let {
            hostPathForGuest(context, runtime, it) ?: it
        }
        hostHome?.let { put("homePath", it) }
        val extraDirs = familyHostExtraDirs(context, runtime, provider, guestEnv)
        if (extraDirs.isNotEmpty()) {
            put("extraDirs", buildJsonArray { extraDirs.forEach { add(JsonPrimitive(it)) } })
        }
    }
    hostOnly?.let { put("hostOnly", it) }
}

/**
 * Lightweight Rust-side fallback status probe (env + credential files on the executing host)
 * that works in both local and remote modes and projects the result into `AuthCatalog`.
 */
internal suspend fun AcpSessionFacade.probeCliAuthStatus(
    provider: AcpProvider,
    hostOnly: Boolean = true,
): AcpCliAuthStatus? {
    val isRemote = AuthPreferences.isRemoteEndpoint()
    val runtime = if (isRemote) null else RuntimeEnvironments.current(app).takeIf { it.isInstalled }
    if (!isRemote && runtime == null) return null
    val profile = if (isRemote) AgentPersistentStorage.DEFAULT_PROFILE else AgentPersistentStorage.activeProfile(app)
    val runtimeId = runtime?.id ?: "remote"
    val bridge = RustPublicServices.sharedBridgeScope()
    val generation = if (isRemote) null else LocalServerManager.rustHostConnection().generation
    if (!isRemote && generation == null) return null
    fun stillOwned() = AuthPreferences.isRemoteEndpoint() == isRemote &&
        (isRemote || (RuntimeEnvironments.current(app).identity == runtime!!.identity &&
            AgentPersistentStorage.activeProfile(app) == profile &&
            LocalServerManager.rustHostConnection().generation == generation)) &&
        RustPublicServices.sharedBridgeScope() == bridge
    if (!stillOwned()) return null
    val client = AgclioV2ServicesClient.forPinnedSharedBridge()
    val params = buildJsonObject {
        put("providerId", provider.id)
        putCliProbeHints(app, runtime, provider, profile, hostOnly = hostOnly)
    }
    val raw = runCatching {
        client.providerAuthAction(
            ProviderId.ACP,
            "probe_cli_auth",
            params,
            profile = profile,
            runtimeId = runtimeId,
            mayDispatch = ::stillOwned,
            allowHostWake = false,
        ).getOrNull() as? JsonObject
    }.getOrNull() ?: return null
    val state = (raw["state"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) ?: return null
    val label = (raw["accountLabel"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    return AcpCliAuthStatus(state, label)
}

/**
 * Stop any cached native ACP execution for [providerId] in the active runtime/profile so
 * post-login probes and chat sessions spawn fresh processes that load the new credentials.
 */
internal suspend fun AcpSessionFacade.recycleNativeSignIn(providerId: String) {
    if (AuthPreferences.isRemoteEndpoint()) return
    val runtime = RuntimeEnvironments.current(app)
    if (!runtime.isInstalled || !runtime.supportsStdio) return
    val profile = AgentPersistentStorage.activeProfile(app)
    if (LocalServerManager.rustHostConnection().generation == null) return
    val bridge = RustPublicServices.sharedBridgeScope()
    val generation = LocalServerManager.rustHostConnection().generation
    fun stillOwned() = !AuthPreferences.isRemoteEndpoint() &&
        RuntimeEnvironments.current(app).identity == runtime.identity &&
        AgentPersistentStorage.activeProfile(app) == profile &&
        RustPublicServices.sharedBridgeScope() == bridge &&
        LocalServerManager.rustHostConnection().generation == generation
    if (!stillOwned()) return
    val client = AgclioV2ServicesClient.forPinnedSharedBridge()
    val params = buildJsonObject { put("providerId", providerId) }
    runCatching {
        client.providerAuthAction(
            ProviderId.ACP,
            "recycle",
            params,
            profile = profile,
            runtimeId = runtime.id,
            mayDispatch = ::stillOwned,
            allowHostWake = false,
        )
    }
}

internal suspend fun AcpSessionFacade.discoverNativeSignIn(
    provider: AcpProvider,
    forceRestart: Boolean = false,
): AcpNativeAccountReceipt {
    val runtime = RuntimeEnvironments.current(app)
    val profile = AgentPersistentStorage.activeProfile(app)
    fun stillSelected() = !AuthPreferences.isRemoteEndpoint() &&
        RuntimeEnvironments.current(app).identity == runtime.identity &&
        AgentPersistentStorage.activeProfile(app) == profile
    check(stillSelected() && runtime.isInstalled && runtime.supportsStdio) { "Select an installed ACP environment" }
    LocalServerManager.prepareLocalChatHost(app)
    val bridge = RustPublicServices.sharedBridgeScope()
    val generation = LocalServerManager.rustHostConnection().generation
    fun stillOwned() = stillSelected() && RustPublicServices.sharedBridgeScope() == bridge &&
        LocalServerManager.rustHostConnection().generation == generation
    check(stillOwned()) { "ACP sign-in scope changed" }
    val client = AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds = NATIVE_ACP_AUTH_TIMEOUT_SECONDS)
    if (forceRestart) {
        runCatching {
            client.providerAuthAction(
                ProviderId.ACP,
                "recycle",
                buildJsonObject { put("providerId", provider.id) },
                profile = profile,
                runtimeId = runtime.id,
                mayDispatch = ::stillOwned,
                allowHostWake = false,
            )
        }
    }
    val target = AcpNativeAccountTarget(profile, provider.id, runtime.id, runtime, provider, client, ::stillOwned)
    val cwd = provider.directory.takeIf { it.startsWith('/') } ?: runtime.projectsPath.takeIf { it.startsWith('/') }
        ?: runtime.homePath
    return target.request(app, "methods", cwd)
}

internal suspend fun AcpSessionFacade.signInNative(
    receipt: AcpNativeAccountReceipt,
    method: AcpNativeSignInMethod,
): AcpNativeAccountReceipt = nativeAcpSignIn.withLock {
    check(receipt.target.isCurrent() && receipt.methods.any { it.id == method.id }) { "ACP sign-in method or scope changed" }
    // No automatic replay or owner substitution, even after a failed browser/agent flow.
    receipt.target.request(app, "authenticate", receipt.cwd, receipt.executionId, method.id)
}

private suspend fun AcpNativeAccountTarget.request(
    context: Context,
    action: String,
    cwd: String,
    execution: String? = null,
    methodId: String? = null,
): AcpNativeAccountReceipt {
    val params = buildJsonObject {
        put("providerId", providerId)
        put("cwd", cwd)
        execution?.let { put("executionId", it) }
        methodId?.let { put("methodId", it) }
        putCliProbeHints(context, runtime, provider, profile, hostOnly = false)
    }
    val raw = client.providerAuthAction(ProviderId.ACP, action, params, profile = profile,
        runtimeId = runtimeId, mayDispatch = isCurrent).getOrThrow() as? JsonObject
        ?: error("Missing native ACP account receipt")
    fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    val nativeId = requireNotNull(raw["executionId"].text())
    val nativeCwd = requireNotNull(raw["cwd"].text()).also { check(it.startsWith('/')) }
    check(isCurrent() && raw["profile"].text() == profile.removePrefix("shared:") &&
        raw["runtimeId"].text() == runtimeId && raw["providerId"].text() == providerId &&
        (execution == null || nativeId == execution && nativeCwd == cwd)) { "ACP sign-in owner changed" }
    val methods = (raw["methods"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull {
        val id = it["id"].text() ?: return@mapNotNull null
        AcpNativeSignInMethod(id, it["name"].text() ?: id, it["description"].text())
    }
    val terminalMethods = (raw["terminalMethods"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull {
        val id = it["id"].text() ?: return@mapNotNull null
        val args = (it["args"] as? JsonArray).orEmpty().mapNotNull { arg -> arg.text() }
        AcpNativeTerminalMethod(id, it["name"].text() ?: id, it["description"].text(), args)
    }
    val state = raw["state"].text()
    val accountLabel = raw["accountLabel"].text()
    val accepted = (raw["accepted"] as? JsonPrimitive)?.booleanOrNull == true
    return AcpNativeAccountReceipt(this, nativeId, nativeCwd, methods, terminalMethods, state, accountLabel, accepted)
}
