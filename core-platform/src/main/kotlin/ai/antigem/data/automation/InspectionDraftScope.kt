package ai.antigem.data.automation

import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LinuxMaintenanceTransaction
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File

/** Caller supplies a current registered project row, not free-form path input. Call on IO and
 * recheck before saving. An identically named replacement project is not the same project. */
fun captureInspectionDraftScope(
    context: Context,
    registeredProjectPath: String,
    agentId: String,
): InspectionDraftScope? = runCatching {
    val app = context.applicationContext
    require(!AuthPreferences.isRemoteEndpoint())
    val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return null
    val profile = AgentPersistentStorage.configuredProfile(app)
    require(runtime.isInstalled)
    val runtimeProof = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(app, runtime.distro))
    val host = File(RustPublicServices.projectPath(app, registeredProjectPath, allowRoot = false))
    val project = Os.lstat(host.path)
    require(OsConstants.S_ISDIR(project.st_mode))
    val guest = RuntimeEnvironments.projectPathForRuntime(app, runtime, host.path)
    require(!AuthPreferences.isRemoteEndpoint() &&
        RuntimeEnvironments.current(app).id == runtime.id &&
        AgentPersistentStorage.configuredProfile(app) == profile &&
        LinuxMaintenanceTransaction.environmentIdentity(app, runtime.distro) == runtimeProof)
    InspectionDraftScope(profile, "${runtime.id}@$runtimeProof",
        "${project.st_dev}:${project.st_ino}", guest, agentId)
}.getOrNull()
