package ai.antigem.data.agent.paseo

import android.content.Context
import android.system.Os
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedTools
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

data class PaseoLocalServiceStatus(
    val version: String? = null,
    val legacyInstalled: Boolean = false,
    val prerequisitesReady: Boolean = false,
    val installing: Boolean = false,
    val progress: String = "",
    val error: String? = null
) {
    val compatibleVersion: String get() = PaseoManagedInstallation.COMPATIBLE_VERSION
}

internal object PaseoManagedInstallation {
    // Installation target; actual activation is gated on runtime probes.
    const val COMPATIBLE_VERSION = "0.18.2"
    // App-owned component tasks outlive an individual chat/settings backend.
    val status = MutableStateFlow(PaseoLocalServiceStatus())
    data class Release(val version: String, val cli: File)
    private val stableVersion = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
    private val releaseHttp = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

    /** Called only from an explicit version picker, never during status refresh. */
    suspend fun onlineVersions(): List<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://api.github.com/repos/getpaseo/paseo/releases?per_page=100")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Agclio-Paseo")
            .build()
        releaseHttp.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Paseo GitHub Releases: HTTP ${response.code}" }
            val releases = JSONArray(checkNotNull(response.body).string())
            (0 until releases.length()).mapNotNull { index ->
                val release = releases.optJSONObject(index) ?: return@mapNotNull null
                if (release.optBoolean("draft") || release.optBoolean("prerelease")) return@mapNotNull null
                release.optString("tag_name").removePrefix("v").takeIf(stableVersion::matches)
            }.distinct()
        }
    }

    fun installedVersions(root: File): List<String> {
        val runtimes = File(root, "runtimes")
        if (runtimes.canonicalFile != runtimes.absoluteFile) return emptyList()
        return runtimes.listFiles().orEmpty().filter { release ->
            stableVersion.matches(release.name) &&
                Files.isDirectory(release.toPath(), NOFOLLOW_LINKS) &&
                Files.isRegularFile(File(release, ".verified-install").toPath(), NOFOLLOW_LINKS) &&
                File(release, "node_modules/@getpaseo/cli/bin/paseo").isFile
        }.map { it.name }.sortedDescending()
    }

    /**
     * Android selects the service environment and maps the bundled installer;
     * the existing Rust stdio supervisor owns every installation subprocess.
     * Host and guest share the same invocation and result contract.
     */
    fun prerequisitesReady(runtime: RuntimeEnvironment): Boolean {
        val owned = RuntimeEnvironments.requireRustStdio(runtime)
        return owned.isInstalled && owned.supportsStdio && listOf("node", "npm", "bash").all {
            runCatching { owned.resolveExecutable(it, owned.homePath) }.isSuccess
        }
    }

    suspend fun install(
        context: Context,
        runtime: RuntimeEnvironment,
        root: File,
        runtimeRoot: String,
        runtimeHome: String,
        scriptDirectory: File,
        runtimeScriptDirectory: String,
        requestedVersion: String,
        onOutput: (String) -> Unit,
    ) = RuntimeEnvironments.withUse(RuntimeEnvironments.requireRustStdio(runtime)) {
        require(stableVersion.matches(requestedVersion)) { "Invalid Paseo release version" }
        val owned = RuntimeEnvironments.requireRustStdio(runtime)
        check(prerequisitesReady(owned)) { "Paseo requires working Node.js, npm, bash and Rust runtime." }
        require(listOf(runtimeRoot, runtimeHome, runtimeScriptDirectory).all { it.startsWith("/") })
        for (tool in listOf("node", "npm", "bash")) {
            val executable = owned.resolveExecutable(tool, owned.homePath)
            val probe = owned.executeArgv(listOf(executable, "--version"), timeoutSeconds = 30)
            check(probe.exitCode == 0) { "$tool is unavailable: " + probe.output.takeLast(600) }
        }
        // The environment cannot be replaced while creating and executing
        // this installer. Preserve the ABI-specific version directory.
        for (directory in listOf(root, scriptDirectory)) {
            require(directory.canonicalFile == directory.absoluteFile)
            Files.createDirectories(directory.toPath())
            require(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        }
        // npm normally writes its debug logs under a cache that may be temporary
        // or invisible to the Android caller. Keep them in this ABI's service root.
        val npmLogs = File(root, "npm-logs")
        require(npmLogs.canonicalFile == npmLogs.absoluteFile)
        Files.createDirectories(npmLogs.toPath())
        require(Files.isDirectory(npmLogs.toPath(), NOFOLLOW_LINKS))
        Os.chmod(npmLogs.absolutePath, 448)
        val fingerprint = compatibilityFingerprint(owned)
        val runtimes = File(root, "runtimes")
        require(runtimes.canonicalFile == runtimes.absoluteFile)
        Files.createDirectories(runtimes.toPath())
        val candidate = File(runtimes, ".restore-${UUID.randomUUID()}")
        val script = File.createTempFile(".paseo-install-", ".sh", scriptDirectory)
        try {
            val restored = if (Files.notExists(File(runtimes, requestedVersion).toPath(), NOFOLLOW_LINKS)) {
                SharedTools.restoreServicePackage(context, "paseo", fingerprint, requestedVersion, candidate)
            } else false
            if (restored) onOutput("Paseo: 已从公共软件仓库恢复整包，正在验证目标运行环境")

            context.assets.open("bin/paseo-team").use { input ->
                script.outputStream().use { input.copyTo(it) }
            }
            val bash = owned.resolveExecutable("bash", owned.homePath)
            val scriptPath = runtimeScriptDirectory.trimEnd('/') + "/" + script.name
            val result = withTimeoutOrNull(1_800_000L) {
                owned.executeArgvLive(
                    listOf(bash, scriptPath, "install", requestedVersion),
                    environment = mapOf(
                        "PASEO_TEAM_ROOT" to runtimeRoot,
                        "PASEO_TEAM_HOME" to runtimeHome,
                        "PASEO_TEAM_REQUIRE_PTY" to "1",
                        "PASEO_TEAM_ABI_FINGERPRINT" to fingerprint,
                        "npm_config_registry" to "https://registry.npmjs.org",
                        "npm_config_logs_dir" to runtimeRoot.trimEnd('/') + "/npm-logs",
                        "npm_config_logs_max" to "10",
                        "npm_config_foreground_scripts" to "true",
                    ) + if (restored) mapOf("PASEO_TEAM_IMPORT_DIR" to
                        runtimeRoot.trimEnd('/') + "/runtimes/" + candidate.name) else emptyMap(),
                    onLine = { onOutput(it) },
                )
            } ?: error("Paseo installation timed out; npm debug logs: ${npmLogs.absolutePath}")
            check(result.exitCode == 0) {
                "Paseo installation failed (exit=${result.exitCode}); npm debug logs: ${npmLogs.absolutePath}\n" +
                    result.output.takeLast(4096)
            }
            check(resolve(root)?.version == requestedVersion) {
                "Paseo installer exited successfully but did not activate version $requestedVersion; npm debug logs: ${npmLogs.absolutePath}"
            }
            // Package retention is separate from installation/activation. An
            // unavailable cache must not turn a verified local install into a failure.
            val release = checkNotNull(resolve(root))
            val packageDir = File(runtimes, release.version)
            val abiMarker = File(packageDir, ".agclio-npm-abi")
            if (Files.isRegularFile(abiMarker.toPath(), NOFOLLOW_LINKS) &&
                abiMarker.length() in 64L..65L && abiMarker.readText().trim() == fingerprint &&
                Files.isRegularFile(File(packageDir, "package-lock.json").toPath(), NOFOLLOW_LINKS)) {
                try {
                    SharedTools.retainServicePackage(context, "paseo", fingerprint, release.version, packageDir)
                    onOutput("Paseo: 完整 npm 发行包已保留在公共软件仓库")
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    onOutput("Paseo: 本地安装已验证，整包缓存失败：${failure.message}")
                }
            } else onOutput("Paseo: 发行包缺少当前环境的 ABI 来源证明或锁文件，未纳入整包缓存")
        } finally {
            script.delete()
            val stage = candidate.toPath()
            if (Files.exists(stage, NOFOLLOW_LINKS)) {
                // npm trees can contain symlinks. Walk the stage without following them.
                Files.walk(stage).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    /** Deliberately isolate distributions, Node ABI and runtime libc, even
     * when both environments report ARM64. A restored tree is probed again. */
    private suspend fun compatibilityFingerprint(runtime: RuntimeEnvironment): String {
        val probe = runtime.executeArgv(listOf(runtime.resolveExecutable("node", runtime.homePath), "-e", """
            const fs = require('node:fs');
            const os = require('node:os');
            let release = '';
            try { release = fs.readFileSync('/etc/os-release', 'utf8'); } catch {}
            const header = process.report.getReport().header;
            console.log(JSON.stringify([process.platform, process.arch, process.version,
                process.versions.modules, process.versions.napi, header.glibcVersionRuntime || '',
                os.release(), release]));
        """.trimIndent()), timeoutSeconds = 30)
        check(probe.exitCode == 0 && probe.output.isNotBlank()) {
            "Unable to determine Paseo npm ABI (exit=${probe.exitCode}): ${probe.output.takeLast(512)}"
        }
        val identity = listOf(runtime.id, runtime.capabilities.abi, runtime.capabilities.libc.name,
            probe.output.trim()).joinToString("\n")
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** A broken index is still a selection; do not silently use an unrelated CLI. */
    fun hasSelection(root: File): Boolean =
        !Files.notExists(File(root, "current").toPath(), NOFOLLOW_LINKS)

    fun resolve(root: File): Release? = runCatching {
        val current = File(root, "current")
        if (!Files.isSymbolicLink(current.toPath())) return null
        if (root.canonicalFile != root.absoluteFile) return null
        val release = current.canonicalFile
        val releases = File(root, "runtimes")
        if (releases.canonicalFile != releases.absoluteFile ||
            !Files.isDirectory(releases.toPath(), NOFOLLOW_LINKS) ||
            release.parentFile != releases ||
            !release.name.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(-[a-zA-Z0-9][a-zA-Z0-9.-]*)?"))) return null
        val marker = File(release, ".verified-install")
        val cli = File(release, "node_modules/@getpaseo/cli/bin/paseo")
        if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) ||
            !cli.isFile || !cli.canonicalPath.startsWith(release.path + File.separator)) return null
        Release(release.name, cli)
    }.getOrNull()
}
