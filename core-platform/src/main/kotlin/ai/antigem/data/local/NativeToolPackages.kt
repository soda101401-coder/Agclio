package ai.antigem.data.local

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject

/** Native packages belong to the target's package database, not the launch PATH. */
internal object NativeToolPackages {
    private val supportedTools = setOf(SharedTool.GIT, SharedTool.NODE, SharedTool.PYTHON)

    internal fun supports(runtime: RuntimeEnvironment, tool: SharedTool): Boolean =
        tool in supportedTools && supportsRuntime(runtime)

    internal fun supportsShell(runtime: RuntimeEnvironment): Boolean =
        TerminalShells.supported(runtime) && supportsRuntime(runtime)

    internal fun githubCliPackage(manager: String): String = if (manager == "apk") "github-cli" else "gh"

    internal fun isMissingLibatomicError(output: String): Boolean =
        output.contains("libatomic.so.1", ignoreCase = true) &&
            output.contains("cannot open shared object file", ignoreCase = true)

    internal fun hasLibatomicSharedLibrary(rootfs: File): Boolean = listOf(
        "usr/lib/aarch64-linux-gnu/libatomic.so.1",
        "lib/aarch64-linux-gnu/libatomic.so.1",
        "usr/lib/x86_64-linux-gnu/libatomic.so.1",
        "usr/lib64/libatomic.so.1",
        "usr/lib/libatomic.so.1",
        "lib/libatomic.so.1",
    ).any { rel -> Files.exists(File(rootfs, rel).toPath(), NOFOLLOW_LINKS) }

    /**
     * Official Node.js Linux ARM64 tarballs dynamically link `libatomic.so.1`, which minimal
     * rootfs images do not pre-install. Ensures the distro's `libatomic` package is present.
     */
    internal suspend fun ensureNodeSharedLibrary(
        context: Context,
        runtime: RuntimeEnvironment,
        forceInstall: Boolean = false,
        onLine: suspend (String) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        if (runtime !is RuntimeEnvironment.IndependentLinux || !runtime.isInstalled || !runtime.supportsStdio) {
            return@withContext false
        }
        val rootfs = LinuxEnvironmentManager.rootfs(context, runtime.distro)
        if (!forceInstall && hasLibatomicSharedLibrary(rootfs)) {
            return@withContext true
        }
        val manager = runtime.capabilities.packageManager ?: return@withContext false
        val pkgName = when (manager) {
            "apt" -> "libatomic1"
            "apk", "dnf" -> "libatomic"
            else -> return@withContext false
        }
        onLine("检测到缺少 libatomic.so.1，正在安装系统运行库 $pkgName…")
        installRawPackages(
            context = context,
            origin = runtime,
            packageNames = listOf(pkgName),
            cachedOnly = false,
            refreshFirst = false,
            upgradePackage = null,
            onLine = onLine,
        )
        true
    }

    // APT refuses even download-only installs while a previous dpkg transaction is pending.
    private fun interruptedDpkg(result: LocalCommandResult): Boolean =
        result.exitCode > 0 && result.output.contains("dpkg was interrupted", ignoreCase = true) &&
            result.output.contains("dpkg --configure -a")

    internal suspend fun runAptWithDpkgRecovery(argv: List<String>, dpkg: String,
        run: suspend (List<String>) -> LocalCommandResult, onLine: suspend (String) -> Unit): LocalCommandResult {
        val first = run(argv)
        if (!interruptedDpkg(first)) return first
        onLine("检测到未完成的 dpkg 安装，正在恢复软件包配置…")
        // Preserve existing configuration files and let dpkg acquire its own locks.
        val repair = run(listOf(dpkg, "--force-confold", "--configure", "-a"))
        check(repair.exitCode == 0) {
            if (repair.output.contains("status-old", ignoreCase = true) &&
                repair.output.contains("Permission denied", ignoreCase = true)
            ) {
                "dpkg 硬链接操作被系统拒绝（请重试，或在「独立 Linux 设置 → 执行器」中确认已启用 Crest / Burrow）：" + repair.output.takeLast(512)
            } else {
                "$dpkg 恢复失败 (" + repair.exitCode + "): " + repair.output.takeLast(2048)
            }
        }
        return run(argv).also {
            check(!interruptedDpkg(it)) {
                "$dpkg 恢复后仍存在未完成的安装：" + it.output.takeLast(2048)
            }
        }
    }

