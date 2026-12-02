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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private fun target(root: File, componentId: String, targetName: String = TARGET): File? = runCatching {
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        if (!Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) return@runCatching null
        val target = File(store, "$componentId/$targetName")
        target.takeIf { it.canonicalFile == it.absoluteFile && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
    }.getOrNull()

    private fun targetDirectories(root: File, componentId: String, preferred: List<String>): List<File> = runCatching {
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        val componentDir = File(store, componentId)
        if (!Files.isDirectory(componentDir.toPath(), NOFOLLOW_LINKS) ||
            componentDir.canonicalFile != componentDir.absoluteFile) return@runCatching emptyList()
        val discovered = componentDir.listFiles().orEmpty()
            .filter { segment.matches(it.name) && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) && it.canonicalFile == it.absoluteFile }
            .associateBy { it.name }
        val ordered = LinkedHashMap<String, File>()
        for (name in preferred) discovered[name]?.let { ordered[name] = it }
        for ((name, dir) in discovered.entries.sortedBy { it.key }) ordered.putIfAbsent(name, dir)
        ordered.values.toList()
    }.getOrDefault(emptyList())

    internal fun preferredTargetsFor(abi: String, libc: RuntimeLibc, allowGlibcLoader: Boolean = false): List<String> = when (abi) {
        "arm64-v8a" -> when (libc) {
            RuntimeLibc.GLIBC -> listOf("linux-arm64", "linux-arm64-glibc", "linux-arm64-musl")
            RuntimeLibc.MUSL -> listOf("linux-arm64-musl", "linux-arm64")
            RuntimeLibc.BIONIC -> if (allowGlibcLoader) {
                listOf("android-arm64", "linux-arm64-musl", "linux-arm64", "linux-arm64-glibc")
            } else {
                listOf("android-arm64", "linux-arm64-musl", "linux-arm64")
            }
        }
        "x86_64" -> when (libc) {
            RuntimeLibc.GLIBC -> listOf("linux-x64", "linux-x64-glibc", "linux-x64-musl")
            RuntimeLibc.MUSL -> listOf("linux-x64-musl", "linux-x64")
            RuntimeLibc.BIONIC -> listOf("android-x64", "linux-x64-musl", "linux-x64")
        }
        else -> listOf(TARGET)
    }

    private fun abiCompatible(elfAbi: String, requiredAbi: String?): Boolean =
        if (requiredAbi != null) elfAbi == requiredAbi
        else (Build.SUPPORTED_ABIS?.contains(elfAbi) ?: (elfAbi == "arm64-v8a"))

    private fun libcCompatible(elf: RuntimeElf, libc: RuntimeLibc, allowGlibcLoader: Boolean): Boolean =
        elf.interpreter == null || elf.libc == libc || (allowGlibcLoader && elf.libc == RuntimeLibc.GLIBC)

    /** Match the native component worker's standalone Codex package contract.
     * An ELF executable alone cannot establish that its companion resources exist. */
    private fun completeCodexPackage(release: File, expectedVersion: String? = null): Boolean = runCatching {
        val metadata = File(release, "codex-package.json")
        if (!Files.isRegularFile(metadata.toPath(), NOFOLLOW_LINKS) ||
            metadata.canonicalFile != metadata.absoluteFile || metadata.length() !in 1L..(64L * 1024)) return@runCatching false
        val manifest = JSONObject(metadata.readText())
        fun value(key: String) = manifest.optString(key).ifBlank {
            manifest.optString(key.replaceFirstChar { it.uppercaseChar() })
        }
        val version = value("version")
        val entry = File(release, "bin/codex")
        val elf = RuntimeElf.read(entry) ?: return@runCatching false
        val expectedTarget = when (elf.abi) {
            "arm64-v8a" -> "aarch64-unknown-linux-musl"
            "x86_64" -> "x86_64-unknown-linux-musl"
            else -> return@runCatching false
        }
        segment.matches(version) &&
            (expectedVersion == null || version == expectedVersion.removePrefix("rust-v")) &&
            value("target") == expectedTarget && value("entrypoint") == "bin/codex" &&
            listOf("bin/codex", "codex-path/rg", "codex-resources/bwrap").all {
                val file = File(release, it)
                Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
                    file.canonicalFile == file.absoluteFile && file.canExecute() && file.length() > 0L
            }
    }.getOrDefault(false)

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
            !Regex("[a-f0-9]{64}").matches(marker.readText().trim()) ||
            (target.parentFile?.name == "codex" && entryPath == "bin/codex" &&
                !completeCodexPackage(release, version.takeUnless { it.startsWith("local-") }))) null else release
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
    // Scans compatible target inventories under <store>/<id>/<target>/<version> without
    // forcing every environment onto a single linux-arm64 active version.
    private fun bindCli(
        root: File,
        id: String,
        libc: RuntimeLibc,
        abi: String? = Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64-v8a",
        allowGlibcLoader: Boolean = false,
    ): Mount? = runCatching {
        val preferred = preferredTargetsFor(abi ?: "arm64-v8a", libc, allowGlibcLoader)
        for (targetDir in targetDirectories(root, id, preferred)) {
            val candidates = buildList {
                activeVersion(targetDir)?.let(::add)
                // If no active version for this target, fall back to verified installed releases.
                if (isEmpty()) {
                    targetDir.listFiles().orEmpty()
                        .filter { segment.matches(it.name) && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
                        .map { it.name }
                        .sortedDescending()
                        .forEach(::add)
                }
            }
            for (version in candidates) {
                val relative = if (id == "codex") {
                    val legacy = File(targetDir, "$version/codex")
                    if (!Files.exists(File(targetDir, "$version/bin/codex").toPath(), NOFOLLOW_LINKS) &&
                        LegacyCodexComponent.isStaticArm64(legacy)) "codex" else "bin/codex"
                } else id
                val release = verifiedRelease(targetDir, version, relative) ?: continue
                if (':' in release.path || '\n' in release.path) continue
                val entry = File(release, relative)
                val elf = RuntimeElf.read(entry) ?: continue
                if (!abiCompatible(elf.abi, abi) || !libcCompatible(elf, libc, allowGlibcLoader)) continue
                val guest = "/opt/agclio/cli/$id"
                return@runCatching Mount(release.absolutePath, guest, if (relative == "bin/codex") "$guest/bin" else guest)
            }
        }
        null
    }.getOrNull()

    internal fun configuredCliVersion(context: Context, id: String): String? =
        target(root(context), id)?.let(::activeVersion)

    internal fun portableCliVersion(context: Context, id: String): String? =
        bindCli(root(context), id, RuntimeLibc.GLIBC)?.let { File(it.source).name }

    internal fun hasPortableCli(context: Context, id: String): Boolean = portableCliVersion(context, id) != null

    internal fun portableCliBinary(
        context: Context,
        id: String,
        libc: RuntimeLibc,
        allowGlibcLoader: Boolean = false,
    ): File? = bindCli(root(context), id, libc, allowGlibcLoader = allowGlibcLoader)?.let {
        val relative = if (id == "codex" && it.pathEntry != it.guest) "bin/codex" else id
        File(it.source, relative)
    }

    internal fun portableCodexBinary(context: Context, libc: RuntimeLibc): File? =
        portableCliBinary(context, "codex", libc)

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
        if (elf.abi !in Build.SUPPORTED_ABIS || (elf.interpreter != null && elf.libc != libc)) {
            throw java.io.IOException("Codex $version ABI or loader is incompatible (${elf.abi} / ${elf.interpreter}).")
        }
    }

    internal fun portableClaudeBinary(context: Context): File? =
        portableCliBinary(context, "claude", RuntimeLibc.GLIBC)

    internal fun portableAgyBinary(context: Context): File? =
        portableCliBinary(context, "agy", RuntimeLibc.GLIBC)

    internal fun portableOpenCodeBinary(context: Context): File? =
        portableCliBinary(context, "opencode", RuntimeLibc.GLIBC)

    private val cliDownloadLocks = listOf("agy", "claude", "codex", "opencode").associateWith { Mutex() }

    internal suspend fun installPortableCli(
        context: Context, agent: String, env: EnvironmentTarget,
        reuseInstalled: Boolean, onOutput: (String) -> Unit
    ): String = cliDownloadLocks.getValue(agent).withLock {
        // Import can prepare the supported Termux glibc loader on demand.
        val compatibleEnvironment = if (env.id == "app:termux") {
            env.copy(supportsGlibcLoader = true)
        } else env
        val storeRoot = root(context)
        if (reuseInstalled) resolveCompatibleStoreRelease(storeRoot, agent, compatibleEnvironment)?.let { (release, _) ->
            onOutput("Reusing the app's existing CLI release compatible with ${env.title}.")
            return@withLock release.name
        }
        val download = if (env.abi == "arm64-v8a" && env.libc == RuntimeLibc.MUSL) {
            listOf(agent, "--target=linux-arm64-musl")
        } else listOf(agent)
        val result = ComponentTasks.execute(context, download, 3600, onOutput = { onOutput(it) })
        check(result.exitCode == 0) {
            result.output.takeLast(2048).ifBlank { "CLI installation failed" }
        }
        val downloadedVersion = checkNotNull(result.output.lineSequence().lastOrNull {
            it.startsWith("AGCLIO_TOOL_VERSION ")
        }?.substringAfter(' ')?.trim()?.takeIf(segment::matches)) {
            "CLI download did not select a version."
        }
        val (release, _) = checkNotNull(resolveCompatibleStoreRelease(
            storeRoot, agent, compatibleEnvironment, requestedVersion = downloadedVersion
        )) { "CLI $downloadedVersion is incompatible with ${env.title}." }
        release.name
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
            val targets = item.optJSONArray("targets")
            val releases = buildList {
                fun read(entries: org.json.JSONArray) {
                    for (index in 0 until entries.length()) {
                        val release = entries.getJSONObject(index)
                        add(SharedToolRelease(release.getString("version"), release.getLong("bytes")))
                    }
                }
                if (targets == null || targets.length() == 0) read(item.getJSONArray("releases"))
                else for (index in 0 until targets.length()) read(targets.getJSONObject(index).getJSONArray("releases"))
            }.groupBy { it.version }.map { (version, variants) ->
                SharedToolRelease(version, variants.sumOf { it.bytes })
            }
            SharedToolInventory(
                item.optString("active").takeUnless { item.isNull("active") || it.isBlank() },
                releases,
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

    /** One inventory read for the CLI management page, not one worker per CLI. */
    suspend fun cliInventories(context: Context): Map<String, SharedToolInventory> =
        componentInventory(context).filterKeys { id -> cliTools.any { it.id == id } }

    /** Explicit update check: no download, activation, or runtime startup. */
    suspend fun latestCliVersion(context: Context, agent: String): String {
        require(cliTools.any { it.id == agent } && supported(context))
        val output = componentCommand(context, agent, "--latest-version")
        return output.lineSequence().firstOrNull { it.startsWith("AGCLIO_TOOL_VERSION ") }
            ?.substringAfter(' ')?.trim()?.takeIf(segment::matches)
            ?: throw IOException("CLI publisher did not return a version")
    }

    /** Compare release numbers, ignoring build metadata. Null means not comparable. */
    fun compareCliVersions(latest: String, installed: String): Int? {
        val pattern = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")
        val a = pattern.matchEntire(latest) ?: return null
        val b = pattern.matchEntire(installed) ?: return null
        for (i in 1..3) {
            val x = a.groupValues[i].toLongOrNull() ?: return null
            val y = b.groupValues[i].toLongOrNull() ?: return null
            val cmp = x.compareTo(y)
            if (cmp != 0) return cmp
        }
        val preA = a.groupValues[4]
        val preB = b.groupValues[4]
        if (preA == preB) return 0
        if (preA.isEmpty()) return 1
        if (preB.isEmpty()) return -1
        val partsA = preA.split('.')
        val partsB = preB.split('.')
        for (i in 0 until minOf(partsA.size, partsB.size)) {
            val x = partsA[i]
            val y = partsB[i]
            val nx = x.toLongOrNull()
            val ny = y.toLongOrNull()
            val cmp = when {
                nx != null && ny != null -> nx.compareTo(ny)
                nx != null -> -1
                ny != null -> 1
                else -> x.compareTo(y)
            }
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }

    private fun update(tool: SharedTool, state: SharedToolState) = synchronized(lock) {
        val previous = _states.value[tool]?.inventoryRevision ?: 0L
        val revision = if (state.running) previous else previous + 1
        _states.value = _states.value + (tool to state.copy(inventoryRevision = revision))
    }

    private fun startJob(
        tool: SharedTool, failureState: SharedToolState = SharedToolState(),
        exclusiveGroup: String? = null, operation: suspend () -> Unit
    ) {
        ComponentTasks.start(
            id = tool.id,
            exclusiveGroup = exclusiveGroup,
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

    /** Explicit target-native installation, separate from portable SDK/tool releases. */
    fun canInstallNative(context: Context, tool: SharedTool): Boolean =
        NativeToolPackages.supports(RuntimeEnvironments.current(context), tool)

    fun installNative(context: Context, tool: SharedTool, cachedOnly: Boolean = false) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app)
        if (!NativeToolPackages.supports(runtime, tool)) return
        startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
            val result = NativeToolPackages.install(app, runtime, tool, cachedOnly) { line ->
                update(tool, SharedToolState(running = true, message = line.takeLast(512)))
            }
            update(tool, SharedToolState(message = result))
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

    internal data class Mount(val source: String, val guest: String, val pathEntry: String = "$guest/bin")

    /** A single launch snapshot: paths and mounts cannot disagree during an update. */
    internal data class Binding(val mounts: List<Mount>, val sdk: SharedAndroidSdk.Layout? = null,
        val privateTools: Map<SharedTool, String> = emptyMap(),
        val nativeTools: Map<SharedTool, String> = emptyMap()) {
        fun compatibleWith(policy: LinuxExecPolicy, libc: RuntimeLibc): Boolean =
            when {
                libc != RuntimeLibc.GLIBC -> sdk == null && privateTools.isEmpty() &&
                    mounts.all { it.guest.startsWith("/opt/agclio/cli/") } &&
                    (policy != LinuxExecPolicy.KERNEL_EXEC || mounts.isEmpty())
                policy == LinuxExecPolicy.KERNEL_EXEC -> mounts.isEmpty() && sdk?.mounts.orEmpty().isEmpty()
                else -> true
            }
        fun requireComponents(requirements: LinuxExecutorRequirements) {
            require(!requirements.sharedSdk || sdk != null) { "Required shared SDK is unavailable" }
            val missing = requirements.sharedTools.filter { it !in nativeTools && guestRoot(it).isBlank() }
            require(missing.isEmpty()) { "Required shared components unavailable: " + missing.joinToString { it.id } }
        }
        fun path(base: String): String = (privateTools.values.map { "$it/bin" } + mounts.map(Mount::pathEntry) + listOfNotNull(sdk?.let { "${it.guestRoot}/build-tools/36.0.0" }) + base).joinToString(":")
        fun encodedMounts(): String = (mounts + sdk?.mounts.orEmpty()).joinToString("\n") { "${it.source}:${it.guest}" }
        fun guestRoot(tool: SharedTool): String = privateTools[tool] ?: mounts.firstOrNull {
            it.guest == "/opt/agclio/tools/${tool.id}"
        }?.guest.orEmpty()
    }

    /** Only guest-owned installations enter the ordinary launch snapshot. */
    internal fun binding(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        nativeTools: Map<SharedTool, String> = emptyMap(), guestRoot: File? = null): Binding {
        if (distro.libc != RuntimeLibc.GLIBC) return Binding(emptyList(), nativeTools = nativeTools)
        val localTools = guestRoot?.let(::localPortableTools).orEmpty()
        val sdk = guestRoot?.let(SharedAndroidSdk::localLayout)
        return Binding(emptyList(), sdk = sdk, privateTools = localTools, nativeTools = nativeTools)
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
        val unmappable = requirements.sharedTools.filter { it.sdkData }
        return if (unmappable.isEmpty()) null
            else "Shared components cannot be mapped by this executor: " + unmappable.joinToString { it.id }
    }

    /** Read-only inventory check; never project, download or assemble during selection. */
    internal fun missingRequirements(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        requirements: LinuxExecutorRequirements): String? {
        val nativeTools = NativeToolPackages.verifiedGuestTools(LinuxEnvironmentManager.rootfs(context, distro), distro)
        val installed = nativeTools.keys + localPortableTools(LinuxEnvironmentManager.rootfs(context, distro)).keys
        val missing = requirements.sharedTools - installed
        if (missing.isNotEmpty()) return "Install tools into the target environment first: " + missing.joinToString { it.id }
        if (!requirements.sharedSdk) return null
        componentMappingFailure(distro.libc, policy, requirements.copy(sharedTools = emptySet()))?.let { return it }
        if (SharedAndroidSdk.localLayout(LinuxEnvironmentManager.rootfs(context, distro)) == null)
            return "Install Android SDK into the target environment first"
        return null
    }

    fun canImportAndroidSdk(context: Context, runtimeId: String): Boolean {
        val runtime = RuntimeEnvironments.byId(context, runtimeId)
        return runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled &&
            runtime.distro.libc == RuntimeLibc.GLIBC
    }

    fun importAndroidSdk(context: Context, runtimeId: String) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.byId(app, runtimeId) as? RuntimeEnvironment.IndependentLinux ?: return
        if (runtime.distro.libc != RuntimeLibc.GLIBC || !runtime.isInstalled) return
        startJob(SharedTool.ANDROID_BUILD_TOOLS, exclusiveGroup = "native-packages:${runtime.id}") {
            LinuxEnvironmentLease.use(app, runtime.distro).use {
                LinuxPreparationGate.withLock(app, runtime.distro) {
                    SharedAndroidSdk.installFromStore(root(app), LinuxEnvironmentManager.rootfs(app, runtime.distro))
                }
            }
            update(SharedTool.ANDROID_BUILD_TOOLS, SharedToolState(message = "${runtime.distro.title}: Android SDK 已导入"))
        }
    }

    // Portable releases are copied only by an explicit install action. Each
    // guest owns its selected release; changing the repository does not change PATH.
    fun canImportPortableTool(context: Context, tool: SharedTool): Boolean {
        val runtime = RuntimeEnvironments.current(context)
        return !tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS &&
            runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled &&
            runtime.distro.libc == RuntimeLibc.GLIBC && version(context, tool) != null
    }

    fun importPortableTool(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return
        if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS || runtime.distro.libc != RuntimeLibc.GLIBC) return
        startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
            LinuxEnvironmentLease.use(app, runtime.distro).use {
                LinuxPreparationGate.withLock(app, runtime.distro) {
                    val release = activeRelease(root(app), tool) ?: error("软件仓库没有可导入的发行包")
                    check(compatibleTool(release, tool, runtime.distro.libc)) { "发行包与目标环境不兼容" }
                    val guest = ManagedCliProjection.prepareRelease(app, runtime.distro,
                        Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}"), tool.id, tool.entryPath)
                    val guestRoot = LinuxEnvironmentManager.rootfs(app, runtime.distro).canonicalFile
                    val dir = File(guestRoot, guest.removePrefix("/")).parentFile!!
                    check(dir.canonicalFile == dir.absoluteFile && dir.toPath().startsWith(guestRoot.toPath()))
                    val marker = Files.createTempFile(dir.toPath(), ".selected-", ".tmp")
                    try {
                        Files.write(marker, release.name.toByteArray(Charsets.UTF_8))
                        Files.move(marker, File(dir, "selected").toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(marker)
                    }
                    update(tool, SharedToolState(message = "${runtime.distro.title}: 已导入 ${release.name}"))
                }
            }
        }
    }

    internal fun localPortableRelease(root: File, tool: SharedTool): File? = runCatching {
        if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS) return@runCatching null
        val dir = File(root.canonicalFile, "opt/agclio/kernel-tools/${tool.id}")
        if (dir.canonicalFile != dir.absoluteFile) return@runCatching null
        val marker = File(dir, "selected")
        if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 1L..128L)
            return@runCatching null
        val version = marker.readText().trim().takeIf(segment::matches) ?: return@runCatching null
        val release = File(dir, version)
        release.takeIf { it.canonicalFile == it.absoluteFile && File(it, tool.entryPath).canExecute() }
    }.getOrNull()

    internal fun localPortableTools(root: File): Map<SharedTool, String> =
        SharedTool.entries.mapNotNull { tool ->
            val release = localPortableRelease(root, tool) ?: return@mapNotNull null
            tool to "/opt/agclio/kernel-tools/${tool.id}/${release.name}"
        }.toMap()

    /** Export the entire independently installed release, never a lone binary
     * taken out of a distro's package manager. Native packages use their existing archive cache. */
    fun exportPortableTool(context: Context, tool: SharedTool, runtimeId: String) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.byId(app, runtimeId) as? RuntimeEnvironment.IndependentLinux ?: return
        if (runtime.distro.libc != RuntimeLibc.GLIBC || !runtime.isInstalled) return
        startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
            LinuxEnvironmentLease.use(app, runtime.distro).use {
                LinuxPreparationGate.withLock(app, runtime.distro) {
                    val guest = LinuxEnvironmentManager.rootfs(app, runtime.distro)
                    val source = localPortableRelease(guest, tool) ?: error("当前环境没有完整的离线工具发行包")
                    val version = capturePortableRelease(root(app), tool, source)
                    update(tool, SharedToolState(message = "${runtime.distro.title}: 已导出 $version"))
                }
            }
        }
    }

    internal fun capturePortableRelease(store: File, tool: SharedTool, source: File): String {
        require(!tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS)
        require(verifiedRelease(source.parentFile!!, tool, source.name) == source)
        require(compatibleTool(source, tool, RuntimeLibc.GLIBC))
        val target = File(store.canonicalFile, "${tool.id}/$TARGET")
        Files.createDirectories(target.toPath())
        require(target.canonicalFile == target.absoluteFile)
        val stage = Files.createTempDirectory(target.toPath(), ".capture-").toFile()
        try {
            val copied = File(stage, "package")
            copyDirectoryClean(source, copied)
            val digest = packageDigest(copied)
            val version = "local-$digest"
            val dest = File(target, version)
            val existing = verifiedRelease(target, tool, version)
            if (existing != null) {
                check(packageDigest(existing) == digest) { "仓库发行包已损坏" }
            } else {
                File(copied, ".agclio-source-sha256").writeText("$digest\n")
                check(Files.notExists(dest.toPath(), NOFOLLOW_LINKS))
                Files.move(copied.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
            // Publishing a captured version does not switch the store or any guest.
            return version
        } finally { stage.deleteRecursively() }
    }

    internal fun binding(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        requiredTools: Set<SharedTool> = emptySet()): Binding {
        val guestRoot = LinuxEnvironmentManager.rootfs(context, distro)
        val native = requiredTools.mapNotNull { tool ->
            NativeToolPackages.verifiedGuestTool(guestRoot, distro, tool)?.let { tool to it.path }
        }.toMap()
        return binding(root(context), distro, policy, native, guestRoot)
    }

    // =========================================================================
    // Decoupled Software Repository: Environment Inspection & Offline Import
    // =========================================================================

    data class CliToolDescriptor(val id: String, val title: String, val source: String)

    val cliTools: List<CliToolDescriptor> = listOf(
        CliToolDescriptor("agy", "AGY CLI", "Antigravity"),
        CliToolDescriptor("codex", "Codex CLI", "openai/codex"),
        CliToolDescriptor("opencode", "OpenCode CLI", "opencode.ai"),
        CliToolDescriptor("claude", "Claude Code CLI", "Anthropic"),
    )

    data class EnvironmentTarget(
        val id: String,
        val title: String,
        val libc: RuntimeLibc,
        val abi: String,
        val supportsGlibcLoader: Boolean,
        val distro: LinuxTerminalRuntime? = null,
    )

    data class EnvToolStatus(
        val environmentId: String,
        val toolId: String,
        val installed: Boolean,
        val path: String?,
        val version: String?,
        val compatible: Boolean,
        val managedImport: Boolean,
    )

    data class ImportOutcome(
        val toolId: String,
        val environmentId: String,
        val environmentTitle: String,
        val success: Boolean,
        val version: String? = null,
        val missingInStore: Boolean = false,
        val message: String = "",
    )

    fun installedEnvironment(context: Context, runtimeId: String): EnvironmentTarget? {
        val abi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64-v8a"
        if (runtimeId == "app:termux") {
            if (!LocalEnvironmentManager.isTermuxInstalled(context)) return null
            val hasGlibc = File(LocalEnvironmentManager.getPrefixDir(context), "glibc/lib/${LocalEnvironmentManager.GLIBC_LOADER}").isFile
            return EnvironmentTarget(runtimeId, "Termux", RuntimeLibc.BIONIC, abi, supportsGlibcLoader = hasGlibc)
        }
        val distro = LinuxTerminalRuntime.entries.firstOrNull { runtimeId == "app:linux:${it.container}" } ?: return null
        if (!LinuxEnvironmentManager.installed(context, distro)) return null
        return EnvironmentTarget(runtimeId, distro.title, distro.libc, abi, supportsGlibcLoader = false, distro = distro)
    }

    fun installedEnvironments(context: Context): List<EnvironmentTarget> =
        (listOf("app:termux") + LinuxTerminalRuntime.entries.map { "app:linux:${it.container}" })
            .mapNotNull { installedEnvironment(context, it) }

    private fun hostHomeDir(context: Context, env: EnvironmentTarget): File? = when {
        env.id == "app:termux" -> LocalEnvironmentManager.getHomeDir(context).takeIf { it.isDirectory }
        env.distro != null -> File(LinuxEnvironmentManager.rootfs(context, env.distro), "root").takeIf { it.isDirectory }
        else -> null
    }

    private data class ManagedEntry(val version: String, val payload: File)

    /** The one atomic terminal alias identifies both the selected generation and its payload.
     * The shell may enter through a glibc launcher, but the supervisor pins the actual ELF. */
    private fun managedEntry(home: File, toolId: String, resolved: File): ManagedEntry? = runCatching {
        if (toolId !in setOf("agy", "claude", "codex", "opencode")) return@runCatching null
        val base = File(home.canonicalFile, ".local/share/agclio/cli/$toolId")
        if (base.canonicalFile != base.absoluteFile || !resolved.toPath().startsWith(base.toPath())) return@runCatching null
        val relative = base.toPath().relativize(resolved.toPath())
        if (relative.nameCount < 3) return@runCatching null
        val version = relative.getName(0).toString()
        val generation = relative.getName(1).toString()
        if (!segment.matches(version) || !generation.matches(Regex("[a-f0-9-]{36}"))) return@runCatching null
        val release = File(base, "$version/$generation")
        val packageDir = File(release, "package")
        val payload = if (toolId == "codex" && File(packageDir, "bin/codex").isFile)
            File(packageDir, "bin/codex") else File(packageDir, toolId)
        if (resolved != payload && resolved != File(release, "launcher")) return@runCatching null
        if (!payload.isFile || !payload.canExecute() || payload.canonicalFile != payload.absoluteFile) return@runCatching null
        ManagedEntry(version, payload)
    }.getOrNull()

    internal fun termuxManagedPayload(context: Context, executable: File): File? = runCatching {
        val home = LocalEnvironmentManager.getHomeDir(context).canonicalFile
        val resolved = executable.canonicalFile
        val base = File(home, ".local/share/agclio/cli").toPath()
        if (!resolved.toPath().startsWith(base)) return@runCatching null
        val relative = base.relativize(resolved.toPath())
        if (relative.nameCount < 2) return@runCatching null
        managedEntry(home, relative.getName(0).toString(), resolved)?.payload
    }.getOrNull()

    /** Version identity follows the actual pinned payload, not the mutable active alias.
     * Custom binaries and unverified legacy paths must not inherit another CLI's version. */
    internal fun versionForResolvedCli(runtime: RuntimeEnvironment, toolId: String, executable: String): String? = runCatching {
        val home = when (runtime) {
            is RuntimeEnvironment.Termux -> File(runtime.homePath).canonicalFile
            is RuntimeEnvironment.IndependentLinux -> File(
                LinuxEnvironmentManager.rootfs(runtime.context, runtime.distro).canonicalFile, "root")
            else -> return@runCatching null
        }
        val prefix = runtime.homePath.trimEnd('/') + "/"
        if (!executable.startsWith(prefix)) return@runCatching null
        versionForHomeCli(home, toolId, executable.removePrefix(prefix), runtime is RuntimeEnvironment.IndependentLinux)
    }.getOrNull()

    internal fun versionForHomeCli(home: File, toolId: String, relative: String, guest: Boolean): String? = runCatching {
        val resolved = SharedCliReuse.resolveInHome(home, relative, guest) ?: return@runCatching null
        // A managed generation encodes its own immutable version. Do not consult
        // the current alias: it can change after an instance has pinned its path.
        managedEntry(home, toolId, resolved)?.version
    }.getOrNull()

    internal fun readInstalledCliVersion(homeDir: File, toolId: String): String? = runCatching {
        val resolved = SharedCliReuse.resolveInHome(homeDir, ".local/bin/$toolId", guest = false)
            ?.takeIf { it.isFile && it.canExecute() } ?: return@runCatching null
        managedEntry(homeDir, toolId, resolved)?.let { return@runCatching it.version }
        // Compatibility for installations predating immutable generation directories.
        val marker = File(homeDir, ".local/share/agclio/installed/$toolId.version")
        if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) && marker.length() in 1L..129L) {
            marker.readText().trim().takeIf { it.isNotEmpty() }
        } else null
    }.getOrNull()

    private val cliHomeBins = listOf(".local/bin", ".codex/packages/standalone/current/bin",
        ".opencode/bin", ".gemini/bin", ".bun/bin", ".npm-global/bin")

    internal fun cliHomePath(home: String): String = cliHomeBins.joinToString(":") { "$home/$it" }

    private fun envCliCandidates(toolId: String): List<String> = cliHomeBins.map { "$it/$toolId" }

    fun inspectEnvironmentCli(context: Context, env: EnvironmentTarget, toolId: String): EnvToolStatus {
        val home = hostHomeDir(context, env)
            ?: return EnvToolStatus(env.id, toolId, false, null, null, false, false)
        val isGuest = env.distro != null
        // Fixed O(1) lookup order: Agclio's canonical ~/.local/bin first, then known legacy
        // CLI home dirs, then the environment's fixed system bin dirs (no recursive scanning).
        for (rel in envCliCandidates(toolId)) {
            val resolved = SharedCliReuse.resolveInHome(home, rel, guest = isGuest) ?: continue
            if (!resolved.isFile || !resolved.canExecute()) continue
            val entry = managedEntry(home, toolId, resolved)
            val binary = entry?.payload ?: resolved
            val elf = runCatching { RuntimeElf.read(binary) }.getOrNull()
            val packageComplete = toolId != "codex" || binary.parentFile?.name != "bin" ||
                entry == null && !binary.path.contains("/.codex/packages/standalone/") &&
                    !binary.path.contains("/.local/share/agclio/cli/codex/") ||
                completeCodexPackage(checkNotNull(binary.parentFile?.parentFile))
            val compatible = packageComplete && (elf == null ||
                (abiCompatible(elf.abi, env.abi) && libcCompatible(elf, env.libc, env.supportsGlibcLoader)))
            val version = entry?.version ?: readInstalledCliVersion(home, toolId).takeIf { rel == ".local/bin/$toolId" }
            val managed = version != null && rel == ".local/bin/$toolId"
            val displayPath = if (entry != null || (managed && toolId == "codex")) {
                if (isGuest) "/root/" + home.canonicalFile.toPath().relativize(binary.toPath()).toString()
                else binary.absolutePath
            } else if (isGuest) "/root/$rel" else File(home, rel).absolutePath
            return EnvToolStatus(env.id, toolId, true, displayPath, version, compatible, managed)
        }
        val systemBins: List<Pair<File, String>> = if (isGuest) {
            val root = LinuxEnvironmentManager.rootfs(context, env.distro!!)
            listOf(
                File(root, "usr/local/bin/$toolId") to "/usr/local/bin/$toolId",
                File(root, "usr/bin/$toolId") to "/usr/bin/$toolId",
            )
        } else {
            val prefixBin = LocalEnvironmentManager.getBinDir(context)
            val candidate = File(prefixBin, toolId)
            listOf(candidate to candidate.absolutePath)
        }
        for ((file, displayPath) in systemBins) {
            if (!file.isFile || !file.canExecute()) continue
            val elf = runCatching { RuntimeElf.read(file) }.getOrNull()
            val compatible = elf == null || (abiCompatible(elf.abi, env.abi) && libcCompatible(elf, env.libc, env.supportsGlibcLoader))
            return EnvToolStatus(env.id, toolId, true, displayPath, null, compatible, false)
        }
        return EnvToolStatus(env.id, toolId, false, null, null, false, false)
    }

    private data class ExternalCliStamp(val path: String, val key: String?, val size: Long,
        val modified: java.nio.file.attribute.FileTime, val created: java.nio.file.attribute.FileTime)
    private data class ExternalCliVersion(val stamp: ExternalCliStamp, val version: String)
    private val externalCliVersions = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, ExternalCliVersion>()

    private fun externalCliStamp(runtime: RuntimeEnvironment, path: String): ExternalCliStamp? = runCatching {
        val file = when (runtime) {
            is RuntimeEnvironment.IndependentLinux ->
                LinuxRootfsIdentity.resolve(LinuxEnvironmentManager.rootfs(runtime.context, runtime.distro), path)
            else -> File(path).canonicalFile
        } ?: return null
        val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) return null
        ExternalCliStamp(file.absolutePath, attrs.fileKey()?.toString(), attrs.size(),
            attrs.lastModifiedTime(), attrs.creationTime())
    }.getOrNull()

    // Management-page fallback for CLI binaries installed outside the app's versioned repository.
    // Do not run a subprocess for known versions, or during Agent startup.
    suspend fun readCliVersionForDisplay(runtime: RuntimeEnvironment, status: EnvToolStatus): EnvToolStatus {
        val path = status.path ?: return status
        if (status.version != null || !status.installed || !status.compatible ||
            runtime.id != status.environmentId || !runtime.supportsStdio) return status
        val key = runtime.id to status.toolId
        val stamp = externalCliStamp(runtime, path)
        externalCliVersions[key]?.takeIf { it.stamp == stamp }?.let { return status.copy(version = it.version) }
        return try {
            val result = runtime.executeArgv(listOf(path, "--version"), timeoutSeconds = 5)
            val version = if (result.exitCode == 0) parseCliVersionOutput(result.output) else null
            if (version != null && stamp != null && externalCliStamp(runtime, path) == stamp)
                externalCliVersions[key] = ExternalCliVersion(stamp, version)
            status.copy(version = version)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            status
        }
    }

    internal fun parseCliVersionOutput(output: String): String? {
        val pattern = Regex("""^\s*(?:(?:agy|antigravity|codex(?:-cli)?|opencode|claude(?: code)?)\s+(?:version\s+)?)?v?(\d+\.\d+\.\d+(?:[-+][\w.+-]+)?)(?:\s+\(Claude Code\))?\s*$""", RegexOption.IGNORE_CASE)
        return output.lineSequence().mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }.firstOrNull()
    }

    fun inspectCurrentEnvironmentCli(context: Context, toolId: String): EnvToolStatus? {
        val currentId = RuntimeEnvironments.current(context).identity.id
        val env = installedEnvironment(context, currentId) ?: return null
        return inspectEnvironmentCli(context, env, toolId)
    }

    /** Direct O(1) lookup for whether a non-SDK development tool (node, git, python, etc.)
     * is already installed in the given environment's fixed bin directories. */
    fun inspectEnvironmentDevTool(context: Context, env: EnvironmentTarget, tool: SharedTool): EnvToolStatus {
        if (tool.sdkData) return EnvToolStatus(env.id, tool.id, false, null, null, false, false)
        env.distro?.let { distro ->
            val root = LinuxEnvironmentManager.rootfs(context, distro)
            localPortableRelease(root, tool)?.let { release ->
                return EnvToolStatus(env.id, tool.id, true,
                    "/opt/agclio/kernel-tools/${tool.id}/${release.name}/${tool.entryPath}",
                    release.name, true, true)
            }
            NativeToolPackages.verifiedGuestTool(root, distro, tool)?.let {
                return EnvToolStatus(env.id, tool.id, true, it.path, it.version, true, true)
            }
        }
        val names = buildList {
            add(tool.executable)
            if (tool == SharedTool.PYTHON) {
                add("python3")
                add("python")
            }
        }.distinct()
        val home = hostHomeDir(context, env)
        val isGuest = env.distro != null
        val candidates = buildList<Pair<File, String>> {
            for (exe in names) {
                if (home != null) {
                    val localBin = File(home, ".local/bin/$exe")
                    add(localBin to if (isGuest) "/root/.local/bin/$exe" else localBin.absolutePath)
                }
                if (isGuest) {
                    val root = LinuxEnvironmentManager.rootfs(context, env.distro!!)
                    add(File(root, "usr/local/bin/$exe") to "/usr/local/bin/$exe")
                    add(File(root, "usr/bin/$exe") to "/usr/bin/$exe")
                } else {
                    val bin = File(LocalEnvironmentManager.getBinDir(context), exe)
                    add(bin to bin.absolutePath)
                }
            }
        }
        for ((file, displayPath) in candidates) {
            if (!file.isFile || !file.canExecute()) continue
            val elf = runCatching { RuntimeElf.read(file) }.getOrNull()
            val compatible = elf == null || (abiCompatible(elf.abi, env.abi) && libcCompatible(elf, env.libc, env.supportsGlibcLoader))
            return EnvToolStatus(env.id, tool.id, true, displayPath, null, compatible, false)
        }
        return EnvToolStatus(env.id, tool.id, false, null, null, false, false)
    }

    fun inspectAllEnvironments(context: Context): Map<String, List<EnvToolStatus>> =
        installedEnvironments(context).associate { env ->
            env.id to cliTools.map { inspectEnvironmentCli(context, env, it.id) }
        }

    private fun resolveCompatibleStoreRelease(
        root: File,
        toolId: String,
        env: EnvironmentTarget,
        requestedVersion: String? = null,
    ): Pair<File, String>? {
        val preferred = preferredTargetsFor(env.abi, env.libc, env.supportsGlibcLoader)
        for (targetDir in targetDirectories(root, toolId, preferred)) {
            val versions = if (requestedVersion != null) {
                listOf(requestedVersion)
            } else {
                buildList {
                    activeVersion(targetDir)?.let(::add)
                    targetDir.listFiles().orEmpty()
                        .filter { segment.matches(it.name) && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
                        .map { it.name }
                        .sortedDescending()
                        .filterNot { it in this }
                        .forEach(::add)
                }
            }
            for (ver in versions) {
                val relative = if (toolId == "codex") {
                    val legacy = File(targetDir, "$ver/codex")
                    if (!Files.exists(File(targetDir, "$ver/bin/codex").toPath(), NOFOLLOW_LINKS) &&
                        LegacyCodexComponent.isStaticArm64(legacy)) "codex" else "bin/codex"
                } else toolId
                val release = verifiedRelease(targetDir, ver, relative) ?: continue
                val entry = File(release, relative)
                val elf = runCatching { RuntimeElf.read(entry) }.getOrNull() ?: continue
                if (abiCompatible(elf.abi, env.abi) && libcCompatible(elf, env.libc, env.supportsGlibcLoader)) {
                    return release to relative
                }
            }
        }
        return null
    }

    private fun copyDirectoryClean(sourceDir: File, destDir: File) {
        val srcPath = sourceDir.canonicalFile.toPath()
        val parent = checkNotNull(destDir.parentFile)
        Files.createDirectories(parent.toPath())
        val stage = Files.createTempDirectory(parent.toPath(), ".import-")
        try {
            Files.walkFileTree(srcPath, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(dir: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    Files.createDirectories(stage.resolve(srcPath.relativize(dir)))
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    val out = stage.resolve(srcPath.relativize(file))
                    if (attrs.isSymbolicLink) {
                        val link = Files.readSymbolicLink(file)
                        require(!link.isAbsolute && file.parent.resolve(link).normalize().startsWith(srcPath) &&
                            Files.exists(file) && file.toRealPath().startsWith(srcPath)) {
                            "Unsafe symlink in package"
                        }
                        Files.createSymbolicLink(out, link)
                    } else if (attrs.isRegularFile) {
                        Files.copy(file, out)
                        if (Files.isExecutable(file)) check(out.toFile().setExecutable(true, true))
                    } else {
                        error("Unsupported package entry: $file")
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
            // Never replace an existing package (it may be used by a live instance).
            check(Files.notExists(destDir.toPath(), NOFOLLOW_LINKS)) { "Package destination already exists" }
            Files.move(stage, destDir.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) stage.toFile().deleteRecursively()
        }
    }

    /**
     * Complete service packages use the same repository, safe whole-tree
     * copy and content identity as CLI packages. The caller supplies an exact
     * runtime compatibility fingerprint and must validate execution before
     * publishing the imported generation in its service environment.
     * Neither service state nor credentials belong in this interface.
     */
    private fun servicePackageTarget(context: Context, service: String, fingerprint: String, version: String): File {
        require(segment.matches(service) && segment.matches(version) &&
            fingerprint.matches(Regex("[a-f0-9]{64}")))
        val repository = File(context.filesDir.canonicalFile, "components")
        val release = File(repository, "$service/npm-$fingerprint/$version")
        require(release.canonicalFile == release.absoluteFile)
        return release
    }

    fun restoreServicePackage(context: Context, service: String, fingerprint: String,
        version: String, candidate: File): Boolean {
        val release = servicePackageTarget(context, service, fingerprint, version)
        val marker = File(release, ".agclio-source-sha256")
        if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) ||
            marker.length() !in 64L..65L) return false
        val digest = marker.readText().trim()
        if (!digest.matches(Regex("[a-f0-9]{64}")) || packageDigest(release) != digest) return false
        copyDirectoryClean(release, candidate)
        try {
            check(packageDigest(candidate) == digest) { "Service package copy verification failed" }
            Files.delete(File(candidate, marker.name).toPath())
            return true
        } catch (failure: Exception) {
            candidate.deleteRecursively()
            throw failure
        }
    }

    fun retainServicePackage(context: Context, service: String, fingerprint: String,
        version: String, source: File) {
        val release = servicePackageTarget(context, service, fingerprint, version)
        val marker = File(release, ".agclio-source-sha256")
        // A concurrent publisher may have already retained the same release.
        if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) &&
            marker.length() in 64L..65L && marker.readText().trim() == packageDigest(release)) return
        check(Files.notExists(release.toPath(), NOFOLLOW_LINKS)) { "Cached service release is incomplete" }
        val parent = checkNotNull(release.parentFile)
        Files.createDirectories(parent.toPath())
        val stage = Files.createTempDirectory(parent.toPath(), ".retain-").toFile()
        try {
            val packageDir = File(stage, "package")
            copyDirectoryClean(source, packageDir)
            val digest = packageDigest(packageDir)
            check(packageDigest(source) == digest) { "Service package changed during capture" }
            File(packageDir, marker.name).writeText("$digest\n")
            try {
                Files.move(packageDir.toPath(), release.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (failure: java.io.IOException) {
                if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) ||
                    marker.length() !in 64L..65L || marker.readText().trim() != packageDigest(release)) throw failure
            }
        } finally {
            stage.deleteRecursively()
        }
    }

    /** Offline-first import from App Software Repository into the target environment's
     * native install directory (~/.local/bin and ~/.local/share/agclio/cli).
     * Never copies accounts, auth, HOME, config, or user data. */
    suspend fun importCliToEnvironment(
        context: Context,
        toolId: String,
        env: EnvironmentTarget,
        requestedVersion: String? = null,
        force: Boolean = false,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val existing = inspectEnvironmentCli(app, env, toolId)
        if (!force && existing.installed && existing.compatible &&
            (requestedVersion == null || existing.version == requestedVersion)) {
            val label = existing.version ?: existing.path.orEmpty()
            return@withContext ImportOutcome(
                toolId = toolId,
                environmentId = env.id,
                environmentTitle = env.title,
                success = true,
                version = existing.version,
                message = "${env.title} 已有兼容安装文件 $toolId ($label)，跳过重复导入",
            )
        }
        val storeRoot = root(app)
        var resolved = resolveCompatibleStoreRelease(storeRoot, toolId, env, requestedVersion)
        if (resolved == null && env.id == "app:termux" && !env.supportsGlibcLoader) {
            // An explicit import into Termux must prepare its own loader even if
            // another runtime is currently selected.
            val ready = LinuxEnvironmentLease.useTermux(app).use {
                LocalEnvironmentManager.ensureTermuxGlibcEnvironment(app)
            }
            if (ready) resolved = resolveCompatibleStoreRelease(storeRoot, toolId,
                env.copy(supportsGlibcLoader = true), requestedVersion)
        }
        val selectedRelease = resolved ?: return@withContext ImportOutcome(
                toolId = toolId,
                environmentId = env.id,
                environmentTitle = env.title,
                success = false,
                missingInStore = true,
                message = "软件仓库缺少兼容 ${env.title} (${env.libc.name.lowercase()}) 的 $toolId 安装包，请先下载。",
            )
        val (releaseDir, relativeEntry) = selectedRelease
        val version = releaseDir.name
        val home = hostHomeDir(app, env)
            ?: return@withContext ImportOutcome(toolId, env.id, env.title, false, message = "目标环境目录不可用：${env.title}")

        fun performInstall(): ImportOutcome {
            val canonicalHome = home.canonicalFile
            val binDir = File(canonicalHome, ".local/bin")
            check(binDir.canonicalFile == binDir.absoluteFile) { "CLI 安装目录被重定向" }
            Files.createDirectories(binDir.toPath())
            val destBin = File(binDir, toolId)
            // A repeated install/update of the identical unmodified package need
            // not allocate another immutable generation. Do not reuse a Hub-patched
            // executable, incomplete package, or launcher with stale loader arguments.
            val activeEntry = SharedCliReuse.resolveInHome(canonicalHome, ".local/bin/$toolId", guest = env.distro != null)
            val active = activeEntry?.let { managedEntry(canonicalHome, toolId, it) }
            if (active?.version == version && activeEntry != null) {
                val activePackage = File(active.payload.path.removeSuffix("/$relativeEntry"))
                val expectedEntry = File(activePackage, relativeEntry)
                val identical = runCatching {
                    check(expectedEntry == active.payload && activePackage.name == "package")
                    check(packageDigest(activePackage) == packageDigest(releaseDir))
                    if (env.id == "app:termux") {
                        val loader = TermuxProcessEnvironment.glibcStdioPlan(app, active.payload, emptyList())
                        if (loader != null) {
                            val shell = File(LocalEnvironmentManager.getBinDir(app), "bash")
                            check(shell.canExecute())
                            val launcher = File(activePackage.parentFile, "launcher")
                            check(activeEntry == launcher && launcher.canExecute() &&
                                launcher.readText() == "#!" + shell.absolutePath + "\n" +
                                    loader.shellExec(forwardArguments = true) + "\n")
                        } else check(activeEntry == active.payload)
                    } else check(activeEntry == active.payload)
                    true
                }.getOrDefault(false)
                if (identical) return ImportOutcome(toolId, env.id, env.title, true, version = version,
                    message = "已复用 ${env.title} 中完整且未修改的 $toolId $version")
            }
            val generation = File(canonicalHome,
                ".local/share/agclio/cli/$toolId/$version/${java.util.UUID.randomUUID()}")
            check(generation.canonicalFile == generation.absoluteFile)
            val packageDir = File(generation, "package")
            val targetEntry = File(packageDir, relativeEntry)
            var activated = false
            try {
                // Copy all package resources into a new generation, never replace a live one.
                copyDirectoryClean(releaseDir, packageDir)
                check(targetEntry.isFile && targetEntry.canExecute()) { "发行包缺少可执行入口" }
                if (toolId == "codex" && relativeEntry == "bin/codex") {
                    check(completeCodexPackage(packageDir)) { "Codex 发行包不完整" }
                    if (version.startsWith("local-")) {
                        check(version == "local-" + packageDigest(packageDir)) { "本地 Codex 整包校验失败" }
                    }
                }
                val terminalEntry = if (env.id == "app:termux") {
                    val loader = TermuxProcessEnvironment.glibcStdioPlan(app, targetEntry, emptyList())
                    if (loader != null) {
                        val shell = File(LocalEnvironmentManager.getBinDir(app), "bash")
                        check(shell.canExecute()) { "Termux shell unavailable" }
                        val launcher = File(generation, "launcher")
                        launcher.writeText("#!${shell.absolutePath}\n" + loader.shellExec(forwardArguments = true) + "\n")
                        check(launcher.setExecutable(true, true))
                        launcher
                    } else targetEntry
                } else targetEntry
                val tmpLink = Files.createTempFile(binDir.toPath(), ".$toolId-link-", ".tmp")
                try {
                    Files.deleteIfExists(tmpLink)
                    Files.createSymbolicLink(tmpLink, binDir.toPath().relativize(terminalEntry.toPath()))
                    Files.move(tmpLink, destBin.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    activated = true
                } finally {
                    Files.deleteIfExists(tmpLink)
                }
                return ImportOutcome(toolId, env.id, env.title, true, version = version,
                    message = "已导入 $toolId $version 到 ${env.title}")
            } finally {
                if (!activated && generation.exists()) generation.deleteRecursively()
            }
        }

        return@withContext try {
            if (env.distro != null) {
                LinuxPreparationGate.withLock(app, env.distro) {
                    LinuxEnvironmentLease.use(app, env.distro).use { performInstall() }
                }
            } else {
                LinuxEnvironmentLease.useTermux(app).use { performInstall() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ImportOutcome(toolId, env.id, env.title, false, message = failure.message ?: failure.javaClass.simpleName)
        }
    }

    suspend fun importCliBatch(
        context: Context,
        toolIds: List<String>,
        envIds: List<String>,
        versionOverrides: Map<String, String> = emptyMap(),
    ): List<ImportOutcome> = withContext(Dispatchers.IO) {
        val envs = installedEnvironments(context).associateBy { it.id }
        val results = mutableListOf<ImportOutcome>()
        for (envId in envIds.distinct()) {
            val env = envs[envId]
            for (toolId in toolIds.distinct()) {
                results += if (env != null) importCliToEnvironment(context, toolId, env, versionOverrides[toolId])
                    else ImportOutcome(toolId, envId, envId, false, message = "目标环境不存在或不支持导入")
            }
        }
        results
    }

    /** Capture an already-installed compatible CLI from an existing environment into
     * the App Software Repository so other compatible environments can import it offline. */
    suspend fun importCliFromEnvironmentToStore(
        context: Context,
        toolId: String,
        env: EnvironmentTarget,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val home = hostHomeDir(app, env)
            ?: return@withContext ImportOutcome(toolId, env.id, env.title, false, message = "来源环境不可用")
        val isGuest = env.distro != null
        val sourceFile = envCliCandidates(toolId)
            .mapNotNull { SharedCliReuse.resolveInHome(home, it, guest = isGuest) }
            .map { managedEntry(home, toolId, it)?.payload ?: it }
            .firstOrNull { it.isFile && it.canExecute() }
            ?: return@withContext ImportOutcome(toolId, env.id, env.title, false, message = "${env.title} 中未找到已安装的 $toolId")
        val elf = runCatching { RuntimeElf.read(sourceFile) }.getOrNull()
            ?: return@withContext ImportOutcome(toolId, env.id, env.title, false, message = "$toolId 不是可直接复用的 ELF 二进制")
        val targetName = when {
            elf.abi == "x86_64" -> "linux-x64"
            elf.libc == RuntimeLibc.MUSL -> "linux-arm64-musl"
            elf.libc == RuntimeLibc.BIONIC -> "android-arm64"
            else -> TARGET
        }
        if (toolId == "codex") {
            val bundle = sourceFile.parentFile?.takeIf { it.name == "bin" }?.parentFile
            if (bundle == null || !completeCodexPackage(bundle)) {
                return@withContext ImportOutcome(toolId, env.id, env.title, false,
                    message = "无法确认 Codex 完整发行包；请使用包含元数据及辅助资源的独立发行包")
            }
            return@withContext captureCodexPackage(app, env, bundle, targetName)
        }
        val sha256 = java.security.MessageDigest.getInstance("SHA-256").let { md ->
            sourceFile.inputStream().use { input ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        val version = "local-${sha256.take(10)}"
        val targetDir = File(root(app), "$toolId/$targetName")
        val destDir = File(targetDir, version)
        if (verifiedRelease(targetDir, version, toolId) != null) {
            return@withContext ImportOutcome(toolId, env.id, env.title, true, version = version, message = "仓库已包含相同校验的 $toolId ($version)")
        }
        try {
            Files.createDirectories(targetDir.toPath())
            val stage = Files.createTempDirectory(root(app).toPath(), ".stage-capture-").toFile()
            try {
                val destBin = File(stage, toolId)
                Files.copy(sourceFile.toPath(), destBin.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                check(destBin.setExecutable(true, true))
                File(stage, ".agclio-source-sha256").writeText("$sha256\n")
                Files.move(stage.toPath(), destDir.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally {
                if (stage.exists()) stage.deleteRecursively()
            }
            ImportOutcome(toolId, env.id, env.title, true, version = version, message = "已从 ${env.title} 采集 $toolId ($version) 到软件仓库")
        } catch (failure: Exception) {
            ImportOutcome(toolId, env.id, env.title, false, message = failure.message ?: failure.javaClass.simpleName)
        }
    }

    /** Local identity includes the entire package, not merely the CLI ELF.
     * This does not claim publisher provenance for a locally captured release. */
    private fun packageDigest(bundle: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val base = bundle.toPath()
        fun field(value: String) {
            md.update(value.toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
        }
        Files.walk(base).use { paths ->
            paths.sorted().forEach { file ->
                if (file == base || base.relativize(file).toString() == ".agclio-source-sha256") return@forEach
                field(base.relativize(file).toString())
                when {
                    Files.isSymbolicLink(file) -> {
                        field("link")
                        field(Files.readSymbolicLink(file).toString())
                    }
                    Files.isDirectory(file, NOFOLLOW_LINKS) -> field("directory")
                    Files.isRegularFile(file, NOFOLLOW_LINKS) -> {
                        field(if (Files.isExecutable(file)) "executable" else "file")
                        field(Files.size(file).toString())
                        Files.newInputStream(file).use { input ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                val count = input.read(buf)
                                if (count < 0) break
                                md.update(buf, 0, count)
                            }
                        }
                    }
                    else -> error("Unsupported Codex package entry: $file")
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun captureCodexPackage(context: Context, env: EnvironmentTarget, bundle: File, targetName: String): ImportOutcome {
        val toolId = "codex"
        return try {
            val targetDir = File(root(context), "$toolId/$targetName")
            Files.createDirectories(targetDir.toPath())
            val stage = Files.createTempDirectory(targetDir.toPath(), ".capture-").toFile()
            try {
                val copied = File(stage, "package")
                copyDirectoryClean(bundle, copied)
                check(completeCodexPackage(copied)) { "Codex 发行包不完整" }
                val digest = packageDigest(copied)
                val version = "local-$digest"
                val dest = File(targetDir, version)
                val existing = verifiedRelease(targetDir, version, "bin/codex")
                if (existing != null) {
                    check(packageDigest(existing) == digest) { "现有 Codex 发行包资源校验失败" }
                } else {
                    File(copied, ".agclio-source-sha256").writeText("$digest\n")
                    check(Files.notExists(dest.toPath(), NOFOLLOW_LINKS)) { "已存在不完整的 Codex 发行包" }
                    Files.move(copied.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                }
                ImportOutcome(toolId, env.id, env.title, true, version = version,
                    message = "已采集完整 Codex 发行包 ($version)")
            } finally {
                stage.deleteRecursively()
            }
        } catch (failure: Exception) {
            ImportOutcome(toolId, env.id, env.title, false, message = failure.message ?: failure.javaClass.simpleName)
        }
    }

}
