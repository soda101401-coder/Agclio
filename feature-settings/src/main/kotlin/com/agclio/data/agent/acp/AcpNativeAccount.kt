package com.agclio.data.agent.acp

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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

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

/**
 * Lightweight host-file / environment fallback status probe that does not spawn an ACP process.
 */
internal suspend fun AcpSessionFacade.probeCliAuthStatus(
    provider: AcpProvider,
    hostOnly: Boolean = true,
): AcpCliAuthProbe.CliAuthStatus? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val runtime = RuntimeEnvironments.current(app)
    if (!runtime.isInstalled) return null
    val profile = AgentPersistentStorage.activeProfile(app)
    return if (hostOnly) {
        AcpCliAuthProbe.probeHostStatus(app, runtime, provider, profile)
    } else {
        AcpCliAuthProbe.probeStatus(app, runtime, provider, profile)
    }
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
    context: android.content.Context,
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
    var state = raw["state"].text()
    var accountLabel = raw["accountLabel"].text()
    val accepted = (raw["accepted"] as? JsonPrimitive)?.booleanOrNull == true
    if (state == null || state == "unknown") {
        val fallback = runCatching { AcpCliAuthProbe.probeStatus(context, runtime, provider, profile) }.getOrNull()
        if (fallback != null) {
            state = fallback.state
            if (accountLabel == null) accountLabel = fallback.accountLabel
        }
    }
    return AcpNativeAccountReceipt(this, nativeId, nativeCwd, methods, terminalMethods, state, accountLabel, accepted)
}
