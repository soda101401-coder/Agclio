package ai.antigem.data.agent.paseo

import android.content.Context
import android.system.Os
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import kotlinx.coroutines.withTimeoutOrNull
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
        onOutput: (String) -> Unit,
    ) = RuntimeEnvironments.withUse(RuntimeEnvironments.requireRustStdio(runtime)) {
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
        val script = File.createTempFile(".paseo-install-", ".sh", scriptDirectory)
        try {
            context.assets.open("bin/paseo-team").use { input ->
                script.outputStream().use { input.copyTo(it) }
            }
            val bash = owned.resolveExecutable("bash", owned.homePath)
            val scriptPath = runtimeScriptDirectory.trimEnd('/') + "/" + script.name
            val result = withTimeoutOrNull(1_800_000L) {
                owned.executeArgvLive(
                    listOf(bash, scriptPath, "install", COMPATIBLE_VERSION),
                    environment = mapOf(
                        "PASEO_TEAM_ROOT" to runtimeRoot,
                        "PASEO_TEAM_HOME" to runtimeHome,
                        "PASEO_TEAM_REQUIRE_PTY" to "1",
                        "npm_config_registry" to "https://registry.npmjs.org",
                        "npm_config_logs_dir" to runtimeRoot.trimEnd('/') + "/npm-logs",
                        "npm_config_logs_max" to "10",
                        "npm_config_foreground_scripts" to "true",
                    ),
                    onLine = { onOutput(it) },
                )
            } ?: error("Paseo installation timed out; npm debug logs: ${npmLogs.absolutePath}")
            check(result.exitCode == 0) {
                "Paseo installation failed (exit=${result.exitCode}); npm debug logs: ${npmLogs.absolutePath}\n" +
                    result.output.takeLast(4096)
            }
            check(resolve(root)?.version == COMPATIBLE_VERSION) {
                "Paseo installer exited successfully but did not activate version $COMPATIBLE_VERSION; npm debug logs: ${npmLogs.absolutePath}"
            }
        } finally {
            script.delete()
        }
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
