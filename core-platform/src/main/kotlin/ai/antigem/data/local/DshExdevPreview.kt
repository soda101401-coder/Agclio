package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** A deliberately optional first-publication compatibility test for the pinned official DSH distribution. */
internal object DshExdevPreview {
    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences("dsh_exdev_preview", Context.MODE_PRIVATE)

    private fun deleteTreeNoFollow(dir: File) {
        runCatching {
            Files.walk(dir.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    fun supported(context: Context, runtime: RuntimeEnvironment): Boolean =
        !DshLocalRuntime.usesRemoteEndpoint(context) && runtime.isInstalled && runtime is RuntimeEnvironment.IndependentLinux &&
            runtime.capabilities.libc == RuntimeLibc.GLIBC && runtime.capabilities.abi == "arm64-v8a"

    private fun previewProofKey(runtime: RuntimeEnvironment.IndependentLinux, context: Context): String {
        val identity = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(context, runtime.distro))
        val executor = checkNotNull(runtime.executorSelection().executor)
        return "${runtime.id}:$identity:$executor"
    }

    // The public runtime identity names a distribution, not its rootfs generation or executor.
    private fun requireCurrentBinding(context: Context, binding: String) {
        val active = RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux
        check(active != null && supported(context, active) && previewProofKey(active, context) == binding) {
            "DSH execution environment changed"
        }
    }

    /** Explicit QA only: verifies the shared mount and retains an unselected component. */
    suspend fun stage(
        context: Context,
        runtime: RuntimeEnvironment,
        install: suspend (RuntimeEnvironment) -> Result<String>?,
    ): Result<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val target = runtime as? RuntimeEnvironment.IndependentLinux
        if (target == null || !supported(context, target) ||
            RuntimeEnvironments.current(context).identity != target.identity
        ) return@withContext Result.failure(IOException("DSH EXDEV preview requires the current local Linux ARM64 runtime"))
        try {
            val proofKey = previewProofKey(target, context)
            requireCurrentBinding(context, proofKey)
            val result = install(target)
                ?: Result.failure(IOException("The local Component Store is unavailable"))
            if (result.isSuccess) {
                check(result.getOrThrow() == VERSION)
                requireCurrentBinding(context, proofKey)
                check(prefs(context).edit().putString("dsh_exdev_preview_proof:${target.id}", proofKey).commit()) {
                    "Could not retain the DSH preview validation identity"
                }
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    /** Changes only the stopped environment's alias. The global official default is untouched. */
    suspend fun select(
        context: Context,
        runtime: RuntimeEnvironment,
        enable: Boolean,
        daemon: RustManagedDaemon,
    ): Result<String> {
        val target = runtime as? RuntimeEnvironment.IndependentLinux
            ?: return Result.failure(IOException("The local DSH runtime changed"))
        return try {
            daemon.withStoppedBinarySelection(context, target.id) {
                check(supported(context, target) &&
                    RuntimeEnvironments.current(context).identity == target.identity) { "Runtime changed; no version was selected" }
                val app = context.applicationContext
                val env = checkNotNull(SharedTools.installedEnvironment(app, target.id)) { "The local DSH runtime is unavailable" }
                val stored = prefs(context)
                val rollbackKey = "dsh_exdev_previous:${target.id}"
                val original = SharedTools.inspectEnvironmentCli(app, env, "dsh")
                check(original.managedImport && original.compatible) { "Install or update the official DSH package first" }
                val current = checkNotNull(original.version) { "The current DSH version is unavailable" }
                // A stale UI binding must not enable an untested executor. An explicit restore
                // of the previous package does not require the trial proof.
                val binding = if (enable) previewProofKey(target, context) else null
                val chosen = if (binding != null) {
                    requireCurrentBinding(app, binding)
                    check(current != VERSION)
                    check(stored.getString("dsh_exdev_preview_proof:${target.id}", null) == binding) {
                        "Prepare and check the test package in this execution environment first"
                    }
                    val backup = SharedTools.importCliFromEnvironmentToStore(app, "dsh", env)
                    check(backup.success && backup.version != null && backup.version != VERSION) {
                        "Could not retain the current DSH version; no change made"
                    }
                    check(stored.edit().putString(rollbackKey, backup.version).commit()) {
                        "Could not record the prior DSH version; no change made"
                    }
                    VERSION
                } else {
                    check(current == VERSION) { "The test version is not active in this runtime" }
                    checkNotNull(stored.getString(rollbackKey, null)?.takeIf { it != VERSION }) {
                        "No previous DSH component was recorded"
                    }
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    if (binding != null) requireCurrentBinding(app, binding)
                    check(SharedTools.inspectEnvironmentCli(app, env, "dsh") == original) {
                        "DSH selection changed during preparation; check Agent CLI"
                    }
                    val switched = SharedTools.importCliToEnvironment(app, "dsh", env, requestedVersion = chosen, force = true)
                    if (!switched.success || switched.version != chosen) {
                        // Reconcile a worker interruption after the atomic alias switch.
                        // Never try to overwrite a concurrently selected different version.
                        val actual = SharedTools.inspectEnvironmentCli(app, env, "dsh")
                        if (actual.managedImport && actual.version == chosen) {
                            val previous = if (enable) stored.getString(rollbackKey, null) else current
                            check(previous != null && previous != chosen)
                            val restored = SharedTools.importCliToEnvironment(app, "dsh", env,
                                requestedVersion = previous, force = true)
                            check(restored.success && restored.version == previous) {
                                "Could not confirm restoration; inspect the installed DSH version"
                            }
                        }
                        throw IOException(switched.message.ifBlank { "The selected DSH component could not be imported" })
                    }
                    if (binding != null) requireCurrentBinding(app, binding)
                    val payload = switched.executablePath
                    check(!payload.isNullOrBlank() &&
                        matchesSelection(SharedTools.inspectEnvironmentCli(app, env, "dsh"), chosen, payload) &&
                        RuntimeEnvironments.resolveManagedCli(target, "dsh") == payload
                    ) { "DSH selection could not be confirmed; check Agent CLI" }
                    if (!enable) stored.edit().remove(rollbackKey).apply()
                    Result.success(chosen)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    const val UPSTREAM = "0.3.0-rc.2"
    const val VERSION = "0.3.0-rc.2-agclio-exdev1"

    internal fun matchesSelection(entry: SharedTools.EnvToolStatus, chosen: String, binary: String): Boolean =
        entry.installed && entry.managedImport && entry.compatible && entry.version == chosen && entry.path == binary

    suspend fun verifyStage(
        context: Context, runtime: RuntimeEnvironment, guestStage: String, stage: File,
    ) {
        val hostAgentData = File(context.filesDir, AgentPersistentStorage.HOST_DIR_NAME).canonicalFile
        check(hostAgentData.isDirectory) { "Shared agent storage is unavailable" }
        val trial = Files.createTempDirectory(hostAgentData.toPath(), ".dsh-exdev-qa-").toFile()
        val guestTrial = "${AgentPersistentStorage.GUEST_AGENT_DATA}/${trial.name}"
        try {
            val script = File(stage, ".agclio-dsh-exdev-probe.mjs")
            context.assets.open("agclio/dsh-exdev-probe.mjs").use { source ->
                Files.newOutputStream(script.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out -> source.copyTo(out) }
            }
            val node = runtime.resolveExecutable("node", guestStage)
            val isolated = mapOf(
                "HOME" to guestTrial, "DSH_HOME" to guestTrial,
                "XDG_CONFIG_HOME" to "$guestTrial/config", "XDG_DATA_HOME" to "$guestTrial/data",
                "XDG_CACHE_HOME" to "$guestTrial/cache", "XDG_STATE_HOME" to "$guestTrial/state",
                "NODE_OPTIONS" to "", "DEEPSEEK_API_KEY" to "", "DSH_TELEMETRY_DISABLED" to "1",
            )
            val result = runtime.executeArgv(
                listOf(node, "$guestStage/${script.name}", guestTrial,
                    "$guestStage/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js"),
                timeoutSeconds = 35, workingDir = guestStage, environment = isolated,
            )
            check(result.exitCode == 0 && result.output.lineSequence().any { it == "AGCLIO_DSH_EXDEV_QA_OK" }) {
                "DSH shared-storage test failed: ${RustManagedDaemon.redactSensitive(result.output).takeLast(300)}"
            }
            val version = runtime.executeArgv(listOf("$guestStage/bin/dsh", "--version"),
                timeoutSeconds = 30, workingDir = guestStage, environment = isolated)
            check(version.exitCode == 0 && UPSTREAM in version.output) {
                "The DSH test command did not report the official pinned version"
            }
            Files.delete(script.toPath())
            Files.writeString(File(stage, ".agclio-dsh-exdev-preview").toPath(), VERSION,
                java.nio.file.StandardOpenOption.CREATE_NEW)
        } finally {
            deleteTreeNoFollow(trial)
        }
    }

    // Only patches the exact official module in the newly created install stage. The
    // surrounding installer discards that entire stage if any part of verification fails.
    fun patchStage(context: Context, stage: File) {
        val root = stage.canonicalFile
        fun stagedFile(relative: String): File = File(root, relative).also { file ->
            check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                file.toPath().toRealPath() == file.toPath()) { "Unexpected DSH stage file: $relative" }
        }
        fun digest(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val lockFile = stagedFile("package-lock.json")
        check(lockFile.length() in 1L..4_000_000L)
        val lock = JSONObject(lockFile.readText()).getJSONObject("packages")
        val module = "node_modules/@deepseek-ai/dsh-session-persistence-jsonl"
        val native = "node_modules/@koromix/koffi-linux-arm64"
        val paths = lock.keys().asSequence().toList()
        check(paths.count { it == module || it.endsWith("/$module") } == 1)
        paths.filter { it.isNotEmpty() }.forEach { path ->
            val entry = lock.getJSONObject(path)
            val url = java.net.URI(entry.getString("resolved"))
            check(url.scheme == "https" && url.host == "registry.npmjs.org" &&
                url.rawUserInfo == null && url.port == -1 &&
                entry.getString("integrity").startsWith("sha512-")) {
                "Unexpected package in DSH preview npm lock: $path"
            }
        }
        fun verifyPackage(path: String, version: String, integrity: String) {
            val entry = lock.getJSONObject(path)
            check(entry.getString("version") == version && entry.getString("integrity") == integrity) {
                "Pinned DSH preview package differs: $path"
            }
        }
        verifyPackage("node_modules/@deepseek-ai/dsh", UPSTREAM,
            "sha512-BJ0uIr5IzKTt3ngON6wwzl1SNTTmU4PMFmPO3lpaxOGgfk7Mrk765Xie+Wptmm7lK9wWVs004+iVaTmuPkAM/A==")
        verifyPackage(module, UPSTREAM,
            "sha512-GlBj5CK03pJaLnwQXU5OrFb7EiujeWs65flXd2Xm8xBUCdYrVDFcNYYuZTv24d1L31jSQdzN37P4gfABNKfZRw==")
        verifyPackage("node_modules/koffi", "3.1.1",
            "sha512-mRX6AMeeKCxSOeOopqAcLAl5jcNvge7NAG8l7rF/8gGJATI0tdHFYjteIdE0mGOtWdsrJOij+PjnP8Q9c1gwgA==")
        verifyPackage(native, "3.1.1",
            "sha512-HA9xINK7G4dRAkpfnBWD9VfuyIBgW1SuK+KPHjksUwRMOnhgqP8J/JqgrAzdzcDiefGBkqEacIP776OUwz7knQ==")
        stagedFile("$native/package.json")
        val index = stagedFile("$module/lib/index.js")
        check(index.length() in 1L..1_000_000L)
        val raw = index.readBytes()
        check(digest(raw) == "062bedf05da1c2963f1549e2dcdff875cee774e92aeef1493078df1309a3ff05") {
            "Unrecognized official DSH release bytes; preview not published"
        }
        val source = raw.toString(Charsets.UTF_8)
        val before = "\t\t\tawait link(tmp, finalPath);"
        val after = listOf(
            "\t\t\ttry {",
            "\t\t\t\tawait link(tmp, finalPath);",
            "\t\t\t} catch (error) {",
            "\t\t\t\tif (!await tryPublishSameDirectoryAfterExdev(tmp, finalPath, error)) throw error;",
            "\t\t\t}",
        ).joinToString("\n")
        val replacement = ("import { tryPublishSameDirectoryAfterExdev } from \"./linux-publish.js\";\n" +
            source.replace(before, after)).toByteArray(Charsets.UTF_8)
        check(digest(replacement) == "1255df190fd6d5378313154a86d59f8accdf91c8fb8c8ddbbfddab03cb6acf82")
        val compat = context.assets.open("agclio/dsh-exdev-preview.js").use { it.readBytes() }
        check(digest(compat) == "aad6edea0075f761becac30ee13f382f07bfb926cb458b86ee9eeab14c3fa847")
        val dir = index.parentFile.toPath()
        val temp = Files.createTempFile(dir, ".dsh-exdev-", ".tmp")
        try {
            Files.write(dir.resolve("linux-publish.js"), compat, java.nio.file.StandardOpenOption.CREATE_NEW)
            Files.write(temp, replacement)
            Files.move(temp, index.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

}
