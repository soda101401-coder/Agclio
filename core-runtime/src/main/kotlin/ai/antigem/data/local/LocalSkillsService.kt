package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Remote installations keep their skill-management contract.
 * Local operations never fall back to the old writer.
 * Termux and independent Linux use the same scoped Rust catalog.
 */
object LocalSkillsService {
    @Volatile private var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }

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

    private val ownershipClient by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(3, TimeUnit.SECONDS).build()
    }

    private data class LegacyOwnership(val generation: String, val home: String, val dirs: Map<String, String>)
    private val configKeys = setOf("CLAUDE_CONFIG_DIR", "CODEX_HOME", "XDG_CONFIG_HOME")

    /** A 404, timeout or old binary is not evidence that Go relinquished its writer. */
    private fun legacyOwnership(): LegacyOwnership? {
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/').toHttpUrlOrNull() ?: return null
        if (base.host !in setOf("127.0.0.1", "localhost", "::1") ||
            base.username.isNotEmpty() || base.password.isNotEmpty()) return null
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments("api/agent-skills/ownership").build())
            .header(AuthPreferences.currentFramedHeader, "true").get().build()
        return try {
            ownershipClient.newCall(request).execute().use {
                if (it.code != 410 || it.header("X-Agclio-Skills-Owner") != "rust-v1") return null
                val raw = JSONObject(it.body?.string().orEmpty())
                val generation = raw.getString("generation")
                check(generation.matches(Regex("[a-f0-9]{32}"))) { "Missing Go ownership generation" }
                val dirs = raw.getJSONObject("config_dirs")
                check(dirs.keys().asSequence().all { key -> key in configKeys })
                LegacyOwnership(generation, raw.getString("home"),
                    dirs.keys().asSequence().associateWith { key -> dirs.getString(key) })
            }
        } catch (_: java.io.IOException) { null }
    }

    suspend fun list(agent: String): String? =
        request("/list", JSONObject().put("agent", agent).toString())

    suspend fun request(path: String, body: String): String? = withContext(Dispatchers.IO) {
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        val context = checkNotNull(app) { "Local skills service is not initialized" }
        val runtime = RuntimeEnvironments.current(context)
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val termux = runtime is RuntimeEnvironment.Termux
        check(termux || distro != null) { "Skills are unavailable in the selected local runtime" }
        fun requireStandalone() {
            check(!LocalServerManager.hasServerScript(context)) {
                "旧 Skills 写入者状态已变化，请重新打开设置。"
            }
            val port = AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()?.port ?: -1
            val retired = if (termux) LocalServerManager.standaloneTermuxWithoutLegacy(context, port)
                else LocalServerManager.standaloneLinuxWithoutLegacy(context, port)
            check(retired) {
                "旧 Skills 写入者尚未完成退役，请先启动或修复本地运行服务。"
            }
        }
        val ownership = if (LocalServerManager.hasServerScript(context)) checkNotNull(legacyOwnership()) {
            "旧 Skills 写入所有权尚未释放，请先完成本地 Bridge 退役。"
        } else {
            requireStandalone()
            null
        }
        if (ownership != null) {
            val sameHome = if (termux) java.io.File(ownership.home).canonicalFile ==
                java.io.File(runtime.homePath).canonicalFile else ownership.home == runtime.homePath
            check(sameHome) { "Go skills ownership belongs to a different runtime HOME" }
        }
        check(runtime.isInstalled && LocalServerManager.rustHostAvailable(context)) {
            "Selected Linux environment or Rust host is unavailable"
        }
        // Never send a partially migrated operation to a missing Go service.
        check(path in setOf("/list", "/assign", "/remove", "/inspect", "/install", "/update")) {
            "This extension operation has not yet been migrated to the Rust guest service"
        }
        val lease = distro?.let { LinuxEnvironmentLease.use(context, it) }
        try {
            val identity = homeIdentity(context, runtime)
            val binding = PublicServiceBinding.acquire(context, "guest-skills-scope-v1", runtime.identity)
            val dirs = ownership?.dirs ?: runtime.processEnvironmentDefaults()
                .filterKeys { it in configKeys }.filterValues { it.isNotEmpty() }
            val payload = JSONObject(body)
                .put("container", distro?.container.orEmpty()).put("termux", termux)
                .put("home_identity", identity).put("config_dirs", JSONObject(dirs))
                .put("operation", path.removePrefix("/"))
            fun call(data: JSONObject): JSONObject {
                binding.requireCurrent()
                if (ownership != null) check(legacyOwnership() == ownership) {
                    "Go ownership or Agent config changed; refresh before continuing"
                } else requireStandalone()
                return binding.call("/api/local/extensions/skills", data,
                    if (data.optString("operation") in setOf("inspect", "install", "update")) 240 else null)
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
