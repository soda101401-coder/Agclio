package ai.antigem.data.local

import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.io.IOException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class SharedTool(val id: String, val title: String, val source: String, val executable: String = id,
    val sdkData: Boolean = false) {
    NODE("node", "Node.js / npm", "nodejs.org"),
    PYTHON("python", "Python 3.12 / pip", "Astral python-build-standalone", "python3.12"),
    BUN("bun", "Bun", "oven-sh/bun"),
    GO("go", "Go", "go.dev"),
    RUST("rust", "Rust / Cargo", "static.rust-lang.org", "rustc"),
    JAVA("java", "Java 21 / JDK", "Eclipse Adoptium"),
    GIT("git", "Git / Git LFS", "GitHub Desktop · Dugite"),
    CODEX_ACP("codex-acp", "Codex ACP", "Agent Client Protocol"),
    RIPGREP("rg", "ripgrep", "BurntSushi/ripgrep"),
    JQ("jq", "jq", "jqlang/jq"),
    FD("fd", "fd", "sharkdp/fd"),
    UV("uv", "uv / uvx", "astral-sh/uv"),
    CMAKE("cmake", "CMake", "Kitware/CMake"),
    NINJA("ninja", "Ninja", "ninja-build/ninja"),
    GRADLE("gradle", "Gradle", "Gradle"),
    ANDROID_BUILD_TOOLS("android-build-tools", "Android ARM64 Build-tools 36", "Commit451 · AOSP rebuild", "aapt2"),
    ANDROID_PLATFORM_36("android-platform-36", "Android SDK Platform 36", "Google", "platforms/android-36/android.jar", true),
    ANDROID_PLATFORM_37_1("android-platform-37-1", "Android SDK Platform 37.1", "Google", "platforms/android-37.1/android.jar", true),
    ANDROID_JAVA_TOOLS("android-java-tools", "Android Build-tools 36 · D8 / apksigner", "Google", "build-tools/36.0.0/lib/d8.jar", true),
    ANDROID_NDK_28("android-ndk-28", "Android NDK 28.2 · C/C++", "Google + ARM64 rebuild", "ndk/28.2.13676358/source.properties", true);

    val entryPath: String get() = if (sdkData) executable else "bin/$executable"
    val onlineVersions: Boolean get() = this == NODE || this == GO
}

data class SharedToolState(val running: Boolean = false, val message: String = "", val failed: Boolean = false,
    val downloadedBytes: Long? = null, val inventoryRevision: Long = 0,
    val retryInstall: Boolean = false, val requestedVersion: String? = null)

data class SharedToolRelease(val version: String, val bytes: Long)
data class SharedToolInventory(val active: String?, val releases: List<SharedToolRelease>, val cacheBytes: Long = 0) {
    val bytes: Long get() = releases.sumOf { it.bytes }
}

/** Same on-disk releases and active indexes as Go components.Store. */
object SharedTools {
    private const val TARGET = "linux-arm64"
    private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")
    private val lock = ComponentTasks.lock
    private val _states = MutableStateFlow<Map<SharedTool, SharedToolState>>(emptyMap())
    val states = _states.asStateFlow()

    internal fun root(context: Context) = File(context.filesDir, "components")
    fun supported(context: Context): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && RustLocalBridge.packaged(context)

