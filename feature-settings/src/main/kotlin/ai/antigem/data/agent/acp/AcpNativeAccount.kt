package ai.antigem.data.agent.acp

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.ProviderId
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

internal class AcpNativeAccountTarget(
    val profile: String,
    val providerId: String,
    val runtimeId: String,
    val client: AgclioV2ServicesClient,
    val isCurrent: () -> Boolean,
)

internal data class AcpNativeAccountReceipt(
    val target: AcpNativeAccountTarget,
    val executionId: String,
    val cwd: String,
    val methods: List<AcpNativeSignInMethod>,
    val state: String?,
    val accountLabel: String?,
    val accepted: Boolean,
)

private val nativeAcpSignIn = Mutex()

internal suspend fun AcpSessionFacade.discoverNativeSignIn(provider: AcpProvider): AcpNativeAccountReceipt {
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
    val target = AcpNativeAccountTarget(profile, provider.id, runtime.id, AgclioV2ServicesClient.forPinnedSharedBridge(), ::stillOwned)
    val cwd = provider.directory.takeIf { it.startsWith('/') } ?: runtime.projectsPath.takeIf { it.startsWith('/') }
        ?: runtime.homePath
    return target.request("methods", cwd)
}

internal suspend fun AcpSessionFacade.signInNative(
    receipt: AcpNativeAccountReceipt,
    method: AcpNativeSignInMethod,
): AcpNativeAccountReceipt = nativeAcpSignIn.withLock {
    check(receipt.target.isCurrent() && receipt.methods.any { it.id == method.id }) { "ACP sign-in method or scope changed" }
    // No automatic replay or owner substitution, even after a failed browser/agent flow.
    receipt.target.request("authenticate", receipt.cwd, receipt.executionId, method.id)
}

private suspend fun AcpNativeAccountTarget.request(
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
    return AcpNativeAccountReceipt(this, nativeId, nativeCwd, methods, raw["state"].text(),
        raw["accountLabel"].text(), (raw["accepted"] as? JsonPrimitive)?.booleanOrNull == true)
}
