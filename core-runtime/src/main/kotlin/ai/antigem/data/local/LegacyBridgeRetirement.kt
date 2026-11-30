package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Untracked upgrade cleanup requires an authenticated, app-managed Termux
 * process. A public health response is not an ownership receipt.
 */
internal object LegacyBridgeRetirement {
    private const val GENERATION_HEADER = "X-Agclio-Bridge-Generation"
    private val client by lazy {
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(3, TimeUnit.SECONDS).build()
    }

    /**
     * Check installed and deleted executable identities even when an unpacked
     * binary is absent. Observation is not permission to signal a process.
     */
    fun processesAbsent(context: Context): Boolean {
        val root = context.filesDir.canonicalFile
        val installed = listOf("usr/bin/agy_ide_bridge", "component-runtime/agy_ide_bridge",
            "chroot/agy_ide_bridge_linux").map { File(root, it) }
        val knownPaths = installed.map { it.absolutePath }.toSet() +
            setOf(LinuxEnvironmentManager.GUEST_BRIDGE, "/usr/local/bin/agy_ide_bridge")
        val names = setOf("agy_ide_bridge", "agy_ide_bridge_linux")
        if (File("/proc").listFiles() == null) return false
        return AppRuntimeProcesses.list().none { entry ->
            val exe = File("/proc/${entry.pid}/exe")
            val target = runCatching { android.system.Os.readlink(exe.absolutePath) }.getOrNull()
                ?.removeSuffix(" (deleted)")
            val title = entry.title()
            if (title == null) return@none AppRuntimeProcesses.find(entry.pid) != null
            val argv = title.split('\u0000')
            val sameInode = installed.any { file ->
                runCatching { Files.isSameFile(exe.toPath(), file.toPath()) }.getOrDefault(false)
            }
            sameInode || target in knownPaths || target?.substringAfterLast('/') in names ||
                argv.any { it in knownPaths } || argv.firstOrNull()?.substringAfterLast('/') in names
        }
    }

    fun stopUntrackedTermux(
        context: Context, runtime: RuntimeEnvironment, bridgeUrl: String, hubPort: Int? = null
    ) {
        check(!AuthPreferences.isRemoteEndpoint() && runtime is RuntimeEnvironment.Termux) {
            "Untracked legacy Bridge ownership is not supported in this environment"
        }
        val base = checkNotNull(bridgeUrl.toHttpUrlOrNull())
        check(base.scheme == "http" && base.host in setOf("127.0.0.1", "::1", "localhost") &&
            base.encodedPath == "/" && base.username.isEmpty() && base.password.isEmpty() &&
            base.query == null && base.fragment == null) { "Legacy Bridge endpoint is not local" }
        val executable = checkNotNull(TermuxBridgeAssets.verifiedInstalledBridge(context)) {
            "Old Bridge binary does not match its installation receipt"
        }
        val auth = AuthPreferences.currentFramedHeader
        val info = client.newCall(Request.Builder()
            .url(base.newBuilder().addPathSegments("api/server/info").build())
            .header(auth, "true").build()).execute().use {
            check(it.isSuccessful) { "Legacy Bridge authentication failed" }
            JSONObject(it.body?.string().orEmpty())
        }
        val generation = info.optString("generation")
        val pid = info.optInt("pid", -1)
        check(generation.matches(Regex("[a-f0-9]{32}")) && pid > 1 &&
            info.optString("port").toIntOrNull() == base.port &&
            info.optString("os") == "android" && !info.optBoolean("viaProxy") &&
            File(info.getString("home")).canonicalFile == File(runtime.homePath).canonicalFile &&
            (hubPort == null || info.optString("hubPort").toIntOrNull() == hubPort)) {
            "Legacy Bridge identity does not match the selected runtime"
        }
        check(AppRuntimeProcesses.find(pid) != null &&
            Files.isSameFile(File("/proc/$pid/exe").toPath(), executable.toPath())) {
            "Legacy Bridge process is not the verified app-managed executable"
        }
        // A replacement on the same port must reject this pinned generation.
        val shutdown = Request.Builder()
            .url(base.newBuilder().addPathSegments("api/shutdown").build())
            .header(auth, "true").header(GENERATION_HEADER, generation)
            .post("{}".toRequestBody(null)).build()
        client.newCall(shutdown).execute().use {
            check(it.isSuccessful && JSONObject(it.body?.string().orEmpty()).optBoolean("success")) {
                "Legacy Bridge shutdown was rejected"
            }
        }
    }
}