    internal suspend fun downloadAptArchives(refreshFirst: Boolean,
        refresh: suspend () -> Unit, download: suspend () -> LocalCommandResult): LocalCommandResult {
        if (refreshFirst) {
            refresh()
            return download()
        }
        val first = download()
        if (first.exitCode == 0) return first
        check(first.exitCode >= 0) { "下载未确认退出：" + first.output.takeLast(1024) }
        refresh()
        return download()
    }

    private fun supportsRuntime(runtime: RuntimeEnvironment): Boolean =
        runtime.isInstalled && when (runtime) {
            is RuntimeEnvironment.Termux -> runtime.supportsStdio &&
                runtime.capabilities.packageManager == "pkg" &&
                File(LocalEnvironmentManager.getBinDir(runtime.context), "apt-get").canExecute()
            is RuntimeEnvironment.IndependentLinux -> runtime.supportsStdio
            else -> false
        }

    internal fun packages(tool: SharedTool, manager: String, termux: Boolean): List<String> = when (tool) {
        SharedTool.GIT -> if (termux) listOf("git") else listOf("git", "ca-certificates")
        SharedTool.NODE -> listOf("nodejs", "npm")
        SharedTool.PYTHON -> when {
            termux -> listOf("python", "python-pip")
            manager == "apk" -> listOf("python3", "py3-pip")
            else -> listOf("python3", "python3-pip")
        }
        else -> error("Unsupported native tool")
    }

    /** Never uninstall shared system trust stores like ca-certificates when removing git. */
    internal fun uninstallPackages(tool: SharedTool, manager: String, termux: Boolean): List<String> = when (tool) {
        SharedTool.GIT -> listOf("git")
        else -> packages(tool, manager, termux)
    }

    internal fun binaryName(tool: SharedTool, termux: Boolean): String =
        if (tool == SharedTool.PYTHON) { if (termux) "python" else "python3" } else tool.executable

    /** Separate cache namespaces for native package families, distro releases and ABI.
     * Apt verifies archive hashes against the target's authenticated indexes. */
    private fun packageCacheStore(context: Context, runtime: RuntimeEnvironment, manager: String): File? {
        require(manager in setOf("apt", "apk", "dnf4", "dnf5"))
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: return null
        val key = when (runtime) {
            is RuntimeEnvironment.Termux -> "termux-" + context.packageName
            is RuntimeEnvironment.IndependentLinux -> runtime.distro.container
            else -> return null
        }
        return File(context.filesDir.canonicalFile, "components/native-packages/$key/$abi/$manager")
    }

