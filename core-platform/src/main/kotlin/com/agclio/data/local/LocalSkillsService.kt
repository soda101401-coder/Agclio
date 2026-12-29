package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Remote installations keep their skill-management contract.
 * Local operations never fall back to the old writer.
 * Termux and independent Linux use the same scoped Rust catalog.
 */
object LocalSkillsService {
    @Volatile private var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }
    fun validRepositorySource(input:String):Boolean=runCatching{SkillRepositoryDownload.parse(input)}.isSuccess

    private fun homeIdentity(context: Context, runtime: RuntimeEnvironment): String {
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val home = if (distro != null) {
            val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
            check(runtime.homePath == "/root" &&
                LinuxSystemBindings.guestIdentity(root, emptyMap())["HOME"] == runtime.homePath) {
                "Guest HOME is not supported by the shared skills catalog"
            }
            java.io.File(root, "root").also {
                LinuxEnvironmentLease.preparePersistenceLease(context, distro)
            }
        } else {
            check(runtime is RuntimeEnvironment.Termux)
            java.io.File(context.filesDir.canonicalFile, "home").also {
                check(java.io.File(runtime.homePath).canonicalFile == it) { "Unexpected Termux HOME" }
            }
        }
        check(home.canonicalFile == home && home.isDirectory) { "Skills HOME unavailable or redirected" }
        val stat = android.system.Os.stat(home.absolutePath)
        return java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
    }

    /** Keep the environment lease and archive alive until the native installer exits.
     * The callback receives only a path in the selected Agent's own HOME. */
    suspend fun <T> withAgyPluginStage(context: Context, expectedRuntime: String, input: String,
        install: suspend (String) -> T): T = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        check(!AuthPreferences.isRemoteEndpoint()) { "Local plugin staging requires a local runtime" }
        val runtime = RuntimeEnvironments.current(app)
        check(runtime.id == expectedRuntime && runtime.isInstalled) { "Runtime changed; refresh plugin settings" }
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val termux = runtime is RuntimeEnvironment.Termux
        check(termux || distro != null) { "Plugin staging is unavailable in this environment" }
        val lease = distro?.let { LinuxEnvironmentLease.use(app, it) }
        try {
            val identity = homeIdentity(app, runtime)
            val binding = PublicServiceBinding.acquire(app, "guest-skills-scope-v1", runtime.identity)
            val source = SkillRepositoryDownload.parse(input)
            SkillRepositoryDownload.fetch(app, source).use { archive ->
                val payload = JSONObject().put("container", distro?.container.orEmpty()).put("termux", termux)
                    .put("home_identity", identity).put("agent", "agy").put("archive", archive.token).put("repo", source.repo)
                    .put("reference", source.ref).put("subpath", source.subpath)
                try {
                    val path = binding.call("/api/local/extensions/skills", payload.put("operation", "stage-plugin"), 240)
                        .getString("path")
                    // Agent-visible path must be exactly the staging root plus one safe name.
                    val prefix = (if (termux) java.io.File(runtime.homePath).canonicalPath else runtime.homePath) +
                        "/.agclio/plugin-staging/" + archive.token + "/"
                    check(path.startsWith(prefix) && path.removePrefix(prefix).matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"))) {
                        "Invalid native plugin staging path"
                    }
                    binding.requireCurrent()
                    install(path).also { binding.requireCurrent() }
                } finally {
                    // A retired host may leave an isolated staging directory.
                    // Never send cleanup to a different generation or guest.
                    withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { binding.call("/api/local/extensions/skills", payload.put("operation", "cleanup-plugin")) }
                            .onFailure { android.util.Log.w("LocalSkillsService", "Plugin stage cleanup not confirmed") }
                    }
                }
            }
        } finally { lease?.close() }
    }

    private val configKeys = setOf("CLAUDE_CONFIG_DIR", "CODEX_HOME", "XDG_CONFIG_HOME")

    suspend fun list(agent: String, expectedRuntimeId: String? = null, expectedProfile: String? = null): String? =
        request("/list", JSONObject().put("agent", agent).toString(), expectedRuntimeId, expectedProfile)

    suspend fun request(path: String, body: String, expectedRuntimeId: String? = null, expectedProfile:String?=null): String? = withContext(Dispatchers.IO) {
        if (AuthPreferences.isRemoteEndpoint()) {
            check(expectedRuntimeId == null) { "Skills 运行环境已切换，请刷新。" }
            return@withContext null
        }
        val context = checkNotNull(app) { "Local skills service is not initialized" }
        val profile = AgentPersistentStorage.configuredProfile(context)
        check(expectedProfile==null||profile==expectedProfile){"Skills profile changed; reopen settings"}
        val runtime = RuntimeEnvironments.current(context)
        check(expectedRuntimeId == null || runtime.id == expectedRuntimeId) { "Skills 运行环境已切换，请刷新。" }
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val termux = runtime is RuntimeEnvironment.Termux
        check(termux || distro != null) { "Skills are unavailable in the selected local runtime" }
        check(runtime.isInstalled && LocalServerManager.rustHostAvailable(context)) {
            "Selected Linux environment or Rust host is unavailable"
        }
        // Never send a partially migrated operation to a missing Go service.
        check(path in setOf("/list", "/preview", "/assign", "/remove", "/inspect", "/install", "/update", "/inspect-local", "/install-local")) {
            "This extension operation has not yet been migrated to the Rust guest service"
        }
        val lease = distro?.let { LinuxEnvironmentLease.use(context, it) }
        try {
            val identity = homeIdentity(context, runtime)
            if (distro != null) {
                AgentPersistentStorage.prepareForLinuxLaunch(context, distro, profile)
                check(prepareProfileAgentsSkills(context, distro, LinuxEnvironmentManager.rootfs(context, distro), profile) != null) {
                    "Original native skills were preserved; the profile volume could not safely be prepared"
                }
            }
            val binding = PublicServiceBinding.acquire(context, "guest-skills-scope-v1", runtime.identity)
            val dirs = runtime.processEnvironmentDefaults()
                .filterKeys { it in configKeys }.filterValues { it.isNotEmpty() }
            val payload = JSONObject(body)
                .put("container", distro?.container.orEmpty()).put("termux", termux)
                .put("home_identity", identity).put("config_dirs", JSONObject(dirs))
                .put("profile", profile).put("operation", path.removePrefix("/"))
            fun call(data: JSONObject): JSONObject {
                binding.requireCurrent()
                check(AgentPersistentStorage.configuredProfile(context) == profile) { "Skills profile changed; reopen settings" }
                val result = binding.call("/api/local/extensions/skills", data,
                    if (data.optString("operation") in setOf("inspect", "install", "update", "inspect-local", "install-local")) 240 else null)
                binding.requireCurrent()
                check(AgentPersistentStorage.configuredProfile(context) == profile) { "Skills profile changed; reopen settings" }
                return result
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
        } finally { lease?.close() }
    }
}
