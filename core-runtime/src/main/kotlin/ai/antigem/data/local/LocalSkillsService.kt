package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Existing Go installations keep their complete skill-management contract.
 * Termux and independent Linux without a Go bridge use the same Rust
 * catalog contract with explicit runtime layouts. Remote Go remains compatible.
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
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val termux = runtime is RuntimeEnvironment.Termux
        if (!termux && distro == null) return@withContext null
        if (LocalServerManager.hasServerScript(context)) return@withContext null
        check(runtime.isInstalled && LocalServerManager.rustHostAvailable(context)) {
            "Selected Linux environment or Rust host is unavailable"
        }
        // Never send a partially migrated operation to a missing Go service.
        check(path in setOf("/list", "/assign", "/remove", "/inspect", "/install", "/update")) {
            "This extension operation has not yet been migrated to the Rust guest service"
        }
        val lease = distro?.let { LinuxEnvironmentLease.use(context, it) }
        try {
            if (distro != null) {
                val root = LinuxEnvironmentManager.rootfs(context, distro)
                check(runtime.homePath == "/root" &&
                    LinuxSystemBindings.guestIdentity(root, emptyMap())["HOME"] == runtime.homePath) {
                    "Guest HOME is not supported by the shared skills catalog"
                }
            } else {
                check(java.io.File(runtime.homePath).canonicalFile ==
                    java.io.File(context.filesDir.canonicalFile, "home")) { "Unexpected Termux HOME" }
            }
            val binding = PublicServiceBinding.acquire(context, "guest-skills-catalog-v1", runtime.identity)
            val payload = JSONObject(body)
                .put("container", distro?.container.orEmpty()).put("termux", termux)
                .put("operation", path.removePrefix("/"))
            fun call(data: JSONObject): JSONObject =
                binding.call("/api/local/extensions/skills", data)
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
        } finally { lease?.close() }
    }
}
