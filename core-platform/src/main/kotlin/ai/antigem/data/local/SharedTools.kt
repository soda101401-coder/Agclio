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
import org.json.JSONArray
import org.json.JSONObject

enum class SharedTool(val id: String, val title: String, val source: String, val executable: String = id,
    val sdkData: Boolean = false) {
    NODE("node", "Node.js / npm", "nodejs.org"),
    PYTHON("python", "Python 3.12 / pip", "Astral python-build-standalone", "python3.12"),
    BUN("bun", "Bun", "oven-sh/bun"),
    GO("go", "Go", "go.dev"),
    RUST("rust", "Rust / Cargo", "static.rust-lang.org", "rustc"),
    JAVA("java", "Java 21 / JDK", "Eclipse Adoptium"),
    GIT("git", "Git", "系统原生软件包"),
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
    val downloadedBytes: Long? = null, val totalBytes: Long? = null, val extracting: Boolean = false,
    val inventoryRevision: Long = 0, val retryInstall: Boolean = false, val requestedVersion: String? = null)

data class SharedToolRelease(val version: String, val bytes: Long)
data class SharedToolInventory(val active: String?, val releases: List<SharedToolRelease>, val cacheBytes: Long = 0) {
    val bytes: Long get() = releases.sumOf { it.bytes }
}

