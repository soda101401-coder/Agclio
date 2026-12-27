package ai.antigem.data.agent.acp

import ai.antigem.data.session.ProviderId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.AgyLocalSandbox
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentIdentity
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustAcpRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.AgclioV2ServicesClient
import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Android owns the executable launch plan; Rust owns ACP I/O, process and session. */
suspend fun prepareAcpNativeLaunch(
    app: Application,
    v2Services: AgclioV2ServicesClient,
    profile: String,
    providerId: String,
    workspace: String?,
    retainedRuntimeId: String? = null,
): RustAcpRuntime.Bound? = withContext(Dispatchers.IO) {
    if (AuthPreferences.isRemoteEndpoint()) return@withContext null
    check(AgentPersistentStorage.activeProfile(app) == profile) { "ACP storage profile changed" }
    fun selectedRuntime(): RuntimeEnvironment = if (retainedRuntimeId == null) RuntimeEnvironments.current(app)
        else checkNotNull(RuntimeEnvironments.byId(app, retainedRuntimeId)) { "Saved ACP runtime is not installed" }
    val runtime = selectedRuntime()
    check(runtime.isInstalled && runtime.supportsStdio) { "The selected ACP runtime cannot run stdio" }
    val provider = v2Services.resolveAcpProvider(providerId, runtime.id).getOrThrow()
    check(provider.id == providerId && provider.enabled) {
        "ACP provider is unavailable in the selected runtime"
    }
    val cwd = workspace?.takeIf(String::isNotBlank)
        ?: provider.directory.takeIf(String::isNotBlank)
        ?: runtime.homePath
    val directory = RuntimeEnvironments.projectPathForRuntime(app, runtime, cwd)
    check(RuntimeEnvironments.isGuestDirectoryAccessible(app, runtime, directory)) {
        "ACP workspace is not available in the selected runtime"
    }
    val openCodeMode = if (providerId == "opencode") {
        val defaults = v2Services.getProviderDefaults(ProviderId.OPENCODE, profile, runtime.id).getOrThrow()
        ((defaults?.get("options") as? JsonObject)?.get("permission") as? JsonPrimitive)?.contentOrNull ?: "ask"
    } else null
    val permissions = RustPermissionManager.acpLaunchPermissions(
        context = app,
        providerId = providerId,
        applyPermissionMode = true,
        agyFullAccess = providerId == "agy" && AcpPreferences.get(app).agyFullAccess,
        openCodeMode = openCodeMode,
    ).getOrThrow()
    val configured = checkNotNull(provider.command.firstOrNull()) { "Missing native ACP command" }
    // The selected protocol may use a separate ACP adapter (e.g. codex-acp).
    // Resolve the configured executable, never the ordinary provider CLI ID.
    val managed = configured.takeIf { '/' !in it }?.let { RuntimeEnvironments.resolveManagedCli(runtime, it) }
    val environment = provider.environment + permissions.extraEnv +
        AgentPersistentStorage.guestAgentEnvironment(app, runtime, profile) +
        if (providerId == "opencode") mapOf("OPENCODE_CONFIG" to
            AgentPersistentStorage.guestOpenCodeConfigFile(app, runtime, profile)) else emptyMap()
    val executable = managed ?: runtime.resolveExecutable(configured, runtime.homePath, environment)
    if (providerId == "agy") AgyLocalSandbox.apply(app, runtime, profile)
    check(!AuthPreferences.isRemoteEndpoint() && AgentPersistentStorage.activeProfile(app) == profile &&
        selectedRuntime().identity == runtime.identity) { "ACP launch route changed" }
    val command = listOf(executable) + provider.command.drop(1) + permissions.extraArgs
    RustAcpRuntime.bind(app, runtime, profile, providerId, directory, command, environment)
}