    /** Copy only completed regular cache files; never follow links or import
     * package databases, repository configuration, keys or locks. */
    private fun copyCacheFiles(source: File, destination: File, maxDepth: Int,
        accept: (java.nio.file.Path) -> Boolean) {
        if (!Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) return
        check(source.canonicalFile == source.absoluteFile && destination.canonicalFile == destination.absoluteFile)
        val base = source.toPath()
        val output = destination.toPath()
        Files.createDirectories(output)
        Files.walk(base, maxDepth).use { entries ->
            entries.forEach { archive ->
                if (archive == base || !accept(base.relativize(archive)) ||
                    !Files.isRegularFile(archive, NOFOLLOW_LINKS) || Files.size(archive) <= 0L) return@forEach
                val target = output.resolve(base.relativize(archive)).toFile()
                check(target.canonicalFile == target.absoluteFile)
                Files.createDirectories(target.parentFile!!.toPath())
                val temp = Files.createTempFile(target.parentFile!!.toPath(), ".archive-", ".tmp")
                try {
                    Files.copy(archive, temp, REPLACE_EXISTING)
                    check(Files.size(temp) == Files.size(archive))
                    Files.move(temp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
        }
    }

    internal fun copyAptArchives(source: File, destination: File) =
        copyCacheFiles(source, destination, 1) { it.fileName.toString().endsWith(".deb") }

    internal fun copyApkArchives(source: File, destination: File) =
        copyCacheFiles(source, destination, 1) {
            val name = it.fileName.toString()
            name.endsWith(".apk") || (name.startsWith("APKINDEX.") &&
                (name.endsWith(".tar.gz") || name.endsWith(".adb")))
        }

    // Keep RPM repository-relative layout, but leave metadata/solver caches local.
    internal fun copyRpmArchives(source: File, destination: File) =
        copyCacheFiles(source, destination, 3) {
            it.nameCount == 3 && it.getName(1).toString() == "packages" &&
                it.fileName.toString().endsWith(".rpm")
        }

    private fun guestCache(runtime: RuntimeEnvironment, path: String): File? = when (runtime) {
        is RuntimeEnvironment.Termux -> File(path).absoluteFile
        is RuntimeEnvironment.IndependentLinux -> {
            val root = LinuxEnvironmentManager.rootfs(runtime.context, runtime.distro).canonicalFile
            val directory = File(root, path.removePrefix("/")).absoluteFile
            check(directory.canonicalFile == directory && directory.toPath().startsWith(root.toPath()))
            directory
        }
        else -> null
    }

    // Debian archive basenames only; no paths, options or shell expansions.
    internal fun isDebArchiveName(name: String): Boolean =
        name.length <= 255 && Regex("[A-Za-z0-9][A-Za-z0-9._+%~:-]*[.]deb").matches(name)

    internal data class VerifiedTool(val path: String, val version: String)

    private fun receipt(home: File, tool: SharedTool): File =
        File(home.canonicalFile, ".local/share/agclio/native-tools/${tool.id}")

    private fun nativeBinary(root: File, guestPath: String, libc: RuntimeLibc, abi: String): File? = runCatching {
        val base = root.canonicalFile
        val binary = File(base, guestPath.removePrefix("/")).canonicalFile
        if (!binary.toPath().startsWith(base.toPath()) ||
            !Files.isRegularFile(binary.toPath(), NOFOLLOW_LINKS) || !binary.canExecute()) return@runCatching null
        val elf = RuntimeElf.read(binary) ?: return@runCatching null
        binary.takeIf { elf.abi == abi && (elf.interpreter == null || elf.libc == libc) }
    }.getOrNull()

    internal fun verifiedGuestTool(root: File, distro: LinuxTerminalRuntime, tool: SharedTool): VerifiedTool? = runCatching {
        if (tool !in supportedTools) return@runCatching null
        val marker = receipt(File(root, "root"), tool)
        if (!marker.toPath().startsWith(root.canonicalFile.toPath()) ||
            marker.canonicalFile != marker.absoluteFile ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 1L..2048L) return@runCatching null
        val lines = marker.readLines()
        val path = "/usr/bin/" + binaryName(tool, false)
        if (lines.size != 4 || lines[0] != path || lines[1].isBlank()) return@runCatching null
        val binary = nativeBinary(root, path, distro.libc, "arm64-v8a") ?: return@runCatching null
        if (lines[2].toLongOrNull() != binary.length() || lines[3].toLongOrNull() != binary.lastModified()) return@runCatching null
        VerifiedTool(path, lines[1])
    }.getOrNull()

    internal fun verifiedGuestTools(root: File, distro: LinuxTerminalRuntime): Map<SharedTool, String> =
        supportedTools.mapNotNull { tool -> verifiedGuestTool(root, distro, tool)?.let { tool to it.path } }.toMap()

    private fun recordGuestTool(root: File, distro: LinuxTerminalRuntime, tool: SharedTool, version: String) {
        val base = root.canonicalFile
        val path = "/usr/bin/" + binaryName(tool, false)
        val binary = checkNotNull(nativeBinary(base, path, distro.libc, "arm64-v8a")) {
            "Native executable cannot be bound safely: $path"
        }
        val marker = receipt(File(base, "root"), tool)
        check(marker.toPath().startsWith(base.toPath()) && marker.canonicalFile == marker.absoluteFile)
        Files.createDirectories(marker.parentFile!!.toPath())
        val tmp = Files.createTempFile(marker.parentFile!!.toPath(), ".native-", ".tmp")
        try {
            Files.write(tmp, "$path\n${version.take(512)}\n${binary.length()}\n${binary.lastModified()}\n".toByteArray())
            Files.move(tmp, marker.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    internal fun isInstalledInRuntime(context: Context, runtime: RuntimeEnvironment, tool: SharedTool): Boolean {
        if (!supports(runtime, tool)) return false
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> {
                val root = LinuxEnvironmentManager.rootfs(context, runtime.distro)
                verifiedGuestTool(root, runtime.distro, tool) != null ||
                    nativeBinary(root, "/usr/bin/" + binaryName(tool, false), runtime.distro.libc, "arm64-v8a") != null
            }
            is RuntimeEnvironment.Termux -> {
                File(LocalEnvironmentManager.getBinDir(context), binaryName(tool, true)).canExecute()
            }
            else -> false
        }
    }

    internal suspend fun install(context: Context, origin: RuntimeEnvironment, tool: SharedTool,
        cachedOnly: Boolean, onLine: (String) -> Unit): String {
        check(supports(origin, tool)) { "目标环境不支持原生软件包安装：" + origin.id }
        return installPackage(context, origin, tool, null, cachedOnly, onLine)
    }

    internal suspend fun uninstall(context: Context, origin: RuntimeEnvironment, tool: SharedTool,
        onLine: (String) -> Unit): String = withContext(Dispatchers.IO) {
        check(supports(origin, tool)) { "目标环境不支持原生软件包卸载：" + origin.id }
        val termux = origin is RuntimeEnvironment.Termux
        val prefix = if (termux) LocalEnvironmentManager.getPrefixDir(context).canonicalPath else ""
        val manager = if (termux) "apt" else origin.capabilities.packageManager ?: error("目标环境没有原生包管理器")
        val nativePath = if (termux) "$prefix/bin:/system/bin" else "/usr/sbin:/usr/bin:/sbin:/bin"
        val nativeEnv = mapOf("PATH" to nativePath, "DEBIAN_FRONTEND" to "noninteractive") +
            if (manager == "apt") mapOf("LC_ALL" to "C") else emptyMap()
        val packageNames = uninstallPackages(tool, manager, termux)
        val bin = if (termux) "$prefix/bin" else "/usr/bin"

        suspend fun run(argv: List<String>): LocalCommandResult {
            currentCoroutineContext().ensureActive()
            val env = if (termux) "$prefix/bin/env" else "/usr/bin/env"
            val clean = listOf(env, "-u", "GIT_EXEC_PATH", "-u", "GIT_TEMPLATE_DIR", "-u", "GIT_SSL_CAINFO")
            return origin.executeArgvLive(clean + argv, environment = nativeEnv) { onLine(it) }
        }

        suspend fun transaction(): String {
            check(RuntimeEnvironments.byId(context, origin.id)?.isInstalled == true) { "目标环境已移除" }
            val result = when (manager) {
                "apt" -> {
                    val argv = listOf("$bin/apt-get", "-y", "remove") + packageNames
                    runAptWithDpkgRecovery(argv, "$bin/dpkg", { run(it) }, { onLine(it) })
                }
                "apk" -> run(listOf("/sbin/apk", "del") + packageNames)
                "dnf" -> run(listOf("/usr/bin/dnf", "-y", "remove") + packageNames)
                else -> error("不支持的原生包管理器：$manager")
            }
            check(result.exitCode == 0) {
                "原生卸载失败 (${result.exitCode}): " + result.output.takeLast(1024)
            }
            if (origin is RuntimeEnvironment.IndependentLinux) {
                runCatching {
                    val root = LinuxEnvironmentManager.rootfs(context, origin.distro).canonicalFile
                    val marker = receipt(File(root, "root"), tool)
                    if (marker.toPath().startsWith(root.toPath())) Files.deleteIfExists(marker.toPath())
                }
            }
            return "${origin.id} 已卸载原生 ${tool.title}"
        }
        RuntimeEnvironments.withUse(origin) { transaction() }
    }

    internal suspend fun installShell(context: Context, origin: RuntimeEnvironment, shell: TerminalShells.Choice,
        onLine: (String) -> Unit): String {
        check(supportsShell(origin) && shell in setOf(TerminalShells.Choice.BASH,
            TerminalShells.Choice.ZSH, TerminalShells.Choice.FISH)) { "目标环境不支持 Shell 安装" }
        return installPackage(context, origin, null, shell, false, onLine)
    }

    internal suspend fun installGitHubCli(context: Context, origin: RuntimeEnvironment,
        onLine: (String) -> Unit): String {
        check(supportsRuntime(origin)) { "目标环境不支持 GitHub CLI 安装：" + origin.id }
        if (origin is RuntimeEnvironment.IndependentLinux) {
            return installIndependentLinuxGitHubCli(context, origin, onLine)
        }
        return installPackage(context, origin, null, null, false, onLine, githubCli = true)
    }

    private fun archiveSha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /**
     * Independent Linux guests run unprivileged under Android SELinux where dpkg hardlinks
     * (e.g. /var/lib/dpkg/status-old) fail with EACCES. Install the official static arm64
     * GitHub CLI release binary directly with SHA-256 verification instead.
     */
    private suspend fun installIndependentLinuxGitHubCli(
        context: Context,
        runtime: RuntimeEnvironment.IndependentLinux,
        onLine: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        RuntimeEnvironments.withUse(runtime) {
            check(RuntimeEnvironments.byId(context, runtime.id)?.isInstalled == true) { "目标环境已移除" }
            val root = LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile
            val localBin = File(root, "usr/local/bin")
            Files.createDirectories(localBin.toPath())
            check(localBin.canonicalFile == localBin.absoluteFile && localBin.toPath().startsWith(root.toPath())) {
                "无效的 Linux /usr/local/bin 目录"
            }

            onLine("正在查询 GitHub CLI 最新正式版本…")
            val releaseJson = fetchUtf8("https://api.github.com/repos/cli/cli/releases/latest")
            val tag = JSONObject(releaseJson).optString("tag_name").trim()
            check(tag.matches(Regex("v\\d+\\.\\d+\\.\\d+"))) { "无法解析 GitHub CLI 版本号：$tag" }
            val version = tag.removePrefix("v")
            val assetName = "gh_${version}_linux_arm64.tar.gz"

            onLine("正在获取官方校验清单 ($tag)…")
            val checksums = fetchUtf8("https://github.com/cli/cli/releases/download/$tag/gh_${version}_checksums.txt")
            val expectedSha = checksums.lineSequence()
                .map { it.trim().split(Regex("\\s+")) }
                .firstOrNull { it.size >= 2 && it[1] == assetName }
                ?.get(0)
                ?.lowercase()
                ?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                ?: error("未在官方校验清单中找到 $assetName")

            val tempArchive = Files.createTempFile(context.cacheDir.toPath(), "gh-release-", ".tar.gz").toFile()
            val tempBinary = Files.createTempFile(localBin.toPath(), ".gh-", ".tmp").toFile()
            try {
                onLine("正在下载 $assetName…")
                var lastReportMs = 0L
                downloadFile("https://github.com/cli/cli/releases/download/$tag/$assetName", tempArchive) { downloaded, total ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastReportMs >= 120L || (total > 0L && downloaded >= total)) {
                        lastReportMs = now
                        onLine(
                            if (total > 0L) "AGCLIO_DOWNLOAD_BYTES $downloaded $total"
                            else "AGCLIO_DOWNLOAD_BYTES $downloaded"
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                val actualSha = archiveSha256(tempArchive)
                check(actualSha == expectedSha) { "GitHub CLI 压缩包 SHA-256 校验失败" }

                onLine("校验通过，正在解压安装到 /usr/local/bin/gh…")
                var extracted = false
                TarArchiveInputStream(GZIPInputStream(tempArchive.inputStream().buffered())).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        val normalized = entry.name.removePrefix("./")
                        if (!entry.isDirectory && normalized == "gh_${version}_linux_arm64/bin/gh") {
                            check(entry.size in 1L..(128L * 1024L * 1024L)) { "GitHub CLI 二进制大小异常" }
                            tempBinary.outputStream().buffered().use { out -> tar.copyTo(out) }
                            extracted = true
                            break
                        }
                    }
                }
                check(extracted && tempBinary.length() > 0L) { "压缩包中未找到 gh 可执行文件" }
                Os.chmod(tempBinary.absolutePath, 493) // 0755
                val target = File(localBin, "gh")
                check(!Files.isSymbolicLink(target.toPath())) { "/usr/local/bin/gh 是符号链接，已中止写入" }
                Files.move(tempBinary.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tempArchive.toPath())
                Files.deleteIfExists(tempBinary.toPath())
            }

            onLine("正在验证 /usr/local/bin/gh…")
            val probe = runtime.executeArgvLive(listOf("/usr/local/bin/gh", "--version")) { onLine(it) }
            check(probe.exitCode == 0 && probe.output.isNotBlank()) {
                "/usr/local/bin/gh 验证失败 (${probe.exitCode}): ${probe.output.takeLast(1024)}"
            }
            val detected = probe.output.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
            "${runtime.id} 安装并验证成功：$detected"
        }
    }

    private fun fetchUtf8(url: String): String =
        GitHubNetworkHelper.fetchTextWithFailover(
            directUrl = url,
            userAgent = "Agclio-Android",
            acceptHeader = "application/vnd.github+json"
        ).getOrElse { err ->
            error("请求 $url 失败：${err.message ?: err.javaClass.simpleName}")
        }

    private fun downloadFile(
        url: String,
        destination: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ) {
        GitHubNetworkHelper.downloadFileWithFailover(
            directUrl = url,
            destination = destination,
            userAgent = "Agclio-Android",
            onProgress = onProgress
        )
    }

    private suspend fun installRawPackages(
        context: Context,
        origin: RuntimeEnvironment,
        packageNames: List<String>,
        cachedOnly: Boolean,
        refreshFirst: Boolean,
        upgradePackage: String?,
        onLine: suspend (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val runtime = origin
        val termux = runtime is RuntimeEnvironment.Termux
        val prefix = if (termux) LocalEnvironmentManager.getPrefixDir(context).canonicalPath else ""
        val manager = if (termux) "apt" else runtime.capabilities.packageManager ?: error("目标环境没有原生包管理器")
        val nativePath = if (termux) "$prefix/bin:/system/bin" else "/usr/sbin:/usr/bin:/sbin:/bin"
        val nativeEnv = mapOf("PATH" to nativePath, "DEBIAN_FRONTEND" to "noninteractive") +
            if (manager == "apt") mapOf("LC_ALL" to "C") else emptyMap()
        val bin = if (termux) "$prefix/bin" else "/usr/bin"

        suspend fun run(argv: List<String>, asRoot: Boolean = true): LocalCommandResult {
            currentCoroutineContext().ensureActive()
            val env = if (termux) "$prefix/bin/env" else "/usr/bin/env"
            val clean = listOf(env, "-u", "GIT_EXEC_PATH", "-u", "GIT_TEMPLATE_DIR", "-u", "GIT_SSL_CAINFO")
            return runtime.executeArgvLive(clean + argv, environment = nativeEnv) { onLine(it) }
        }

        fun checkedResult(argv: List<String>, result: LocalCommandResult): LocalCommandResult =
            result.also {
                check(it.exitCode == 0) { argv.first() + " 执行失败 (" + it.exitCode + "): " + it.output.takeLast(2048) }
            }

        suspend fun checked(argv: List<String>, asRoot: Boolean = true): LocalCommandResult =
            checkedResult(argv, run(argv, asRoot))

        RuntimeEnvironments.withUse(runtime) {
            check(RuntimeEnvironments.byId(context, origin.id)?.isInstalled == true) { "目标环境已移除" }
            when (manager) {
                "apt" -> {
                    val cache = if (termux) "$prefix/var/cache/agclio-native/apt" else "/var/cache/agclio-native/apt"
                    val apt = "$bin/apt-get"
                    checked(listOf("$bin/mkdir", "-p", "$cache/partial"))
                    val hostCache = guestCache(runtime, cache)
                    val store = packageCacheStore(context, runtime, "apt")
                    if (hostCache != null && store != null) copyAptArchives(store, hostCache)
                    val options = listOf(apt, "-o", "Dir::Cache::archives=$cache",
                        "-o", "APT::Keep-Downloaded-Packages=true",
                        "-o", "Binary::apt::APT::Keep-Downloaded-Packages=true")
                    suspend fun aptInstall(argv: List<String>) =
                        runAptWithDpkgRecovery(argv, "$bin/dpkg", { run(it) }, onLine)
                    if (!cachedOnly) {
                        val download = options + listOf("-y", "--no-remove", "--download-only", "install") + packageNames
                        val result = downloadAptArchives(refreshFirst = refreshFirst, refresh = {
                            val strict = if (refreshFirst) listOf("-o", "APT::Update::Error-Mode=any") else emptyList()
                            checked(options + strict + "update")
                        }) { aptInstall(download) }
                        checkedResult(download, result)
                        if (hostCache != null && store != null) copyAptArchives(hostCache, store)
                    }
                    val install = options + listOf("-y", "--no-remove", "--no-download", "install") + packageNames
                    checkedResult(install, aptInstall(install))
                }
                "apk" -> {
                    val cache = "/var/cache/agclio-native/apk"
                    checked(listOf("/bin/mkdir", "-p", cache))
                    val hostCache = guestCache(runtime, cache)
                    val store = packageCacheStore(context, runtime, "apk")
                    if (hostCache != null && store != null) copyApkArchives(store, hostCache)
                    val args = listOf("/sbin/apk", "--cache-dir", cache, "--cache-packages")
                    if (!cachedOnly) checked(args + "update")
                    val offline = if (cachedOnly) listOf("--no-network") else emptyList()
                    val upgrade = if (refreshFirst) listOf("--upgrade") else emptyList()
                    checked(args + offline + "add" + upgrade + packageNames)
                    if (hostCache != null && store != null) copyApkArchives(hostCache, store)
                }
                "dnf" -> {
                    // Detect the actual installed DNF generation rather than assuming
                    // a particular image's package manager survived a system upgrade.
                    val dnfVersion = checked(listOf("/usr/bin/dnf", "--version")).output
                    val dnf5 = dnfVersion.lineSequence().any { line ->
                        val value = line.trim()
                        value.startsWith("dnf5 version", ignoreCase = true) ||
                            value.startsWith("dnf5 ", ignoreCase = true)
                    }
                    val family = if (dnf5) "dnf5" else "dnf4"
                    val cache = "/var/cache/agclio-native/$family"
                    checked(listOf("/usr/bin/mkdir", "-p", cache))
                    val hostCache = guestCache(runtime, cache)
                    val store = packageCacheStore(context, runtime, family)
                    if (hostCache != null && store != null) copyRpmArchives(store, hostCache)
                    val cacheOption = if (dnf5) "system_cachedir" else "cachedir"
                    val args = listOf("/usr/bin/dnf", "-y", "--setopt=keepcache=True",
                        "--setopt=$cacheOption=$cache")
                    val options = when {
                        cachedOnly -> listOf("--cacheonly")
                        refreshFirst -> listOf("--refresh")
                        else -> emptyList()
                    }
                    val updateInstalled = if (upgradePackage != null) {
                        val query = run(listOf("$bin/rpm", "-q", "--quiet", upgradePackage), asRoot = false)
                        check(query.exitCode in 0..1) { "无法检查已安装的 $upgradePackage 软件包：" + query.output.takeLast(512) }
                        query.exitCode == 0
                    } else false
                    if (updateInstalled) checked(args + options + listOf("upgrade", checkNotNull(upgradePackage)))
                    else checked(args + options + "install" + packageNames)
                    if (hostCache != null && store != null) copyRpmArchives(hostCache, store)
                }
                else -> error("不支持的原生包管理器：$manager")
            }
        }
    }

    private suspend fun installPackage(context: Context, origin: RuntimeEnvironment, tool: SharedTool?,
        shell: TerminalShells.Choice?, cachedOnly: Boolean, onLine: (String) -> Unit,
        githubCli: Boolean = false): String = withContext(Dispatchers.IO) {
        val runtime = origin
        val termux = runtime is RuntimeEnvironment.Termux
        val prefix = if (termux) LocalEnvironmentManager.getPrefixDir(context).canonicalPath else ""
        val manager = if (termux) "apt" else runtime.capabilities.packageManager ?: error("目标环境没有原生包管理器")
        val nativePath = if (termux) "$prefix/bin:/system/bin" else "/usr/sbin:/usr/bin:/sbin:/bin"
        val nativeEnv = mapOf("PATH" to nativePath, "DEBIAN_FRONTEND" to "noninteractive") +
            if (manager == "apt") mapOf("LC_ALL" to "C") else emptyMap()
        val refreshGit = tool == SharedTool.GIT && !cachedOnly
        val packageNames = when {
            githubCli -> listOf(githubCliPackage(manager))
            refreshGit && isInstalledInRuntime(context, runtime, SharedTool.GIT) -> listOf("git")
            tool != null -> packages(tool, manager, termux)
            else -> listOf(checkNotNull(shell).command)
        }
        val bin = if (termux) "$prefix/bin" else "/usr/bin"
        if (githubCli) onLine("$manager: ${packageNames.joinToString()}")

        suspend fun run(argv: List<String>, asRoot: Boolean = true): LocalCommandResult {
            currentCoroutineContext().ensureActive()
            // Native helpers must not inherit the portable Git release's configuration.
            val env = if (termux) "$prefix/bin/env" else "/usr/bin/env"
            val clean = listOf(env, "-u", "GIT_EXEC_PATH", "-u", "GIT_TEMPLATE_DIR", "-u", "GIT_SSL_CAINFO")
            return runtime.executeArgvLive(clean + argv, environment = nativeEnv) { onLine(it) }
        }

        fun checkedResult(argv: List<String>, result: LocalCommandResult): LocalCommandResult =
            result.also {
                check(it.exitCode == 0) { argv.first() + " 执行失败 (" + it.exitCode + "): " + it.output.takeLast(2048) }
            }

        suspend fun checked(argv: List<String>, asRoot: Boolean = true): LocalCommandResult =
            checkedResult(argv, run(argv, asRoot))

        RuntimeEnvironments.withUse(runtime) {
            installRawPackages(
                context = context,
                origin = origin,
                packageNames = packageNames,
                cachedOnly = cachedOnly,
                refreshFirst = refreshGit,
                upgradePackage = if (refreshGit) "git" else null,
                onLine = { onLine(it) },
            )
            val executable = when {
                githubCli -> "$bin/gh"
                tool != null -> "$bin/" + binaryName(tool, termux)
                else -> checkNotNull(TerminalShells.installedPath(runtime, checkNotNull(shell))) { "Shell 安装后未找到可执行文件" }
            }
            val probe = checked(listOf(executable, "--version"), asRoot = false)
            check(probe.output.isNotBlank()) { "原生工具未返回版本" }
            if (tool == SharedTool.NODE) checked(listOf("$bin/npm", "--version"), asRoot = false)
            if (tool == SharedTool.PYTHON) checked(listOf(executable, "-m", "pip", "--version"), asRoot = false)
            val version = probe.output.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
            if (runtime is RuntimeEnvironment.IndependentLinux && tool != null) {
                // Only a successful native execution may supersede a portable projection.
                recordGuestTool(LinuxEnvironmentManager.rootfs(context, runtime.distro), runtime.distro, tool, version)
            }
            origin.id + " 原生安装并执行成功：" + version
        }
    }
}