    private fun target(root: File, componentId: String): File? = runCatching {
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        if (!Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) return@runCatching null
        val target = File(store, "$componentId/$TARGET")
        target.takeIf { it.canonicalFile == it.absoluteFile && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
    }.getOrNull()

    private fun verifiedRelease(target: File, version: String, entryPath: String,
        sdkData: Boolean = false): File? = runCatching {
        if (!segment.matches(version)) return@runCatching null
        val release = File(target, version)
        val entry = File(release, entryPath)
        val marker = File(release, ".agclio-source-sha256")
        if (!Files.isDirectory(release.toPath(), NOFOLLOW_LINKS) ||
            release.canonicalFile != release.absoluteFile ||
            !Files.isRegularFile(entry.toPath(), NOFOLLOW_LINKS) ||
            entry.canonicalFile != entry.absoluteFile ||
            (if (sdkData) entry.length() == 0L else !entry.canExecute()) ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 64L..65L ||
            !Regex("[a-f0-9]{64}").matches(marker.readText().trim())) null else release
    }.getOrNull()

    private fun verifiedRelease(target: File, tool: SharedTool, version: String): File? =
        verifiedRelease(target, version, tool.entryPath, tool.sdkData)?.takeIf { release ->
            tool != SharedTool.CODEX_ACP || listOf("lib/index.mjs", "lib/codex-version").all { path ->
                val file = File(release, path)
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() > 0L &&
                    file.canonicalFile == file.absoluteFile
            }
        }

    private fun activeVersion(target: File): String? {
        val index = File(target, "active")
        if (!Files.isRegularFile(index.toPath(), NOFOLLOW_LINKS) || index.length() !in 1L..129L) return null
        return index.readText().trim().takeIf(segment::matches)
    }

    internal fun activeRelease(root: File, tool: SharedTool): File? = runCatching {
        val target = target(root, tool.id) ?: return@runCatching null
        val version = activeVersion(target) ?: return@runCatching null
        verifiedRelease(target, tool, version)
    }.getOrNull()

    // The component worker validates and publishes CLI releases before activating the version.
    private fun bindCli(root: File, id: String, libc: RuntimeLibc): Mount? = runCatching {
        val target = target(root, id) ?: return@runCatching null
        val version = activeVersion(target) ?: return@runCatching null
        val relative = if (id == "codex") {
            val legacy = File(target, "$version/codex")
            if (!Files.exists(File(target, "$version/bin/codex").toPath(), NOFOLLOW_LINKS) &&
                LegacyCodexComponent.isStaticArm64(legacy)) "codex" else "bin/codex"
        } else id
        val release = verifiedRelease(target, version, relative) ?: return@runCatching null
        if (':' in release.path || '\n' in release.path) return@runCatching null
        val entry = File(release, relative)
        val elf = RuntimeElf.read(entry) ?: return@runCatching null
        if (elf.abi != "arm64-v8a" || (elf.interpreter != null && elf.libc != libc)) return@runCatching null
        val guest = "/opt/agclio/cli/$id"
        Mount(release.absolutePath, guest, if (relative == "bin/codex") "$guest/bin" else guest)
    }.getOrNull()

    internal fun configuredCliVersion(context: Context, id: String): String? =
        target(root(context), id)?.let(::activeVersion)

    internal fun portableCliVersion(context: Context, id: String): String? =
        bindCli(root(context), id, RuntimeLibc.GLIBC)?.let { File(it.source).name }

    internal fun hasPortableCli(context: Context, id: String): Boolean = portableCliVersion(context, id) != null

    internal fun portableCodexBinary(context: Context, libc: RuntimeLibc): File? =
        bindCli(root(context), "codex", libc)?.let {
            File(it.source, if (it.pathEntry == it.guest) "codex" else "bin/codex")
        }

    internal fun requireCompatibleCodex(context: Context, libc: RuntimeLibc) {
        val store = target(root(context), "codex") ?: return
        val version = activeVersion(store) ?: return
        val release = File(store, version)
        val bundled = File(release, "bin/codex")
        val binary = if (Files.exists(bundled.toPath(), NOFOLLOW_LINKS)) bundled else File(release, "codex")
        if (!binary.isFile || binary.canonicalFile != binary.absoluteFile) return
        val elf = try { RuntimeElf.read(binary) } catch (error: IllegalArgumentException) {
            throw java.io.IOException("Codex $version has an unsupported or invalid ELF header.", error)
        } ?: return
        if (elf.abi != "arm64-v8a" || (elf.interpreter != null && elf.libc != libc)) {
            throw java.io.IOException("Codex $version ABI or loader is incompatible (${elf.abi} / ${elf.interpreter}).")
        }
    }

    internal fun portableClaudeBinary(context: Context): File? =
        bindCli(root(context), "claude", RuntimeLibc.GLIBC)?.let { File(it.source, "claude") }

    internal fun portableAgyBinary(context: Context): File? =
        bindCli(root(context), "agy", RuntimeLibc.GLIBC)?.let { File(it.source, "agy") }

    internal fun portableOpenCodeBinary(context: Context): File? =
        bindCli(root(context), "opencode", RuntimeLibc.GLIBC)?.let { File(it.source, "opencode") }

    internal suspend fun installPortableCli(
        context: Context, agent: String, reuseInstalled: Boolean, onOutput: (String) -> Unit
    ): String {
        if (reuseInstalled) portableCliVersion(context, agent)?.let {
            onOutput("Reusing the app's existing compatible CLI release.")
            return it
        }
        val result = ComponentTasks.execute(context, listOf(agent), 3600, onOutput = { onOutput(it) })
        val version = portableCliVersion(context, agent)
        check(result.exitCode == 0 && version != null) {
            result.output.takeLast(2048).ifBlank { "CLI installation failed" }
        }
        return version
    }

    fun version(context: Context, tool: SharedTool): String? = activeRelease(root(context), tool)?.name

    /** A one-shot app-owned operation; never start or connect the public Bridge. */
    private suspend fun componentCommand(context: Context, vararg args: String): String {
        val result = ComponentTasks.execute(context, args.toList(), 120, trimOutput = true)
        if (result.exitCode != 0) throw IOException(result.output.takeLast(2048).ifBlank {
            "Component operation failed (exit ${result.exitCode})"
        })
        return result.output
    }

    private suspend fun componentInventory(context: Context): Map<String, SharedToolInventory> = withContext(Dispatchers.IO) {
        val payload = JSONObject(componentCommand(context, "--inventory"))
        check(payload.optBoolean("success")) { payload.optString("error", "Component inventory failed") }
        val items = payload.getJSONArray("components")
        val components = (0 until items.length()).associate { i ->
            val item = items.getJSONObject(i)
            item.getString("tool") to item
        }
        components.mapValues { (_, item) ->
            val releases = item.getJSONArray("releases")
            SharedToolInventory(
                item.optString("active").takeUnless { item.isNull("active") || it.isBlank() },
                List(releases.length()) { index ->
                    val release = releases.getJSONObject(index)
                    SharedToolRelease(release.getString("version"), release.getLong("bytes"))
                },
                item.getLong("cacheBytes")
            )
        }
    }

    suspend fun inventory(context: Context): Map<SharedTool, SharedToolInventory> {
        val components = componentInventory(context)
        return SharedTool.entries.associateWith { tool ->
            checkNotNull(components[tool.id]) { "Missing component ${tool.id}" }
        }
    }

    internal suspend fun cliInventory(context: Context, agent: String): SharedToolInventory =
        checkNotNull(componentInventory(context)[agent]) { "Missing CLI inventory: $agent" }

    internal suspend fun selectPortableCli(context: Context, agent: String, version: String) {
        require(agent in setOf("agy", "codex", "claude", "opencode") && segment.matches(version))
        componentCommand(context, agent, "--select=$version")
        check(portableCliVersion(context, agent) == version) { "Selected CLI release is incompatible with this runtime" }
    }

    private fun update(tool: SharedTool, state: SharedToolState) = synchronized(lock) {
        val previous = _states.value[tool]?.inventoryRevision ?: 0L
        val revision = if (state.running) previous else previous + 1
        _states.value = _states.value + (tool to state.copy(inventoryRevision = revision))
    }

    private fun startJob(
        tool: SharedTool, failureState: SharedToolState = SharedToolState(), operation: suspend () -> Unit
    ) {
        ComponentTasks.start(
            id = tool.id,
            onStart = { update(tool, SharedToolState(running = true)) },
            onComplete = { failure ->
                if (_states.value[tool]?.running == true) {
                    if (failure is CancellationException || failure == null) update(tool, SharedToolState())
                    else update(tool, failureState.copy(
                        message = failure.message ?: failure.javaClass.simpleName, failed = true
                    ))
                }
            },
            operation = {
                try {
                    operation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    // The UI owns this failure; do not let a root launch's
                    // uncaught exception escape into the Android process.
                    update(tool, failureState.copy(
                        message = failure.message ?: failure.javaClass.simpleName, failed = true
                    ))
                }
            }
        )
    }

    fun select(context: Context, tool: SharedTool, version: String?) {
        val app = context.applicationContext
        startJob(tool) {
            componentCommand(app, tool.id, version?.let { "--select=$it" } ?: "--deactivate")
            update(tool, SharedToolState())
        }
    }

    suspend fun onlineVersions(context: Context, tool: SharedTool): List<String> = withContext(Dispatchers.IO) {
        require(tool.onlineVersions && supported(context))
        val result = ComponentTasks.execute(context, listOf(tool.id, "--list-versions"), 120)
        if (result.exitCode != 0) throw IOException(result.output.takeLast(512))
        val choices = result.output.lineSequence().filter { it.startsWith("AGCLIO_TOOL_VERSION ") }
            .map { it.substringAfter(' ').trim() }.filter { segment.matches(it) }.distinct().take(20).toList()
        if (choices.isEmpty()) throw IOException("No compatible releases")
        choices
    }

    fun install(context: Context, tool: SharedTool, acceptedSdkLicense: Boolean = false,
        requestedVersion: String? = null) {
        val app = context.applicationContext
        if (!supported(app) || (tool.sdkData && !acceptedSdkLicense)) return
        if (requestedVersion != null && (!tool.onlineVersions || !segment.matches(requestedVersion))) return
        val failureState = SharedToolState(retryInstall = true, requestedVersion = requestedVersion)
        startJob(tool, failureState) {
            val args = listOf(tool.id) + when {
                tool.sdkData -> listOf("--accept-android-sdk-license")
                requestedVersion != null -> listOf("--version=$requestedVersion")
                else -> emptyList()
            }
            var progress = SharedToolState(running = true)
            val result = ComponentTasks.execute(app, args, 1800) { line ->
                val bytes = ComponentTasks.downloadedBytes(line)
                progress = if (bytes != null) progress.copy(downloadedBytes = bytes)
                    else progress.copy(message = line.take(512))
                update(tool, progress)
            }
            val selected = version(app, tool)
            val ok = result.exitCode == 0 && selected != null &&
                (requestedVersion == null || selected == requestedVersion)
            val message = result.output.lineSequence().filterNot { it.startsWith("AGCLIO_DOWNLOAD_BYTES ") }
                .joinToString("\n").takeLast(512)
            val outcome = if (ok) SharedToolState() else failureState.copy(failed = true)
            update(tool, outcome.copy(message = message.ifBlank {
                if (ok) "" else "Component installation failed (exit ${result.exitCode})"
            }))
        }
    }

    fun clearDownloadCache(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        if (!supported(app)) return
        startJob(tool) {
            componentCommand(app, tool.id, "--clear-cache")
            update(tool, SharedToolState())
        }
    }

    fun cancel(tool: SharedTool) { ComponentTasks.cancel(tool.id) }

    internal val kernelProjectionTools = setOf(SharedTool.NODE, SharedTool.CODEX_ACP, SharedTool.RIPGREP,
        SharedTool.JQ, SharedTool.FD, SharedTool.NINJA)

    internal data class Mount(val source: String, val guest: String, val pathEntry: String = "$guest/bin")

    /** A single launch snapshot: paths and mounts cannot disagree during an update. */
    internal data class Binding(val mounts: List<Mount>, val sdk: SharedAndroidSdk.Layout? = null,
        val privateCliPaths: List<String> = emptyList(), val privateTools: Map<SharedTool, String> = emptyMap()) {
        fun compatibleWith(policy: LinuxExecPolicy, libc: RuntimeLibc): Boolean =
            when {
                libc != RuntimeLibc.GLIBC -> mounts.isEmpty() && sdk == null && privateCliPaths.isEmpty() && privateTools.isEmpty()
                policy == LinuxExecPolicy.KERNEL_EXEC -> mounts.isEmpty() && sdk == null
                else -> privateCliPaths.isEmpty() && privateTools.isEmpty()
            }
        fun requireComponents(requirements: LinuxExecutorRequirements) {
            require(!requirements.sharedSdk || sdk != null) { "Required shared SDK is unavailable" }
            val missing = requirements.sharedTools.filter { guestRoot(it).isBlank() }
            require(missing.isEmpty()) { "Required shared components unavailable: " + missing.joinToString { it.id } }
        }
        fun path(base: String): String = (privateCliPaths + privateTools.values.map { "$it/bin" } + mounts.map(Mount::pathEntry) + listOfNotNull(sdk?.let { "${it.guestRoot}/build-tools/36.0.0" }) + base).joinToString(":")
        fun encodedMounts(): String = (mounts + sdk?.mounts.orEmpty()).joinToString("\n") { "${it.source}:${it.guest}" }
        fun cliMount(id: String): Mount? = mounts.firstOrNull { it.guest == "/opt/agclio/cli/$id" }
        fun cliPath(id: String): String? {
            cliMount(id)?.let { return "${it.pathEntry}/$id" }
            val paths = when (id) {
                "codex" -> Regex("/opt/agclio/kernel-tools/codex/[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}(/bin)?")
                "opencode", "claude", "agy" -> Regex("/opt/agclio/kernel-cli/$id/[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")
                else -> return null
            }
            return privateCliPaths.singleOrNull(paths::matches)?.let { "$it/$id" }
        }
        fun cliVersion(id: String): String? {
            cliMount(id)?.let { return File(it.source).name }
            val path = cliPath(id) ?: return null
            val directory = path.substringBeforeLast('/')
            return if (id == "codex") directory.removePrefix("/opt/agclio/kernel-tools/codex/").substringBefore('/')
                else directory.substringAfterLast('/')
        }
        fun guestRoot(tool: SharedTool): String = privateTools[tool] ?: mounts.firstOrNull {
            it.guest == "/opt/agclio/tools/${tool.id}"
        }?.guest.orEmpty()
    }

    /**
     * The APP owns every release. A guest sees only its selected version via a bind,
     * not the component repository, active index or unrelated app files.
     * Do not inject glibc into musl or silently substitute writable PRoot mounts.
     */
    internal fun binding(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Binding {
        if (distro.libc != RuntimeLibc.GLIBC || policy != LinuxExecPolicy.DEFAULT) return Binding(emptyList())
        // Resolve each selected release once for both ordinary tools and the SDK view.
        val active = SharedTool.entries.mapNotNull { tool ->
            activeRelease(root, tool)?.takeIf { tool.sdkData || compatibleTool(it, tool, distro.libc) }?.let { tool to it }
        }.toMap()
        val mounts = active.filterKeys { !it.sdkData }.map { (tool, release) ->
            require(':' !in release.path && '\n' !in release.path)
            Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}")
        }
        val cli = listOf("codex", "claude", "opencode", "agy").mapNotNull { id ->
            bindCli(root, id, distro.libc)
        }
        return Binding(cli + mounts, SharedAndroidSdk.layout(root, active))
    }

    private fun compatibleTool(release: File, tool: SharedTool, libc: RuntimeLibc): Boolean = runCatching {
        val elf = RuntimeElf.read(File(release, tool.entryPath))
        elf == null || (elf.abi == "arm64-v8a" && (elf.interpreter == null || elf.libc == libc))
    }.getOrDefault(false)

    /** Match the actual binding implementation before looking at the inventory. */
    internal fun componentMappingFailure(libc: RuntimeLibc, policy: LinuxExecPolicy,
        requirements: LinuxExecutorRequirements): String? {
        if (requirements.sharedTools.isEmpty() && !requirements.sharedSdk) return null
        if (libc != RuntimeLibc.GLIBC) return "Shared components require a glibc guest"
        if (requirements.sharedSdk && policy != LinuxExecPolicy.DEFAULT)
            return "SDK requires Crest read-only mounts"
        val unmappable = requirements.sharedTools.filter {
            it.sdkData || (policy == LinuxExecPolicy.KERNEL_EXEC && it !in kernelProjectionTools)
        }
        return if (unmappable.isEmpty()) null
            else "Shared components cannot be mapped by this executor: " + unmappable.joinToString { it.id }
    }

    /** Read-only inventory check; never project, download or assemble during selection. */
    internal fun missingRequirements(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        requirements: LinuxExecutorRequirements): String? {
        componentMappingFailure(distro.libc, policy, requirements)?.let { return it }
        if (requirements.sharedTools.isEmpty() && !requirements.sharedSdk) return null
        val store = root(context)
        val missing = requirements.sharedTools.filter { tool ->
            tool.sdkData || activeRelease(store, tool)?.let { compatibleTool(it, tool, distro.libc) } != true
        }
        if (missing.isNotEmpty()) return "Missing or incompatible shared components: " + missing.joinToString { it.id }
        if (requirements.sharedSdk) {
            val active = SharedTool.entries.mapNotNull { tool ->
                activeRelease(store, tool)?.takeIf { tool.sdkData || compatibleTool(it, tool, distro.libc) }?.let { tool to it }
            }.toMap()
            val missingSdk = SharedAndroidSdk.missingForLayout(store, active)
            if (missingSdk.isNotEmpty()) return "Missing shared SDK components: " + missingSdk.joinToString { it.id }
        }
        return null
    }

    internal fun binding(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Binding =
        LinuxPreparationGate.withLock(context, distro) {
        if (policy == LinuxExecPolicy.KERNEL_EXEC && distro.libc == RuntimeLibc.GLIBC &&
            LinuxEnvironmentManager.installed(context, distro)) {
            val store = root(context)
            // PRoot cannot protect the shared source. Reuse a private versioned
            // projection for CLI and basic development tools; never copy SDKs
            // or large toolchains just because an ACP process starts.
            val cliPaths = listOf("opencode", "claude", "agy", "codex").mapNotNull { id ->
                val source = bindCli(store, id, distro.libc) ?: return@mapNotNull null
                runCatching {
                    if (id == "codex") {
                        val bundled = source.pathEntry != source.guest
                        ManagedCliProjection.prepareRelease(context, distro, source, id,
                            if (bundled) "bin/codex" else "codex") + if (bundled) "/bin" else ""
                    } else {
                        ManagedCliProjection.prepare(context, distro, source, "kernel-cli", id).substringBeforeLast('/')
                    }
                }.onFailure { android.util.Log.w("SharedTools", "Private CLI projection failed: $id", it) }.getOrNull()
            }
            val projected = kernelProjectionTools.mapNotNull { tool ->
                val release = activeRelease(store, tool)?.takeIf { compatibleTool(it, tool, distro.libc) }
                    ?: return@mapNotNull null
                runCatching {
                    tool to ManagedCliProjection.prepareRelease(context, distro,
                        Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}"), tool.id, tool.entryPath)
                }.onFailure { android.util.Log.w("SharedTools", "Private tool projection failed: ${tool.id}", it) }.getOrNull()
            }.toMap()
            return@withLock Binding(emptyList(), privateCliPaths = cliPaths, privateTools = projected)
        }
        binding(root(context), distro, policy)
    }
}
