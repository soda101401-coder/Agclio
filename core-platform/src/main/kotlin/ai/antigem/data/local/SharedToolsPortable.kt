package ai.antigem.data.local

import ai.antigem.data.local.SharedTools.Binding
import ai.antigem.data.local.SharedTools.Mount
import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun SharedTools.bindingImpl(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    nativeTools: Map<SharedTool, String>, guestRoot: File?): Binding {
    if (distro.libc != RuntimeLibc.GLIBC) return Binding(emptyList(), nativeTools = nativeTools)
    val localTools = guestRoot?.let { localPortableTools(it) }.orEmpty()
    val sdk = guestRoot?.let(SharedAndroidSdk::localLayout)
    return Binding(emptyList(), sdk = sdk, privateTools = localTools, nativeTools = nativeTools)
}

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

private suspend fun SharedTools.importPortableReleaseIntoGuest(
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

internal suspend fun SharedTools.autoImportToCurrentEnvironment(app: Context, tool: SharedTool): String? {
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

internal fun SharedTools.importPortableToolImpl(context: Context, tool: SharedTool) {
    val app = context.applicationContext
    val runtime = RuntimeEnvironments.current(app) as? RuntimeEnvironment.IndependentLinux ?: return
    if (tool.sdkData || tool == SharedTool.ANDROID_BUILD_TOOLS || runtime.distro.libc != RuntimeLibc.GLIBC) return
    startJob(tool, exclusiveGroup = "native-packages:${runtime.id}") {
        val importedVersion = importPortableReleaseIntoGuest(app, runtime.distro, tool)
        SharedToolState(message = "${runtime.distro.title}: 已导入 $importedVersion")
    }
}

internal fun SharedTools.importAllStoreToolsToCurrentEnvironmentImpl(context: Context) {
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

internal fun SharedTools.localPortableReleaseImpl(root: File, tool: SharedTool): File? = runCatching {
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

internal fun SharedTools.localPortableToolsImpl(root: File): Map<SharedTool, String> =
    SharedTool.entries.mapNotNull { tool ->
        val release = localPortableRelease(root, tool) ?: return@mapNotNull null
        tool to "/opt/agclio/kernel-tools/${tool.id}/${release.name}"
    }.toMap()

internal fun SharedTools.exportPortableToolImpl(context: Context, tool: SharedTool, runtimeId: String) {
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
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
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

internal fun SharedTools.bindingImpl(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
    requiredTools: Set<SharedTool>): Binding {
    val guestRoot = LinuxEnvironmentManager.rootfs(context, distro)
    val native = requiredTools.mapNotNull { tool ->
        NativeToolPackages.verifiedGuestTool(guestRoot, distro, tool)?.let { tool to it.path }
    }.toMap()
    return binding(root(context), distro, policy, native, guestRoot)
}
