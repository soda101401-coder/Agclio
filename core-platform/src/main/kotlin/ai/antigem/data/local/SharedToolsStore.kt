package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun SharedTools.target(root: File, componentId: String, targetName: String = TARGET): File? = runCatching {
    val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
    if (!Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) return@runCatching null
    val target = File(store, "$componentId/$targetName")
    target.takeIf { it.canonicalFile == it.absoluteFile && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
}.getOrNull()

private fun SharedTools.verifiedRelease(target: File, version: String, entryPath: String,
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

internal fun SharedTools.verifiedRelease(target: File, tool: SharedTool, version: String): File? =
    verifiedRelease(target, version, tool.entryPath, tool.sdkData)?.takeIf { release ->
        tool != SharedTool.CODEX_ACP || listOf("lib/index.mjs", "lib/codex-version").all { path ->
            val file = File(release, path)
            Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() > 0L &&
                file.canonicalFile == file.absoluteFile
        }
    }

private fun SharedTools.activeVersion(target: File): String? {
    val index = File(target, "active")
    if (!Files.isRegularFile(index.toPath(), NOFOLLOW_LINKS) || index.length() !in 1L..129L) return null
    return index.readText().trim().takeIf(segment::matches)
}

internal fun SharedTools.activeReleaseImpl(root: File, tool: SharedTool): File? = runCatching {
    val target = target(root, tool.id) ?: return@runCatching null
    val version = activeVersion(target) ?: return@runCatching null
    verifiedRelease(target, tool, version)
}.getOrNull()

/** A one-shot app-owned operation; never start or connect the public Bridge. */
private suspend fun SharedTools.componentCommand(context: Context, vararg args: String): String {
    val result = ComponentTasks.execute(context, args.toList(), 120, trimOutput = true)
    if (result.exitCode != 0) throw IOException(result.output.takeLast(2048).ifBlank {
        "Component operation failed (exit ${result.exitCode})"
    })
    return result.output
}

private suspend fun SharedTools.componentInventory(context: Context, vararg args: String): Map<String, SharedToolInventory> = withContext(Dispatchers.IO) {
    val payload = JSONObject(componentCommand(context, *args))
    check(payload.optBoolean("success")) { payload.optString("error", "Component inventory failed") }
    val items = payload.getJSONArray("components")
    val components = (0 until items.length()).associate { i ->
        val item = items.getJSONObject(i)
        item.getString("tool") to item
    }
    components.mapValues { (_, item) ->
        val targets = item.optJSONArray("targets")
        val releaseBytes = linkedMapOf<String, Long>()
        fun read(entries: JSONArray) {
            for (index in 0 until entries.length()) {
                val release = entries.getJSONObject(index)
                val version = release.getString("version")
                val bytes = release.getLong("bytes")
                releaseBytes[version] = (releaseBytes[version] ?: 0L) + bytes
            }
        }
        if (targets == null || targets.length() == 0) read(item.getJSONArray("releases"))
        else for (index in 0 until targets.length()) read(targets.getJSONObject(index).getJSONArray("releases"))
        val releases = releaseBytes.map { (version, bytes) -> SharedToolRelease(version, bytes) }
        SharedToolInventory(
            item.optString("active").takeUnless { item.isNull("active") || it.isBlank() },
            releases,
            item.getLong("cacheBytes")
        )
    }
}

internal suspend fun SharedTools.inventoryImpl(context: Context): Map<SharedTool, SharedToolInventory> {
    val components = componentInventory(context, "--inventory-shared")
    return SharedTool.entries.associateWith { tool ->
        checkNotNull(components[tool.id]) { "Missing component ${tool.id}" }
    }
}

internal suspend fun SharedTools.cliInventoryImpl(context: Context, agent: String): SharedToolInventory =
    checkNotNull(componentInventory(context, agent, "--inventory")[agent]) { "Missing CLI inventory: $agent" }

internal suspend fun SharedTools.cliInventoriesImpl(context: Context): Map<String, SharedToolInventory> =
    componentInventory(context, "--inventory-cli")

internal suspend fun SharedTools.latestCliVersionImpl(context: Context, agent: String, runtimeId: String): String {
    require(agent in cliToolIds && supported(context))
    val env = withContext(Dispatchers.IO) { installedEnvironment(context, runtimeId) }
        ?: throw IOException("目标运行环境未就绪")
    val flag = if (env.abi == "arm64-v8a" && env.libc == RuntimeLibc.MUSL)
        "--latest-version=linux-arm64-musl" else "--latest-version"
    return readLatestVersion(context, agent, flag)
}

internal suspend fun SharedTools.latestComponentVersionImpl(context: Context, tool: SharedTool): String {
    require(supported(context))
    return readLatestVersion(context, tool.id, "--latest-version")
}

private suspend fun SharedTools.readLatestVersion(context: Context, tool: String, flag: String): String {
    val output = componentCommand(context, tool, flag)
    return output.lineSequence().firstOrNull { it.startsWith("AGCLIO_TOOL_VERSION ") }
        ?.substringAfter(' ')?.trim()?.takeIf(segment::matches)
        ?: throw IOException("CLI publisher did not return a version")
}

internal fun SharedTools.compareCliVersionsImpl(latest: String, installed: String): Int? {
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

internal fun SharedTools.update(tool: SharedTool, state: SharedToolState) = synchronized(lock) {
    val previous = _states.value[tool]?.inventoryRevision ?: 0L
    val revision = if (state.running) previous else previous + 1
    _states.value = _states.value + (tool to state.copy(inventoryRevision = revision))
}

internal fun SharedTools.startJob(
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

internal fun SharedTools.selectImpl(context: Context, tool: SharedTool, version: String?) {
    val app = context.applicationContext
    startJob(tool) {
        componentCommand(app, tool.id, version?.let { "--select=$it" } ?: "--deactivate")
        if (version == null) return@startJob SharedToolState()
        try {
            SharedToolState(message = autoImportToCurrentEnvironment(app, tool).orEmpty())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            SharedToolState(failed = true, message = app.getString(
                ai.antigem.core.platform.R.string.shared_tool_selected_import_failed, version,
                failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
            ))
        }
    }
}

internal suspend fun SharedTools.onlineVersionsImpl(context: Context, tool: SharedTool): List<String> = withContext(Dispatchers.IO) {
    require(tool.onlineVersions && supported(context))
    val result = ComponentTasks.execute(context, listOf(tool.id, "--list-versions"), 120)
    if (result.exitCode != 0) throw IOException(result.output.takeLast(512))
    val choices = result.output.lineSequence().filter { it.startsWith("AGCLIO_TOOL_VERSION ") }
        .map { it.substringAfter(' ').trim() }.filter { segment.matches(it) }.distinct().take(20).toList()
    if (choices.isEmpty()) throw IOException("No compatible releases")
    choices
}

internal fun SharedTools.installImpl(context: Context, tool: SharedTool, acceptedSdkLicense: Boolean,
    requestedVersion: String?) {
    val app = context.applicationContext
    if (tool == SharedTool.GIT) {
        val runtime = RuntimeEnvironments.current(app)
        if (NativeToolPackages.supports(runtime, tool)) {
            installNative(app, tool, runtime = runtime)
            return
        }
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

internal fun SharedTools.installNativeImpl(context: Context, tool: SharedTool, cachedOnly: Boolean,
    runtime: RuntimeEnvironment) {
    val app = context.applicationContext
    if (!NativeToolPackages.supports(runtime, tool)) return
    startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
        val result = NativeToolPackages.install(app, runtime, tool, cachedOnly) { line ->
            update(tool, SharedToolState(running = true, message = line.takeLast(512)))
        }
        if (runtime is RuntimeEnvironment.IndependentLinux) {
            runCatching { removeLocalPortableTool(app, runtime.distro, tool) }
        }
        // The shared repository is not owned by this environment. Keep its downloads.
        SharedToolState(message = result)
    }
}

internal suspend fun SharedTools.installNativeGitHubCliImpl(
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
        result = NativeToolPackages.installGitHubCli(app, runtime) { line ->
            val progress = ComponentTasks.downloadProgress(line)
            if (progress != null) {
                onTransfer(progress.downloadedBytes, progress.totalBytes, false)
            } else if (line.isNotBlank()) {
                if (line.contains("extracting", ignoreCase = true) || line.contains("解压")) {
                    onTransfer(null, null, true)
                }
                onLine(line)
            }
        }
    }
    check(started) { "Another native package operation is running in this environment" }
    try {
        return completed.await()
    } finally {
        if (!completed.isCompleted) ComponentTasks.cancel(id)
    }
}

internal fun SharedTools.clearDownloadCacheImpl(context: Context, tool: SharedTool) {
    val app = context.applicationContext
    if (!supported(app)) return
    startJob(tool) {
        componentCommand(app, tool.id, "--clear-cache")
        SharedToolState()
    }
}

private suspend fun SharedTools.removeStoreTool(app: Context, tool: SharedTool): Boolean {
    if (supported(app)) {
        runCatching { componentCommand(app, tool.id, "--deactivate") }
        runCatching { componentCommand(app, tool.id, "--clear-cache") }
    }
    return withContext(Dispatchers.IO) {
        val base = root(app)
        val baseCanon = base.canonicalFile
        val toolDir = File(base, tool.id)
        if (toolDir.exists() && !Files.isSymbolicLink(toolDir.toPath())) {
            val canon = toolDir.canonicalFile
            if (canon.parentFile == baseCanon) {
                return@withContext canon.deleteRecursively()
            }
        }
        true
    }
}

private suspend fun SharedTools.removeLocalPortableTool(app: Context, distro: LinuxTerminalRuntime, tool: SharedTool) {
    if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS) return
    withContext(Dispatchers.IO) {
        LinuxEnvironmentLease.use(app, distro).use {
            LinuxPreparationGate.withLock(app, distro) {
                val guestRoot = LinuxEnvironmentManager.rootfs(app, distro).canonicalFile
                val kernelToolsBase = File(guestRoot, "opt/agclio/kernel-tools")
                val dir = File(kernelToolsBase, tool.id)
                if (!dir.exists() || Files.isSymbolicLink(dir.toPath())) return@withLock
                val canon = dir.canonicalFile
                if (canon.parentFile == kernelToolsBase.canonicalFile &&
                    canon.toPath().startsWith(guestRoot.toPath())
                ) {
                    check(canon.deleteRecursively()) { "未能完整删除 ${tool.title} 的环境文件" }
                }
            }
        }
    }
}

private suspend fun SharedTools.removeGuestSdkComponent(app: Context, distro: LinuxTerminalRuntime, tool: SharedTool) {
    withContext(Dispatchers.IO) {
        LinuxEnvironmentLease.use(app, distro).use {
            LinuxPreparationGate.withLock(app, distro) {
                SharedAndroidSdk.removeComponent(LinuxEnvironmentManager.rootfs(app, distro), tool)
            }
        }
    }
}

internal fun SharedTools.removeImpl(context: Context, tool: SharedTool) {
    val app = context.applicationContext
    val runtime = RuntimeEnvironments.current(app)
    val exclusive = if (NativeToolPackages.supports(runtime, tool)) "native-packages:${runtime.id}" else null
    startJob(tool, exclusiveGroup = exclusive) {
        var complete = removeStoreTool(app, tool)
        val isSdkComponent = tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS
        for (distro in LinuxTerminalRuntime.entries) {
            if (!LinuxEnvironmentManager.installed(app, distro)) continue
            try {
                if (isSdkComponent) removeGuestSdkComponent(app, distro, tool)
                else removeLocalPortableTool(app, distro, tool)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                complete = false
            }
        }
        if (NativeToolPackages.isInstalledInRuntime(app, runtime, tool)) {
            NativeToolPackages.uninstall(app, runtime, tool) { line ->
                update(tool, SharedToolState(running = true, message = line.takeLast(512)))
            }
        }
        if (complete) SharedToolState(message = "已卸载并删除 ${tool.title}")
        else SharedToolState(failed = true, message = app.getString(ai.antigem.core.platform.R.string.shared_tool_remove_incomplete, tool.title))
    }
}
