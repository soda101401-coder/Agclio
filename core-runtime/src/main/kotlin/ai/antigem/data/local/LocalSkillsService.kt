package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Existing Go installations keep their complete skill-management contract.
 * Only an independent Linux environment without a Go bridge uses the Rust
 * guest catalog. Do not confuse the Android host HOME with the guest HOME.
 */
object LocalSkillsService {
    @Volatile private var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }

    suspend fun list(agent: String): String? =
        request("/list", JSONObject().put("agent", agent).toString())

    suspend fun request(path: String, body: String): String? = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext null
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        val runtime = RuntimeEnvironments.current(context)
        val distro = RuntimeEnvironments.independentDistro(runtime) ?: return@withContext null
        if (LocalServerManager.hasServerScript(context)) return@withContext null
        check(runtime.isInstalled && LocalServerManager.rustHostAvailable(context)) {
            "Selected Linux environment or Rust host is unavailable"
        }
        // Never send a partially migrated operation to a missing Go service.
        check(path in setOf("/list", "/assign", "/remove", "/inspect", "/install", "/update")) {
            "This extension operation has not yet been migrated to the Rust guest service"
        }
        LinuxEnvironmentLease.use(context, distro).use {
            val root = LinuxEnvironmentManager.rootfs(context, distro)
            // PRoot derives HOME from the guest passwd entry. Only accept the
            // same /root location used by the existing independent bridge.
            check(runtime.homePath == "/root" &&
                LinuxSystemBindings.guestIdentity(root, emptyMap())["HOME"] == runtime.homePath) {
                "Guest HOME is not supported by the shared skills catalog"
            }
            val session = LocalServerManager.ensureRustHost(context)
            check("guest-skills-catalog-v1" in session.capabilities) {
                "Rust host lacks guest skills management"
            }
            fun current() = LocalServerManager.isCurrentRustHost(session) &&
                RuntimeEnvironments.current(context).identity == runtime.identity
            check(current()) { "Runtime or host changed; reopen extensions" }
            val payload = JSONObject(body)
                .put("container", distro.container).put("operation", path.removePrefix("/"))
            fun call(data: JSONObject): JSONObject {
                check(current()) { "Runtime or host changed; reopen extensions" }
                return session.call("/api/local/extensions/skills", data).also {
                    check(current()) { "Runtime or host changed; refresh extensions before continuing" }
                }
            }
            if (path in setOf("/inspect", "/install", "/update")) {
                val source = if (path == "/update") {
                    val previous = call(JSONObject(payload.toString()).put("operation", "source")).getJSONObject("source")
                    payload.put("expected_source", previous)
                    SkillRepositoryDownload.Source(previous.getString("repo"), previous.getString("ref"), previous.getString("path"))
                } else SkillRepositoryDownload.parse(payload.getString("source"))
                SkillRepositoryDownload.fetch(context, source).use { archive ->
                    payload.put("archive", archive.token).put("repo", source.repo)
                        .put("reference", source.ref).put("subpath", source.subpath)
                    call(payload).toString()
                }
            } else call(payload).toString()
        }
    }
}
