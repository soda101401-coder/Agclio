package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.Build
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONObject

/** LocalServerManager serializes preview ownership with Go and runtime changes. */
internal object RustAgyHubRuntime {
    class Plan(
        val runtime: RuntimeEnvironmentIdentity,
        val argv: List<String>,
        val cwd: File,
        val env: Map<String, String>,
        val port: Int,
        val digest: String,
        val framedToken: String,
    )

    class Binding(
        val session: RustLocalBridge.Session,
        val generation: Long,
        val plan: Plan,
    ) {
        fun selectionMatches(context: Context): Boolean {
            val uri = runCatching { java.net.URI(AuthPreferences.currentHubUrl) }.getOrNull()
            return !AuthPreferences.isRemoteEndpoint() &&
                uri?.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") &&
                uri.port == plan.port &&
                AuthPreferences.currentFramedHeader == AuthPreferences.buildFramedHeader(plan.framedToken) &&
                RuntimeEnvironments.current(context).identity == plan.runtime &&
                ai.antigem.domain.model.AgentKind.AGY in ai.antigem.data.agent.AgentPreferences.enabledSync(context)
        }

        /** Never populate the legacy/global CSRF cache from a preview. */
        fun verifyRpc(): Boolean? {
            if (AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != AuthPreferences.buildFramedHeader(plan.framedToken)) return null
            val before = status()
            if (before.optString("phase") != "starting" || before.optInt("port") != plan.port) return null
            val candidate = probe().optString("csrfCandidate").takeIf { it.isNotBlank() && it != "null" } ?: return null
            val loggedIn = RuntimeBridgeHooks.verifyAgyHubRpc("http://127.0.0.1:"+plan.port,
                AuthPreferences.buildFramedHeader(plan.framedToken), candidate) ?: return null
            val after = probe()
            if (after.optString("csrfCandidate") != candidate ||
                status().optString("phase") != "starting" ||
                AuthPreferences.isRemoteEndpoint() ||
                AuthPreferences.currentFramedHeader != AuthPreferences.buildFramedHeader(plan.framedToken)) return null
            return loggedIn
        }

        fun status(): JSONObject = session.agyHubStatus().also {
            check(it.optLong("generation", -1L) == generation) { "Hub binding changed" }
        }
        fun probe(): JSONObject = session.agyHubRequest("probe", generation)
        fun stop() = session.agyHubRequest("stop", generation).also {
            check(it.optString("phase") in setOf("stopped", "exited")) { "Hub stop not confirmed" }
        }
    }

    fun ownerDirectory(context: Context): File {
        val directory = File(context.filesDir.canonicalFile, "agy-hub-preview")
        if (!directory.exists()) {
            try {
                Files.createDirectory(directory.toPath(),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        check(directory.isDirectory && directory.canonicalFile == directory)
        return directory
    }

    fun executable(runtime: RuntimeEnvironment, name: String): File {
        check(runtime is RuntimeEnvironment.Termux && runtime.isInstalled) {
            "Hub preview requires the installed Termux runtime"
        }
        val source = File(runtime.resolveExecutable(name.ifBlank { "agy" }, runtime.homePath)).canonicalFile
        val elf = RuntimeElf.read(source) ?: error("Hub preview requires a direct ELF executable")
        check(elf.abi in Build.SUPPORTED_ABIS && (elf.interpreter == null || elf.libc == RuntimeLibc.BIONIC)) {
            "Hub preview does not support this CLI loader"
        }
        return source
    }

    /** Resolve and fingerprint after Go stops (its shutdown can unpatch the binary). */
    fun plan(context: Context, runtime: RuntimeEnvironment, name: String, port: Int): Plan {
        require(port in 1..65535)
        val source = executable(runtime, name)
        val home = File(runtime.homePath).canonicalFile
        val defaults = TermuxProcessEnvironment.variables(context) + runtime.processEnvironmentDefaults()
        val env = defaults + mapOf(
            "HOME" to home.absolutePath, "USERPROFILE" to home.absolutePath,
            "PATH" to listOf(File(home, ".gemini/bin").absolutePath,
                File(home, ".local/bin").absolutePath, defaults["PATH"].orEmpty()).joinToString(":"),
            "AGY_ENABLE_HUB" to "1", "ANTIGRAVITY_VSCODE_HOST" to "1",
            "ANTIGRAVITY_AUTH_SUCCESS_APP" to "vscode", "CI" to "1",
            "AGY_NO_UPDATE_PROMPT" to "1", "DEBIAN_FRONTEND" to "noninteractive",
        )
        val args = buildList {
            addAll(listOf(source.absolutePath, "--hub", "--hub-port=$port", "--app_data_dir=antigravity-cli"))
            val workspace = File(runtime.projectsPath)
            if (workspace.isDirectory) add("--add-dir="+workspace.canonicalPath)
            for (relative in listOf(".antigem/uploads", ".antigem/memory")) {
                val directory = File(home, relative)
                check(directory.canonicalFile.toPath().startsWith(home.toPath()))
                check(directory.isDirectory || directory.mkdirs()) { "Cannot prepare Hub shared directory" }
                add("--add-dir="+directory.canonicalPath)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return Plan(runtime.identity, args, home, env, port, hash,
            AuthPreferences.getInstance(context).getSecurityTokenSync())
    }

    fun portAvailable(port: Int): Boolean = try {
        ServerSocket().use {
            it.reuseAddress = false
            it.bind(InetSocketAddress("127.0.0.1", port))
        }
        true
    } catch (_: java.io.IOException) { false }

    fun bind(session: RustLocalBridge.Session, plan: Plan): Binding =
        Binding(session, session.bindAgyHub(plan), plan)
}
