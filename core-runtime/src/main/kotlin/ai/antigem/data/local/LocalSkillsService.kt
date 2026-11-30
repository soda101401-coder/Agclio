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
 * Remote/older Go installations keep their skill-management contract.
 * A managed local Go bridge may retire that route while continuing Hub service.
 * Termux and independent Linux use the same scoped Rust catalog.
 */
object LocalSkillsService {
    @Volatile private var app: Context? = null
    fun initialize(context: Context) { app = context.applicationContext }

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
            if (distro != null) {
                val root = LinuxEnvironmentManager.rootfs(app, distro)
                check(runtime.homePath == "/root" &&
                    LinuxSystemBindings.guestIdentity(root, emptyMap())["HOME"] == runtime.homePath)
            } else {
                check(java.io.File(runtime.homePath).canonicalFile ==
                    java.io.File(app.filesDir.canonicalFile, "home"))
            }
            val binding = PublicServiceBinding.acquire(app, "guest-skills-catalog-v1", runtime.identity)
            val source = SkillRepositoryDownload.parse(input)
            SkillRepositoryDownload.fetch(app, source).use { archive ->
                val payload = JSONObject().put("container", distro?.container.orEmpty()).put("termux", termux)
                    .put("agent", "agy").put("archive", archive.token).put("repo", source.repo)
                    .put("reference", source.ref).put("subpath", source.subpath)
                try {
                    val path = binding.call("/api/local/extensions/skills", payload.put("operation", "stage-plugin"))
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

    /** A 404, timeout or old binary is not evidence that Go relinquished its writer. */
    private fun legacyRetired(): Boolean {
        val base = AuthPreferences.currentBridgeHttpUrl.trimEnd('/').toHttpUrlOrNull() ?: return false
        if (base.host !in setOf("127.0.0.1", "localhost", "::1") ||
            base.username.isNotEmpty() || base.password.isNotEmpty()) return false
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments("api/agent-skills/ownership").build())
            .header(AuthPreferences.currentFramedHeader, "true").get().build()
        return try {
            ownershipClient.newCall(request).execute().use {
                it.code == 410 && it.header("X-Agclio-Skills-Owner") == "rust-v1"
            }
        } catch (_: java.io.IOException) { false }
    }

    suspend fun list(agent: String): String? =
        request("/list", JSONObject().put("agent", agent).toString())

    suspend fun request(path: String, body: String): String? = withContext(Dispatchers.IO) {
        val context = app ?: return@withContext null
        if (AuthPreferences.isRemoteEndpoint()) return@withContext null
        val runtime = RuntimeEnvironments.current(context)
        val distro = RuntimeEnvironments.independentDistro(runtime)
        val termux = runtime is RuntimeEnvironment.Termux
        if (!termux && distro == null) return@withContext null
        if (LocalServerManager.hasServerScript(context) && !legacyRetired()) return@withContext null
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