/** Shared component UI and Android environment integration for the native repository. */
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

    private fun abiCompatible(elfAbi: String, requiredAbi: String?): Boolean =
        if (requiredAbi != null) elfAbi == requiredAbi
        else (Build.SUPPORTED_ABIS?.contains(elfAbi) ?: (elfAbi == "arm64-v8a"))

    private fun libcCompatible(elf: RuntimeElf, libc: RuntimeLibc, allowGlibcLoader: Boolean): Boolean =
        elf.interpreter == null || elf.libc == libc || (allowGlibcLoader && elf.libc == RuntimeLibc.GLIBC)

    /** Match the native component worker's standalone Codex package contract.
     * An ELF executable alone cannot establish that its companion resources exist. */
    private fun completeCodexPackage(release: File, elf: RuntimeElf, expectedVersion: String? = null): Boolean = runCatching {
        val metadata = File(release, "codex-package.json")
        if (!Files.isRegularFile(metadata.toPath(), NOFOLLOW_LINKS) ||
            metadata.canonicalFile != metadata.absoluteFile || metadata.length() !in 1L..(64L * 1024)) return@runCatching false
        val manifest = JSONObject(metadata.readText())
        fun value(key: String) = manifest.optString(key).ifBlank {
            manifest.optString(key.replaceFirstChar { it.uppercaseChar() })
        }
        val version = value("version")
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

    fun version(context: Context, tool: SharedTool): String? = activeRelease(root(context), tool)?.name

    /** A one-shot app-owned operation; never start or connect the public Bridge. */
    private suspend fun componentCommand(context: Context, vararg args: String): String {
        val result = ComponentTasks.execute(context, args.toList(), 120, trimOutput = true)
        if (result.exitCode != 0) throw IOException(result.output.takeLast(2048).ifBlank {
            "Component operation failed (exit ${result.exitCode})"
        })
        return result.output
    }

    private suspend fun componentInventory(context: Context, vararg args: String): Map<String, SharedToolInventory> = withContext(Dispatchers.IO) {
        val payload = JSONObject(componentCommand(context, *args))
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
        val components = componentInventory(context, "--inventory-shared")
        return SharedTool.entries.associateWith { tool ->
            checkNotNull(components[tool.id]) { "Missing component ${tool.id}" }
        }
    }

    internal suspend fun cliInventory(context: Context, agent: String): SharedToolInventory =
        checkNotNull(componentInventory(context, agent, "--inventory")[agent]) { "Missing CLI inventory: $agent" }

    /** One inventory read for the CLI management page, not one worker per CLI. */
    suspend fun cliInventories(context: Context): Map<String, SharedToolInventory> =
        componentInventory(context, "--inventory-cli")

    /** Explicit update check: no download, activation, or runtime startup. */
    suspend fun latestCliVersion(context: Context, agent: String,
        runtimeId: String = RuntimeEnvironments.current(context).id): String {
        require(agent in cliToolIds && supported(context))
        val env = withContext(Dispatchers.IO) { installedEnvironment(context, runtimeId) }
            ?: throw IOException("目标运行环境未就绪")
        val flag = if (env.abi == "arm64-v8a" && env.libc == RuntimeLibc.MUSL)
            "--latest-version=linux-arm64-musl" else "--latest-version"
        return readLatestVersion(context, agent, flag)
    }

    /** Publisher metadata for shared tools, including fixed SDK releases. No installation. */
    suspend fun latestComponentVersion(context: Context, tool: SharedTool): String {
        require(supported(context))
        return readLatestVersion(context, tool.id, "--latest-version")
    }

    private suspend fun readLatestVersion(context: Context, tool: String, flag: String): String {
        val output = componentCommand(context, tool, flag)
        return output.lineSequence().firstOrNull { it.startsWith("AGCLIO_TOOL_VERSION ") }
            ?.substringAfter(' ')?.trim()?.takeIf(segment::matches)
            ?: throw IOException("CLI publisher did not return a version")
    }

    /** Compare release numbers, ignoring build metadata. Null means not comparable. */
    fun compareCliVersions(latest: String, installed: String): Int? {
        val pattern = Regex("""^v?(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")
        fun normalized(raw: String): String {
            val trimmed = raw.trim()
            val tag = listOf("rust-v", "bun-v", "jdk-", "jq-", "go")
                .firstOrNull { trimmed.startsWith(it) }
                ?.let { trimmed.removePrefix(it) }
                ?: trimmed
            return parseCliVersionOutput(tag) ?: tag
        }
        val a = pattern.matchEntire(normalized(latest)) ?: return null
        val b = pattern.matchEntire(normalized(installed)) ?: return null
        for (i in 1..3) {
            val x = a.groupValues[i].ifEmpty { "0" }.toLongOrNull() ?: return null
            val y = b.groupValues[i].ifEmpty { "0" }.toLongOrNull() ?: return null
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
        exclusiveGroup: String? = null, operation: suspend () -> SharedToolState
    ) {
        var outcome = SharedToolState()
        ComponentTasks.start(
            id = tool.id,
            exclusiveGroup = exclusiveGroup,
            onStart = { update(tool, SharedToolState(running = true)) },
            onComplete = { failure ->
                update(tool, when (failure) {
                    null -> outcome
                    is CancellationException -> SharedToolState()
                    else -> failureState.copy(message = failure.message ?: failure.javaClass.simpleName, failed = true)
                })
            }
        ) { outcome = operation() }
    }

    fun select(context: Context, tool: SharedTool, version: String?) {
        val app = context.applicationContext
        startJob(tool) {
            componentCommand(app, tool.id, version?.let { "--select=$it" } ?: "--deactivate")
            val imported = if (version != null) runCatching { autoImportToCurrentEnvironment(app, tool) }.getOrNull() else null
            SharedToolState(message = imported.orEmpty())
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
        if (tool == SharedTool.GIT && NativeToolPackages.supports(RuntimeEnvironments.current(app), tool)) {
            installNative(app, tool)
            return
        }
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
                val dl = ComponentTasks.downloadProgress(line)
                progress = when {
                    dl != null -> progress.copy(
                        downloadedBytes = dl.downloadedBytes,
                        totalBytes = dl.totalBytes ?: progress.totalBytes,
                        extracting = false
                    )
                    line.contains("extracting", ignoreCase = true) ->
                        progress.copy(extracting = true, message = line.take(512))
                    else -> progress.copy(message = line.take(512))
                }
                update(tool, progress)
            }
            // The worker returns success only after validating and activating the requested release.
            val ok = result.exitCode == 0
            val message = result.output.lineSequence().filterNot { it.startsWith("AGCLIO_DOWNLOAD_BYTES ") }
                .joinToString("\n").takeLast(512)
            if (ok) {
                update(tool, SharedToolState(running = true, extracting = true, message = "正在导入到当前 Linux 环境…"))
                val importNote = runCatching { autoImportToCurrentEnvironment(app, tool) }
                    .getOrElse { err -> "已下载到仓库，自动导入当前环境失败：${err.message ?: err.javaClass.simpleName}" }
                val finalMessage = listOfNotNull(importNote?.takeIf { it.isNotBlank() }, message.takeIf { it.isNotBlank() })
                    .firstOrNull().orEmpty()
                SharedToolState(message = finalMessage)
            } else {
                failureState.copy(
                    failed = true,
                    message = message.ifBlank { "Component installation failed (exit ${result.exitCode})" }
                )
            }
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
            if (runtime is RuntimeEnvironment.IndependentLinux) {
                runCatching { removeLocalPortableTool(app, runtime.distro, tool) }
            }
            if (tool == SharedTool.GIT) {
                runCatching { removeStoreTool(app, tool) }
            }
            SharedToolState(message = result)
        }
    }

    /** GitHub settings prefer the shared Rust component store so `gh` downloads once and imports cleanly across environments. */
    suspend fun installNativeGitHubCli(
        context: Context,
        runtime: RuntimeEnvironment,
        onTransfer: (downloaded: Long?, total: Long?, processing: Boolean) -> Unit,
        onLine: (String) -> Unit,
    ): String {
        val app = context.applicationContext
        val env = if (supported(app)) withContext(Dispatchers.IO) { installedEnvironment(app, runtime.id) } else null
        if (env != null) {
            val id = "cli:${runtime.id}:gh"
            val completed = CompletableDeferred<String>()
            var result = ""
            val started = ComponentTasks.start(
                id = id,
                exclusiveGroup = "native-packages:${runtime.id}",
                onStart = {},
                onComplete = { failure ->
                    if (failure == null) completed.complete(result)
                    else completed.completeExceptionally(failure)
                }
            ) {
                RuntimeEnvironments.withUse(runtime) {
                    val outcome = deployCli(
                        context = app,
                        toolId = "gh",
                        env = env,
                        requestedVersion = null,
                        action = "install",
                        targetRuntime = runtime,
                        preserveExisting = false,
                        verifyExecution = true,
                        onOutput = { line ->
                            val progress = ComponentTasks.downloadProgress(line)
                            if (progress != null) {
                                onTransfer(progress.downloadedBytes, progress.totalBytes, false)
                            } else if (line.isNotBlank()) {
                                if (line.contains("extracting", ignoreCase = true)) onTransfer(null, null, true)
                                onLine(line)
                            }
                        },
                        onImported = { onTransfer(null, null, true) },
                    )
                    check(outcome.success) { outcome.message }
                    result = outcome.message
                }
            }
            check(started) { "Another native package operation is running in this environment" }
            try {
                return completed.await()
            } finally {
                if (!completed.isCompleted) ComponentTasks.cancel(id)
            }
        }
        val id = "github-cli:${runtime.id}"
        val completed = CompletableDeferred<String>()
        var result = ""
        val started = ComponentTasks.start(
            id = id,
            exclusiveGroup = "native-packages:${runtime.id}",
            onStart = {},
            onComplete = { failure ->
                if (failure == null) completed.complete(result)
                else completed.completeExceptionally(failure)
            }
        ) {
            result = NativeToolPackages.installGitHubCli(app, runtime, onLine)
        }
        check(started) { "Another native package operation is running in this environment" }
        try {
            return completed.await()
        } finally {
            if (!completed.isCompleted) ComponentTasks.cancel(id)
        }
    }

    fun clearDownloadCache(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        if (!supported(app)) return
        startJob(tool) {
            componentCommand(app, tool.id, "--clear-cache")
            SharedToolState()
        }
    }

    private suspend fun removeStoreTool(app: Context, tool: SharedTool) {
        if (supported(app)) {
            runCatching { componentCommand(app, tool.id, "--deactivate") }
            runCatching { componentCommand(app, tool.id, "--clear-cache") }
        }
        withContext(Dispatchers.IO) {
            val base = root(app)
            val baseCanon = base.canonicalFile
            val toolDir = File(base, tool.id)
            if (toolDir.exists() && !Files.isSymbolicLink(toolDir.toPath())) {
                val canon = toolDir.canonicalFile
                if (canon.parentFile == baseCanon) {
                    canon.deleteRecursively()
                }
            }
        }
    }

    private suspend fun removeLocalPortableTool(app: Context, distro: LinuxTerminalRuntime, tool: SharedTool): Boolean {
        if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS) return false
        return withContext(Dispatchers.IO) {
            LinuxEnvironmentLease.use(app, distro).use {
                LinuxPreparationGate.withLock(app, distro) {
                    val guestRoot = LinuxEnvironmentManager.rootfs(app, distro).canonicalFile
                    val kernelToolsBase = File(guestRoot, "opt/agclio/kernel-tools")
                    val dir = File(kernelToolsBase, tool.id)
                    if (!dir.exists() || Files.isSymbolicLink(dir.toPath())) return@withLock false
                    val canon = dir.canonicalFile
                    if (canon.parentFile == kernelToolsBase.canonicalFile &&
                        canon.toPath().startsWith(guestRoot.toPath())
                    ) {
                        canon.deleteRecursively()
                        true
                    } else {
                        false
                    }
                }
            }
        }
    }

    private suspend fun removeGuestSdkComponent(app: Context, distro: LinuxTerminalRuntime, tool: SharedTool) {
        withContext(Dispatchers.IO) {
            LinuxEnvironmentLease.use(app, distro).use {
                LinuxPreparationGate.withLock(app, distro) {
                    SharedAndroidSdk.removeComponent(LinuxEnvironmentManager.rootfs(app, distro), tool)
                }
            }
        }
    }

    fun remove(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app)
        val exclusive = if (NativeToolPackages.supports(runtime, tool)) "native-packages:${runtime.id}" else null
        startJob(tool, exclusiveGroup = exclusive) {
            removeStoreTool(app, tool)
            val isSdkComponent = tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS
            for (distro in LinuxTerminalRuntime.entries) {
                if (!LinuxEnvironmentManager.installed(app, distro)) continue
                if (isSdkComponent) {
                    runCatching { removeGuestSdkComponent(app, distro, tool) }
                } else {
                    runCatching { removeLocalPortableTool(app, distro, tool) }
                }
            }
            if (NativeToolPackages.isInstalledInRuntime(app, runtime, tool)) {
                NativeToolPackages.uninstall(app, runtime, tool) { line ->
                    update(tool, SharedToolState(running = true, message = line.takeLast(512)))
                }
            }
            SharedToolState(message = "已卸载并删除 ${tool.title}")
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
                    (policy !in setOf(LinuxExecPolicy.KERNEL_EXEC, LinuxExecPolicy.BURROW) || mounts.isEmpty())
                policy in setOf(LinuxExecPolicy.KERNEL_EXEC, LinuxExecPolicy.BURROW) ->
                    mounts.isEmpty() && sdk?.mounts.orEmpty().isEmpty()
                else -> true
            }
        fun requireComponents(requirements: LinuxExecutorRequirements) {
            require(!requirements.sharedSdk || sdk != null) { "Required shared SDK is unavailable" }
            val missing = requirements.sharedTools.filter { it !in nativeTools && guestRoot(it).isBlank() }
            require(missing.isEmpty()) { "Required shared components unavailable: " + missing.joinToString { it.id } }
        }
        fun path(base: String): String = (privateTools.filterKeys { it !in nativeTools }.values.map { "$it/bin" } + mounts.map(Mount::pathEntry) + listOfNotNull(sdk?.let { "${it.guestRoot}/build-tools/36.0.0" }) + base).joinToString(":")
        fun encodedMounts(): String = (mounts + sdk?.mounts.orEmpty()).joinToString("\n") { "${it.source}:${it.guest}" }
        fun guestRoot(tool: SharedTool): String = if (tool in nativeTools) "" else privateTools[tool] ?: mounts.firstOrNull {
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
            SharedToolState(message = "${runtime.distro.title}: Android SDK 已导入")
        }
    }

    // Portable releases are copied only by an explicit install action. Each
    // guest owns its selected release; changing the repository does not change PATH.
    fun canImportPortableTool(context: Context, tool: SharedTool): Boolean {
        val runtime = RuntimeEnvironments.current(context)
        if (tool == SharedTool.GIT && NativeToolPackages.supports(runtime, tool)) return false
        return !tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS &&
            runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled &&
            runtime.distro.libc == RuntimeLibc.GLIBC && version(context, tool) != null
    }

    private suspend fun importPortableReleaseIntoGuest(
        app: Context,
        distro: LinuxTerminalRuntime,
        tool: SharedTool,
    ): String = withContext(Dispatchers.IO) {
        LinuxEnvironmentLease.use(app, distro).use {
            LinuxPreparationGate.withLock(app, distro) {
                val release = activeRelease(root(app), tool) ?: error("软件仓库没有可导入的发行包")
                check(compatibleTool(release, tool, distro.libc)) { "发行包与目标环境不兼容" }
                val guest = ManagedCliProjection.prepareRelease(app, distro,
                    Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}"), tool.id, tool.entryPath)
                val guestRoot = LinuxEnvironmentManager.rootfs(app, distro).canonicalFile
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
                release.name
            }
        }
    }

    private suspend fun autoImportToCurrentEnvironment(app: Context, tool: SharedTool): String? {
        val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return null
        if (!runtime.isInstalled || runtime.distro.libc != RuntimeLibc.GLIBC) return null
        if (!tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS && tool != SharedTool.GIT) {
            val version = importPortableReleaseIntoGuest(app, runtime.distro, tool)
            return "${runtime.distro.title}: 已自动导入 $version"
        }
        if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS) {
            val sdkStatus = SharedAndroidSdk.prepare(app, runtime.id)
            if (sdkStatus.missing.isEmpty()) {
                withContext(Dispatchers.IO) {
                    LinuxEnvironmentLease.use(app, runtime.distro).use {
                        LinuxPreparationGate.withLock(app, runtime.distro) {
                            SharedAndroidSdk.installFromStore(root(app), LinuxEnvironmentManager.rootfs(app, runtime.distro))
                        }
                    }
                }
                return "${runtime.distro.title}: Android SDK 已自动导入"
            }
        }
        return null
    }

    fun importPortableTool(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return
        if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS || runtime.distro.libc != RuntimeLibc.GLIBC) return
        startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
            val importedVersion = importPortableReleaseIntoGuest(app, runtime.distro, tool)
            SharedToolState(message = "${runtime.distro.title}: 已导入 $importedVersion")
        }
    }

    /** Offline-imports all already-downloaded store tools missing from the current glibc Linux environment. */
    fun importAllStoreToolsToCurrentEnvironment(context: Context) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return
        if (!runtime.isInstalled || runtime.distro.libc != RuntimeLibc.GLIBC) return
        val guestRoot = LinuxEnvironmentManager.rootfs(app, runtime.distro)
        val storeRoot = root(app)
        val pending = SharedTool.entries.filter { tool ->
            !tool.sdkData &&
                tool != SharedTool.ANDROID_BUILD_TOOLS &&
                tool != SharedTool.GIT &&
                activeRelease(storeRoot, tool) != null &&
                localPortableRelease(guestRoot, tool) == null &&
                NativeToolPackages.verifiedGuestTool(guestRoot, runtime.distro, tool) == null
        }
        if (pending.isEmpty()) return
        val anchor = pending.first()
        startJob(anchor, exclusiveGroup = "native-packages:${runtime.id}") {
            var count = 0
            for (tool in pending) {
                update(tool, SharedToolState(running = true, extracting = true, message = "正在离线导入到 ${runtime.distro.title}…"))
                try {
                    val imported = importPortableReleaseIntoGuest(app, runtime.distro, tool)
                    count++
                    if (tool != anchor) {
                        update(tool, SharedToolState(message = "${runtime.distro.title}: 已导入 $imported"))
                    }
                } catch (failure: Exception) {
                    if (tool != anchor) {
                        update(tool, SharedToolState(failed = true, message = failure.message ?: "导入失败"))
                    }
                }
            }
            SharedToolState(message = "${runtime.distro.title}: 已离线导入 $count 个工具")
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
                    SharedToolState(message = "${runtime.distro.title}: 已导出 $version")
                }
            }
        }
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

    /** Stable content identity for locally exported portable tool packages. */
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
                    else -> error("Unsupported package entry: $file")
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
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
        CliToolDescriptor("dsh", "DeepSeek Harness (dsh)", "deepseek-ai/deepseek-harness"),
        CliToolDescriptor("gh", "GitHub CLI (gh)", "cli/cli"),
    )

    internal val cliToolIds: Set<String> = cliTools.map { it.id }.toSet()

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
        val executablePath: String? = null,
        val activated: Boolean = false,
        val executionVerified: Boolean = false,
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
        if (toolId !in cliToolIds) return@runCatching null
        val base = File(home.canonicalFile, ".local/share/agclio/cli/$toolId")
        if (base.canonicalFile != base.absoluteFile || !resolved.toPath().startsWith(base.toPath())) return@runCatching null
        val relative = base.toPath().relativize(resolved.toPath())
        if (relative.nameCount < 3) return@runCatching null
        val version = relative.getName(0).toString()
        val generation = relative.getName(1).toString()
        if (!segment.matches(version) || !generation.matches(Regex("[a-f0-9-]{36}"))) return@runCatching null
        val release = File(base, "$version/$generation")
        val packageDir = File(release, "package")
        val payload = when {
            toolId == "codex" && File(packageDir, "bin/codex").isFile -> File(packageDir, "bin/codex")
            toolId == "dsh" && File(packageDir, "bin/dsh").isFile -> File(packageDir, "bin/dsh")
            else -> File(packageDir, toolId)
        }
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
        managedEntry(homeDir, toolId, resolved)?.version ?: legacyInstalledCliVersion(homeDir, toolId)
    }.getOrNull()

    private fun legacyInstalledCliVersion(home: File, toolId: String): String? = runCatching {
        // Compatibility for installations predating immutable generation directories.
        val marker = File(home, ".local/share/agclio/installed/$toolId.version")
        if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) && marker.length() in 1L..129L) {
            marker.readText().trim().takeIf { it.isNotEmpty() }
        } else null
    }.getOrNull()

    private val cliHomeBins = listOf(".local/bin", ".codex/packages/standalone/current/bin",
        ".opencode/bin", ".gemini/bin", ".bun/bin", ".npm-global/bin")

    internal fun cliHomePath(home: String): String = cliHomeBins.joinToString(":") { "$home/$it" }

    private fun envCliCandidates(toolId: String): List<String> = cliHomeBins.map { "$it/$toolId" }

    private data class LocatedCli(val file: File, val path: String, val version: String?, val managed: Boolean,
        val standalone: Boolean)

    /** Find the actual environment entry once; installation policy belongs to the native worker. */
    private fun locateEnvironmentCli(context: Context, env: EnvironmentTarget, toolId: String): LocatedCli? {
        val home = hostHomeDir(context, env) ?: return null
        val isGuest = env.distro != null
        val guestRoot = env.distro?.let { LinuxEnvironmentManager.rootfs(context, it) }
        for (rel in envCliCandidates(toolId)) {
            val resolved = SharedCliReuse.resolveInHome(home, rel, guest = isGuest)
                ?: guestRoot?.let { LinuxRootfsIdentity.resolve(it, "/root/$rel") }
                ?: continue
            if (!resolved.isFile || !resolved.canExecute()) continue
            val entry = managedEntry(home, toolId, resolved)
            val binary = entry?.payload ?: resolved
            val version = entry?.version ?: if (rel == ".local/bin/$toolId") legacyInstalledCliVersion(home, toolId) else null
            val managed = version != null && rel == ".local/bin/$toolId"
            val path = if (entry != null || (managed && toolId == "codex")) {
                if (isGuest) "/root/" + home.canonicalFile.toPath().relativize(binary.toPath()).toString()
                else binary.absolutePath
            } else if (isGuest) "/root/$rel" else File(home, rel).absolutePath
            val standalone = toolId == "codex" && binary.parentFile?.name == "bin" &&
                (entry != null || binary.path.contains("/.codex/packages/standalone/") ||
                    binary.path.contains("/.local/share/agclio/cli/codex/"))
            return LocatedCli(binary, path, version, managed, standalone)
        }
        val systemBins = buildList<Pair<File, String>> {
            if (isGuest) {
                val root = guestRoot!!
                listOf("/usr/local/bin/$toolId", "/usr/bin/$toolId").forEach { path ->
                    LinuxRootfsIdentity.resolve(root, path)?.let { add(it to path) }
                }
                localPortableRelease(root, SharedTool.NODE)?.let { release ->
                    val guestPath = "/opt/agclio/kernel-tools/node/${release.name}/bin/$toolId"
                    LinuxRootfsIdentity.resolve(root, guestPath)?.let { add(it to guestPath) }
                }
                if (env.libc == RuntimeLibc.GLIBC) {
                    activeRelease(root(context), SharedTool.NODE)?.let { release ->
                        val hostBin = File(release, "bin/$toolId").canonicalFile
                        add(hostBin to "/opt/agclio/tools/node/bin/$toolId")
                    }
                }
            } else {
                val candidate = File(LocalEnvironmentManager.getBinDir(context), toolId)
                add(candidate to candidate.absolutePath)
                if (env.supportsGlibcLoader) {
                    activeRelease(root(context), SharedTool.NODE)?.let { release ->
                        val hostBin = File(release, "bin/$toolId").canonicalFile
                        add(hostBin to hostBin.absolutePath)
                    }
                }
            }
        }
        for ((file, path) in systemBins) {
            if (file.isFile && file.canExecute()) return LocatedCli(file, path, null, false, false)
        }
        return null
    }

    fun inspectEnvironmentCli(context: Context, env: EnvironmentTarget, toolId: String): EnvToolStatus {
        val entry = locateEnvironmentCli(context, env, toolId)
            ?: return EnvToolStatus(env.id, toolId, false, null, null, false, false)
        val elf = runCatching { RuntimeElf.read(entry.file) }.getOrNull()
        val packageComplete = !entry.standalone || (elf != null && completeCodexPackage(checkNotNull(entry.file.parentFile?.parentFile), elf))
        val compatible = packageComplete && (elf == null ||
            (abiCompatible(elf.abi, env.abi) && libcCompatible(elf, env.libc, env.supportsGlibcLoader)))
        return EnvToolStatus(env.id, toolId, true, entry.path, entry.version, compatible, entry.managed)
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
        val pattern = Regex("""^\s*(?:(?:agy|antigravity|codex(?:-cli)?|opencode|claude(?: code)?|(?:@deepseek-ai/)?dsh|deepseek-harness|gh)\s+(?:version\s+)?)?v?(\d+\.\d+\.\d+(?:[-+][\w.+-]+)?)(?:\s+\((?:Claude Code|\d{4}-\d{2}-\d{2})\))?\s*$""", RegexOption.IGNORE_CASE)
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
            NativeToolPackages.verifiedGuestTool(root, distro, tool)?.let {
                return EnvToolStatus(env.id, tool.id, true, it.path, it.version, true, true)
            }
            localPortableRelease(root, tool)?.let { release ->
                return EnvToolStatus(env.id, tool.id, true,
                    "/opt/agclio/kernel-tools/${tool.id}/${release.name}/${tool.entryPath}",
                    release.name, true, true)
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

    private fun cliReleaseQuery(env: EnvironmentTarget, requestedVersion: String?): JSONObject =
        JSONObject().put("abi", env.abi).put("libc", env.libc.name.lowercase())
            .put("allowGlibcLoader", env.supportsGlibcLoader)
            .put("version", requestedVersion)

    /** Import or retain a verified Paseo npm tree through the component worker. */
    suspend fun restorePaseoPackage(context: Context, fingerprint: String, version: String, candidate: File): Boolean =
        paseoPackage(context, "restore", fingerprint, version, candidate)

    suspend fun retainPaseoPackage(context: Context, fingerprint: String, version: String, source: File) {
        check(paseoPackage(context, "retain", fingerprint, version, source))
    }

    private suspend fun paseoPackage(
        context: Context, action: String, fingerprint: String, version: String, path: File,
    ): Boolean {
        val request = JSONObject().put("action", action).put("fingerprint", fingerprint)
            .put("version", version).put("path", path.absolutePath)
        val result = ComponentTasks.execute(context, listOf("paseo", "--service-package-json=$request"), 3600)
        return when (result.exitCode) {
            0 -> true
            3 -> false
            else -> throw ComponentTasks.CommandFailed(result.exitCode,
                result.output.takeLast(2048).ifBlank { "Paseo package operation failed" })
        }
    }

    /** Rust owns release selection, download, import and launcher generation.
     * The caller holds the existing environment use lease. */
    internal suspend fun deployCli(
        context: Context, toolId: String, env: EnvironmentTarget, requestedVersion: String?,
        action: String, targetRuntime: RuntimeEnvironment, preserveExisting: Boolean = false,
        verifyExecution: Boolean = false, executionId: String? = null,
        onVersion: (String) -> Unit = {}, onOutput: (String) -> Unit = {},
        onImported: (ImportOutcome) -> Unit = {},
    ): ImportOutcome {
        val app = context.applicationContext
        val home = checkNotNull(hostHomeDir(app, env)).canonicalFile
        val termux = env.id == "app:termux"
        val target = if (termux) env.copy(supportsGlibcLoader = true) else env
        val platform = if (termux) {
            val lib = File(LocalEnvironmentManager.getPrefixDir(app), "glibc/lib")
            JSONObject()
                .put("shell", File(LocalEnvironmentManager.getBinDir(app), "bash").absolutePath)
                .put("loader", File(lib, LocalEnvironmentManager.GLIBC_LOADER).absolutePath)
                .put("libraryDir", lib.absolutePath)
                .put("audit", LocalEnvironmentManager.GLIBC_SIGSYS_SHIM?.let { File(lib, it).absolutePath })
        } else null
        val existing = if (preserveExisting) locateEnvironmentCli(app, env, toolId)?.let {
            JSONObject().put("path", it.file.canonicalPath).put("executable", it.path).put("version", it.version)
        } else null
        val launchHome = if (env.distro != null) "/root" else home.absolutePath
        require(targetRuntime.id == env.id)
        fun importedOutcome(imported: JSONObject): ImportOutcome {
            val version = imported.getString("version")
            val payload = imported.getString("payload")
            val message = if (imported.getBoolean("reused")) "已复用 ${env.title} 中完整且未修改的 $toolId $version"
                else "已导入 $toolId $version 到 ${env.title}"
            return ImportOutcome(toolId, env.id, env.title, true, version = version, message = message,
                executablePath = File(launchHome, payload).absolutePath, activated = imported.getBoolean("activated"))
        }
        val request = JSONObject().put("home", home.absolutePath)
            .put("query", cliReleaseQuery(target, requestedVersion))
            .put("action", action)
            .put("preparationLock", env.distro?.let { LinuxPreparationGate.lockFile(app, it).absolutePath })
            .put("termux", platform)
            .put("existing", existing)
        var deployment: JSONObject? = null
        val result = ComponentTasks.execute(app, listOf(toolId, "--deploy-cli-json=$request"), 3600L,
            outputTailChars = 2048, targetRuntime = targetRuntime, executionId = executionId,
            replyToLine = { line ->
                when {
                    line == "AGCLIO_CLI_PREPARE_TERMUX_GLIBC" -> {
                        check(termux) { "The component worker requested Termux support for another environment" }
                        LocalEnvironmentManager.ensureTermuxGlibcEnvironment(app).toString().toByteArray(Charsets.US_ASCII)
                    }
                    else -> null
                }
            },
            onOutput = { line ->
                when {
                    line.startsWith("AGCLIO_CLI_VERSION ") -> onVersion(line.substringAfter(' '))
                    line.startsWith("AGCLIO_CLI_DEPLOYMENT ") -> deployment = JSONObject(line.substringAfter(' '))
                    line == "AGCLIO_CLI_PREPARE_TERMUX_GLIBC" -> onOutput("Preparing Termux glibc")
                    else -> onOutput(line)
                }
            })
        if (result.exitCode != 0) throw ComponentTasks.CommandFailed(result.exitCode,
            result.output.takeLast(2048).ifBlank { "CLI 安装失败 (exit ${result.exitCode})" })
        val imported = checkNotNull(deployment) { "CLI 未返回安装结果" }
        if (imported.optBoolean("existing")) return ImportOutcome(toolId, env.id, env.title, true,
            version = imported.optString("version").takeIf { it.isNotBlank() && it != "null" },
            message = "${env.title} 已有兼容安装文件 $toolId，跳过重复导入",
            executablePath = imported.getString("executable"))
        if (imported.optBoolean("missing")) return ImportOutcome(toolId, env.id, env.title, false,
            missingInStore = true, message = "软件仓库缺少兼容 ${env.title} 的 $toolId 安装包，请先下载。")
        val outcome = importedOutcome(imported)
        if (!verifyExecution) return outcome
        onImported(outcome)
        val execution = targetRuntime.executeArgv(
            listOf(checkNotNull(outcome.executablePath), "--version"), timeoutSeconds = 30)
        if (execution.exitCode != 0) throw ComponentTasks.CommandFailed(execution.exitCode,
            execution.output.takeLast(2048).ifBlank { "CLI 执行失败 (exit ${execution.exitCode})" })
        return outcome.copy(executionVerified = true)
    }

    /** Offline import preserves an existing compatible user installation unless requested otherwise. */
    suspend fun importCliToEnvironment(
        context: Context, toolId: String, env: EnvironmentTarget,
        requestedVersion: String? = null, force: Boolean = false,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            val runtime = checkNotNull(RuntimeEnvironments.byId(app, env.id)?.takeIf { it.isInstalled }) {
                "目标环境不可用：${env.title}"
            }
            RuntimeEnvironments.withUse(runtime) {
                deployCli(app, toolId, env, requestedVersion, action = "import", targetRuntime = runtime,
                    preserveExisting = !force)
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
        val results = mutableListOf<ImportOutcome>()
        for (envId in envIds.distinct()) {
            for (toolId in toolIds.distinct()) {
                // A preceding import may have installed the Termux loader.
                val env = installedEnvironment(context, envId)
                results += if (env != null) importCliToEnvironment(context, toolId, env, versionOverrides[toolId])
                    else ImportOutcome(toolId, envId, envId, false, message = "目标环境不存在或不支持导入")
            }
        }
        results
    }

    internal fun dshStoreTarget(env: EnvironmentTarget): String = when (env.abi) {
        "x86_64" -> when (env.libc) {
            RuntimeLibc.MUSL -> "linux-x64-musl"
            RuntimeLibc.BIONIC -> "android-x64"
            RuntimeLibc.GLIBC -> "linux-x64"
        }
        else -> when (env.libc) {
            RuntimeLibc.MUSL -> "linux-arm64-musl"
            RuntimeLibc.BIONIC -> "android-arm64"
            RuntimeLibc.GLIBC -> "linux-arm64"
        }
    }

    /** Publish a verified self-contained DSH npm package directory into the shared component store. */
    internal suspend fun captureDshPackageToStore(
        context: Context,
        env: EnvironmentTarget,
        packageDir: File,
        version: String? = null,
        activate: Boolean = true,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val request = JSONObject()
            .put("source", packageDir.canonicalPath)
            .put("target", dshStoreTarget(env))
            .put("activate", activate)
        if (!version.isNullOrBlank()) {
            request.put("version", version)
        }
        val result = ComponentTasks.execute(app, listOf("dsh", "--capture-json=$request"),
            3600, trimOutput = true)
        check(result.exitCode == 0) { result.output.ifBlank { "DSH 公共仓库归档失败" } }
        JSONObject(result.output).getString("version")
    }

    /** Capture an already-installed compatible CLI from an existing environment into
     * the App Software Repository so other compatible environments can import it offline. */
    suspend fun importCliFromEnvironmentToStore(
        context: Context,
        toolId: String,
        env: EnvironmentTarget,
    ): ImportOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.byId(app, env.id)
            ?.takeIf { it.isInstalled }
            ?: return@withContext ImportOutcome(toolId, env.id, env.title, false, message = "来源环境不可用")
        try {
            RuntimeEnvironments.withUse(runtime) {
                val sourceFile = locateEnvironmentCli(app, env, toolId)?.file
                    ?: return@withUse ImportOutcome(toolId, env.id, env.title, false, message = "${env.title} 中未找到已安装的 $toolId")
                val request = JSONObject().put("source", sourceFile.canonicalPath)
                if (toolId == "dsh") {
                    request.put("target", dshStoreTarget(env))
                }
                val result = ComponentTasks.execute(app, listOf(toolId, "--capture-json=$request"),
                    3600, trimOutput = true)
                check(result.exitCode == 0) { result.output.ifBlank { "CLI 采集失败" } }
                val version = JSONObject(result.output).getString("version")
                ImportOutcome(toolId, env.id, env.title, true, version = version,
                    message = "已从 ${env.title} 采集 $toolId ($version) 到软件仓库")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ImportOutcome(toolId, env.id, env.title, false, message = failure.message ?: failure.javaClass.simpleName)
        }
    }
}
