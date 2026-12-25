package ai.antigem.data.local

import android.content.Context
import android.system.Os
import org.json.JSONObject

/** Selected Android environment identity, sampled without launching an executor or CLI. */
internal class AndroidRuntimeBinding(context: Context, private val ownerGeneration: String) {
    private val app = context.applicationContext
    private data class Scope(
        val profile: String,
        val runtimeId: String,
        val installIdentity: String?,
        val installed: Boolean,
        val executorRevision: Long,
    )

    private var previous: Scope? = null
    private var revision = 0L

    @Synchronized
    fun observe(): JSONObject {
        val runtime = RuntimeEnvironments.current(app)
        val profile = AgentPersistentStorage.configuredProfile(app)
        val identity = when (runtime) {
            is RuntimeEnvironment.IndependentLinux ->
                LinuxMaintenanceTransaction.environmentIdentity(app, runtime.distro)
            is RuntimeEnvironment.Termux ->
                if (runtime.isInstalled) Os.stat(runtime.homePath).let { "${it.st_dev}:${it.st_ino}" } else null
            else -> Os.stat(app.filesDir.path).let { "${it.st_dev}:${it.st_ino}" }
        }
        val headless = RuntimeSharedBridgeScope.selected.value
        headless?.confirm(app)
        val scope = Scope(profile, runtime.id, identity, runtime.isInstalled,
            headless?.executorRevision ?: LinuxEnvironmentManager.executorChanges.value)
        if (scope != previous) {
            revision++
            previous = scope
        }
        return JSONObject().put("ownerGeneration", ownerGeneration).put("revision", revision)
            .put("profile", scope.profile).put("runtimeId", scope.runtimeId)
            .put("installIdentity", scope.installIdentity ?: JSONObject.NULL)
            .put("installed", scope.installed).put("executorRevision", scope.executorRevision)
    }

    /** Both pre-launch and receipt checks must match the Rust owner's capture. */
    fun matches(stamp: JSONObject): Boolean {
        val current = observe()
        return current.getString("ownerGeneration") == stamp.getString("ownerGeneration") &&
            current.getLong("revision") == stamp.getLong("revision") &&
            current.getString("profile") == stamp.getString("profile") &&
            current.getString("runtimeId") == stamp.getString("runtimeId")
    }
}
