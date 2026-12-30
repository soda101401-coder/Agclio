package com.agclio.data.local

import com.agclio.data.local.SharedTools.Mount
import com.agclio.domain.util.toHexString
import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun SharedTools.compatibleTool(release: File, tool: SharedTool, libc: RuntimeLibc): Boolean = runCatching {
    val elf = RuntimeElf.read(File(release, tool.entryPath))
    elf == null || (elf.abi == "arm64-v8a" && (elf.interpreter == null || elf.libc == libc))
}.getOrDefault(false)

internal fun SharedTools.componentMappingFailureImpl(libc: RuntimeLibc, policy: LinuxExecPolicy,
    requirements: LinuxExecutorRequirements): String? {
    if (requirements.sharedTools.isEmpty() && !requirements.sharedSdk) return null
    if (libc != RuntimeLibc.GLIBC) return "Shared components require a glibc guest"
    val unmappable = requirements.sharedTools.filter { it.sdkData }
    return if (unmappable.isEmpty()) null
        else "Shared components cannot be mapped by this executor: " + unmappable.joinToString { it.id }
}

internal fun SharedTools.missingRequirementsImpl(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    requirements: LinuxExecutorRequirements): String? {
    if(requirements.sharedTools.isEmpty()&&!requirements.sharedSdk)return null
    if(requirements.sharedSdk)componentMappingFailure(distro.libc,policy, requirements.copy(sharedTools=emptySet()))?.let{return it}
    val binding=environmentView(context,distro).binding
    return runCatching{binding.requireComponents(requirements);null}.getOrElse{it.message?:"Required native environment components unavailable"}
}

internal fun SharedTools.canImportAndroidSdkImpl(context: Context, runtimeId: String): Boolean {
    val runtime = RuntimeEnvironments.byId(context, runtimeId)
    return runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled &&
        runtime.distro.libc == RuntimeLibc.GLIBC
}

