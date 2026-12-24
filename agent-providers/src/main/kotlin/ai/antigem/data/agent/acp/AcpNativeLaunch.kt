package ai.antigem.data.agent.acp

import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.AgyLocalSandbox
import ai.antigem.data.local.DshLocalRuntime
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
    AcpPreferences.get(app).ensureLegacyRegistryImported()
    val provider = v2Services.resolveAcpProvider(providerId, runtime.id).getOrThrow()
    check(provider.id == providerId && provider.enabled &&
        (provider.detectedRuntimeId == null || provider.detectedRuntimeId == runtime.id)) {
        "ACP provider is unavailable in the selected runtime"
    }
    val cwd = workspace?.takeIf(String::isNotBlank)
        ?: provider.directory.takeIf(String::isNotBlank)
        ?: runtime.homePath
    val directory = RuntimeEnvironments.projectPathForRuntime(app, runtime, cwd)
    check(RuntimeEnvironments.isGuestDirectoryAccessible(app, runtime, directory)) {
        "ACP workspace is not available in the selected runtime"
    }
    val permissions = RustPermissionManager.acpLaunchPermissions(
        context = app,
        providerId = providerId,
        applyPermissionMode = true,
        agyFullAccess = providerId == "agy" && AcpPreferences.get(app).agyFullAccess,
        openCodeMode = if (providerId == "opencode") OpenCodePreferences(app).permissionMode.value else null,
    ).getOrThrow()
    val configured = checkNotNull(provider.command.firstOrNull()) { "Missing native ACP command" }
    val managed = if (providerId == "agy" || providerId == "opencode")
        RuntimeEnvironments.resolveManagedCli(runtime, providerId) else null
    val environment = provider.environment + permissions.extraEnv +
        AgentPersistentStorage.guestAgentEnvironment(app, runtime, profile)
    val executable = managed ?: runtime.resolveExecutable(configured, runtime.homePath, environment)
    if (providerId == "dsh") DshLocalRuntime.requireSupportedBinary(runtime, executable)
    if (providerId == "agy") AgyLocalSandbox.apply(app, runtime)
    check(!AuthPreferences.isRemoteEndpoint() && AgentPersistentStorage.activeProfile(app) == profile &&
        selectedRuntime().identity == runtime.identity) { "ACP launch route changed" }
    val command = listOf(executable) + provider.command.drop(1) + permissions.extraArgs
    RustAcpRuntime.bind(app, runtime, profile, providerId, directory, command, environment)
}