internal fun SharedTools.importAndroidSdkImpl(context: Context, runtimeId: String) {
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

internal fun SharedTools.canImportPortableToolImpl(context: Context, tool: SharedTool): Boolean {
    val runtime = RuntimeEnvironments.current(context)
    if (tool == SharedTool.GIT && NativeToolPackages.supports(runtime, tool)) return false
    return !tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS &&
        runtime is RuntimeEnvironment.IndependentLinux && runtime.isInstalled &&
        runtime.distro.libc == RuntimeLibc.GLIBC && version(context, tool) != null
}

private suspend fun SharedTools.verifyPortableNodeRuntime(
    app: Context,
    runtime: RuntimeEnvironment.IndependentLinux,
    guestReleaseDir: String,
    tool: SharedTool,
) {
    val nodeBin = "$guestReleaseDir/${tool.entryPath}"
    val binDir = nodeBin.substringBeforeLast('/')
    val npmBin = "$binDir/npm"
    val probeEnv = mapOf("PATH" to "$binDir:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")

    NativeToolPackages.ensureNodeSharedLibrary(app, runtime) { line ->
        update(tool, SharedToolState(running = true, extracting = true, message = line))
    }

    var nodeProbe = runtime.executeArgvLive(listOf(nodeBin, "--version"), environment = probeEnv) {}
    if (nodeProbe.exitCode != 0 && NativeToolPackages.isMissingLibatomicError(nodeProbe.output)) {
        val repaired = NativeToolPackages.ensureNodeSharedLibrary(app, runtime, forceInstall = true) { line ->
            update(tool, SharedToolState(running = true, extracting = true, message = line))
        }
        if (repaired) {
            nodeProbe = runtime.executeArgvLive(listOf(nodeBin, "--version"), environment = probeEnv) {}
        }
    }
    check(nodeProbe.exitCode == 0 && nodeProbe.output.isNotBlank()) {
        "Node.js 运行验证失败 (${nodeProbe.exitCode}): ${nodeProbe.output.takeLast(512)}"
    }
    val npmProbe = runtime.executeArgvLive(listOf(npmBin, "--version"), environment = probeEnv) {}
    check(npmProbe.exitCode == 0 && npmProbe.output.isNotBlank()) {
        "npm 运行验证失败 (${npmProbe.exitCode}): ${npmProbe.output.takeLast(512)}"
    }
}

private suspend fun SharedTools.importPortableReleaseIntoGuest(
    app: Context,
    runtime: RuntimeEnvironment.IndependentLinux,
    tool: SharedTool,
    requestedVersion: String? = null,
): String = withContext(Dispatchers.IO) {
    val distro = runtime.distro
    LinuxEnvironmentLease.use(app, distro).use {
        val (importedVersion, guestReleaseDir) = LinuxPreparationGate.withLock(app, distro) {
            val release = (if (requestedVersion == null) activeRelease(root(app), tool)
                else verifiedRelease(File(root(app), "${tool.id}/$TARGET"), tool, requestedVersion))
                ?: error("软件仓库没有可导入的指定发行包")
            check(compatibleTool(release, tool, distro.libc)) { "发行包与目标环境不兼容" }
            val guest = ManagedCliProjection.prepareRelease(app, distro,
                Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}"), tool.id, tool.entryPath)
            val guestRoot = LinuxEnvironmentManager.rootfs(app, distro).canonicalFile
            val dir = File(guestRoot, guest.removePrefix("/")).parentFile!!
            check(dir.canonicalFile == dir.absoluteFile && dir.toPath().startsWith(guestRoot.toPath()))
            release.name to guest
        }
        if (tool == SharedTool.NODE && runtime.isInstalled && runtime.supportsStdio) {
            verifyPortableNodeRuntime(app, runtime, guestReleaseDir, tool)
        }
        activateEnvironmentTool(app,distro,tool,importedVersion)
        LinuxPreparationGate.withLock(app, distro) {
            val guestRoot = LinuxEnvironmentManager.rootfs(app, distro).canonicalFile
            ManagedCliProjection.pruneOtherReleases(File(guestRoot, "opt/agclio/kernel-tools/${tool.id}"), importedVersion)
        }
        importedVersion
    }
}

internal suspend fun SharedTools.autoImportToEnvironment(app: Context, tool: SharedTool,origin:RuntimeEnvironmentIdentity,requestedVersion:String?=null): String? {
    val runtime = RuntimeEnvironments.byId(app,origin.id) as? RuntimeEnvironment.IndependentLinux ?: return null
    check(runtime.identity==origin){"Target environment changed"}
    if (!runtime.isInstalled || runtime.distro.libc != RuntimeLibc.GLIBC) return null
    if (!tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS && tool != SharedTool.GIT) {
        val version = importPortableReleaseIntoGuest(app, runtime, tool, requestedVersion)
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

internal fun SharedTools.importPortableToolImpl(context: Context, tool: SharedTool) {
    val app = context.applicationContext
    val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return
    if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS || runtime.distro.libc != RuntimeLibc.GLIBC) return
    startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
        val importedVersion = importPortableReleaseIntoGuest(app, runtime, tool)
        SharedToolState(message = "${runtime.distro.title}: 已导入 $importedVersion")
    }
}

internal fun SharedTools.importAllStoreToolsToCurrentEnvironmentImpl(context: Context) {
    val app = context.applicationContext
    val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return
    if (!runtime.isInstalled || runtime.distro.libc != RuntimeLibc.GLIBC) return
    val storeRoot = root(app)
    val candidates = SharedTool.entries.filter { tool ->
        !tool.sdkData &&
            tool != SharedTool.ANDROID_BUILD_TOOLS &&
            tool != SharedTool.GIT &&
            activeRelease(storeRoot, tool) != null
    }
    if (candidates.isEmpty()) return
    val anchor = candidates.first()
    startJob(anchor, exclusiveGroup = "native-packages:${runtime.id}") {
        // Use the same native inventory as the settings page. Only missing or
        // incompatible effective tools need an offline link; a guest already
        // using a compatible package/user executable must not be silently
        // switched to the store release by a bulk action.
        val target = checkNotNull(installedEnvironment(app, runtime.id))
        val pending = missingPortableImports(candidates, readEnvironment(app, target).tools, runtime.id)
        var count = 0
        var failures = 0
        var firstFailure: String? = null
        for (tool in pending) {
            update(tool, SharedToolState(running = true, extracting = true, message = "正在离线导入到 ${runtime.distro.title}…"))
            try {
                val imported = importPortableReleaseIntoGuest(app, runtime, tool)
                count++
                if (tool != anchor) {
                    update(tool, SharedToolState(message = "${runtime.distro.title}: 已导入 $imported"))
                }
            } catch (cancelled: CancellationException) {
                if (tool != anchor) update(tool, SharedToolState())
                throw cancelled
            } catch (failure: Exception) {
                failures++
                val message = failure.message ?: "导入失败"
                if (firstFailure == null) firstFailure = message
                if (tool != anchor) {
                    update(tool, SharedToolState(failed = true, message = message))
                }
            }
        }
        val summary = "${runtime.distro.title}: 已离线导入 $count 个工具"
        SharedToolState(failed = failures != 0, message = if (failures == 0) summary
            else "$summary，$failures 个失败：$firstFailure")
    }
}

internal fun missingPortableImports(candidates: List<SharedTool>, statuses: List<SharedTools.EnvToolStatus>,
    runtimeId: String): List<SharedTool> {
    val ready = statuses.filter { it.environmentId == runtimeId && it.installed && it.compatible }
        .mapTo(mutableSetOf()) { it.toolId }
    return candidates.filter { it.id !in ready }
}

internal fun SharedTools.localPortableReleaseImpl(root: File, tool: SharedTool, storeRoot: File? = null): File? = runCatching {
    if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS) return@runCatching null
    val dir = File(root.canonicalFile, "opt/agclio/kernel-tools/${tool.id}")
    if (dir.canonicalFile != dir.absoluteFile) return@runCatching null
    val marker = File(dir, "selected")
    if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 1L..128L)
        return@runCatching null
    val version = marker.readText().trim().takeIf(segment::matches) ?: return@runCatching null
    val release = File(dir, version)
    val releasePath = release.toPath()
    if (Files.isSymbolicLink(releasePath)) {
        val link = Files.readSymbolicLink(releasePath).toString()
        val prefix = "$STORE_GUEST_ROOT/"
        if (storeRoot != null && link.startsWith(prefix)) {
            val rel = link.removePrefix(prefix)
            if (rel.isNotEmpty() && !rel.startsWith("/") && !rel.split('/').contains("..")) {
                val storeCanon = storeRoot.canonicalFile
                val backed = File(storeCanon, rel)
                if (backed.canonicalFile == backed.absoluteFile &&
                    backed.toPath().startsWith(storeCanon.toPath()) &&
                    File(backed, tool.entryPath).canExecute()
                ) {
                    return@runCatching backed
                }
            }
        }
        return@runCatching null
    }
    release.takeIf { it.canonicalFile == it.absoluteFile && File(it, tool.entryPath).canExecute() }
}.getOrNull()

private fun SharedTools.copyDirectoryClean(sourceDir: File, destDir: File) {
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
private fun SharedTools.packageDigest(bundle: File): String {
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
    return md.digest().toHexString()
}

internal fun SharedTools.capturePortableReleaseImpl(store: File, tool: SharedTool, source: File): String {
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
