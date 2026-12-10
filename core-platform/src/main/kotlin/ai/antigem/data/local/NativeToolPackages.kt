package ai.antigem.data.local

import ai.antigem.data.local.chroot.ChrootManager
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

    // APT refuses even download-only installs while a previous dpkg transaction is pending.
    private fun interruptedDpkg(result: LocalCommandResult): Boolean =
        result.exitCode > 0 && result.output.contains("dpkg was interrupted", ignoreCase = true) &&
            result.output.contains("dpkg --configure -a")

    internal suspend fun runAptWithDpkgRecovery(argv: List<String>, dpkg: String,
        run: suspend (List<String>) -> LocalCommandResult, onLine: (String) -> Unit): LocalCommandResult {
        val first = run(argv)
        if (!interruptedDpkg(first)) return first
        onLine("检测到未完成的 dpkg 安装，正在恢复软件包配置…")
        // Preserve existing configuration files and let dpkg acquire its own locks.
        val repair = run(listOf(dpkg, "--force-confold", "--configure", "-a"))
        check(repair.exitCode == 0) {
            if (repair.output.contains("status-old", ignoreCase = true) &&
                repair.output.contains("Permission denied", ignoreCase = true)
            ) {
                "dpkg 硬链接操作被系统拒绝（请重试，或在「独立 Linux 设置 → 执行器」中确认已启用 Crest / 最新 PRoot）：" + repair.output.takeLast(512)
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

    private fun supportsRuntime(runtime: RuntimeEnvironment): Boolean =
        runtime.isInstalled && when (runtime) {
            is RuntimeEnvironment.Termux -> runtime.supportsStdio &&
                runtime.capabilities.packageManager == "pkg" &&
                File(LocalEnvironmentManager.getBinDir(runtime.context), "apt-get").canExecute()
            is RuntimeEnvironment.IndependentLinux -> runtime.supportsStdio
            is RuntimeEnvironment.Ubuntu -> runtime.install?.let {
                it.os.contains("ubuntu", ignoreCase = true) || it.os.contains("debian", ignoreCase = true)
            } == true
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

    internal fun chrootAptCacheKey(osRelease: String, architecture: String): String? {
        val values = osRelease.lineSequence().mapNotNull { line ->
            val key = line.substringBefore('=', "")
            if (key !in setOf("ID", "VERSION_ID")) null
            else key to line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
        }.toMap()
        val id = values["ID"] ?: return null
        val version = values["VERSION_ID"] ?: return null
        val token = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")
        if (id !in setOf("ubuntu", "debian") || !token.matches(version) ||
            architecture !in setOf("arm64", "amd64", "armhf", "i386")) return null
        return "chroot-$id-$version/$architecture/apt"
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
        val rootChroot = origin as? RuntimeEnvironment.Ubuntu
        val prefix = if (termux) LocalEnvironmentManager.getPrefixDir(context).canonicalPath else ""
        val manager = if (termux) "apt" else origin.capabilities.packageManager ?: error("目标环境没有原生包管理器")
        val nativePath = if (termux) "$prefix/bin:/system/bin" else "/usr/sbin:/usr/bin:/sbin:/bin"
        val nativeEnv = mapOf("PATH" to nativePath, "DEBIAN_FRONTEND" to "noninteractive") +
            if (manager == "apt") mapOf("LC_ALL" to "C") else emptyMap()
        val packageNames = uninstallPackages(tool, manager, termux)
        val bin = if (termux) "$prefix/bin" else "/usr/bin"

        suspend fun run(argv: List<String>): LocalCommandResult {
            currentCoroutineContext().ensureActive()
            if (rootChroot != null) {
                val install = checkNotNull(rootChroot.install)
                val registered = RuntimeEnvironments.byId(context, rootChroot.id) as? RuntimeEnvironment.Ubuntu
                check(registered?.install == install) { "Chroot 已移除或身份已变更" }
                fun quote(value: String) = "'" + value.replace("'", "'\''") + "'"
                val locale = if (manager == "apt") "export LC_ALL=C; " else ""
                val script = "export PATH=" + quote(nativePath) + "; export DEBIAN_FRONTEND=noninteractive; " + locale + "exec " +
                    argv.joinToString(" ", transform = ::quote)
                val args = listOf("exec", "--root", install.path, "--term", "dumb", "--as-root", "--cmd", ChrootManager.b64(script))
                val result = withContext(NonCancellable) {
                    ChrootManager.runCtl(context, args, onLine = onLine, timeoutMs = 15 * 60_000L)
                }
                currentCoroutineContext().ensureActive()
                return LocalCommandResult(result.exitCode, (result.out + result.err).joinToString("\n"), 0)
            }
            val env = if (termux) "$prefix/bin/env" else "/usr/bin/env"
            val clean = listOf(env, "-u", "GIT_EXEC_PATH", "-u", "GIT_TEMPLATE_DIR", "-u", "GIT_SSL_CAINFO")
            return origin.executeArgvLive(clean + argv, environment = nativeEnv) { onLine(it) }
        }

        suspend fun transaction(): String {
            check(RuntimeEnvironments.byId(context, origin.id)?.isInstalled == true) { "目标环境已移除" }
            val result = when (manager) {
                "apt" -> {
                    val argv = listOf("$bin/apt-get", "-y", "remove") + packageNames
                    runAptWithDpkgRecovery(argv, "$bin/dpkg", { run(it) }, onLine)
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
        if (rootChroot != null) transaction() else RuntimeEnvironments.withUse(origin) { transaction() }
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
                downloadFile("https://github.com/cli/cli/releases/download/$tag/$assetName", tempArchive)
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

    private fun downloadFile(url: String, destination: File) {
        GitHubNetworkHelper.downloadFileWithFailover(
            directUrl = url,
            destination = destination,
            userAgent = "Agclio-Android"
        )
    }

    private suspend fun installPackage(context: Context, origin: RuntimeEnvironment, tool: SharedTool?,
        shell: TerminalShells.Choice?, cachedOnly: Boolean, onLine: (String) -> Unit,
        githubCli: Boolean = false): String = withContext(Dispatchers.IO) {
        val runtime = origin
        val termux = runtime is RuntimeEnvironment.Termux
        val rootChroot = runtime as? RuntimeEnvironment.Ubuntu
        val prefix = if (termux) LocalEnvironmentManager.getPrefixDir(context).canonicalPath else ""
        val manager = if (termux) "apt" else runtime.capabilities.packageManager ?: error("目标环境没有原生包管理器")
        val nativePath = if (termux) "$prefix/bin:/system/bin" else "/usr/sbin:/usr/bin:/sbin:/bin"
        val nativeEnv = mapOf("PATH" to nativePath, "DEBIAN_FRONTEND" to "noninteractive") +
            if (manager == "apt") mapOf("LC_ALL" to "C") else emptyMap()
        val packageNames = when {
            githubCli -> listOf(githubCliPackage(manager))
            tool != null -> packages(tool, manager, termux)
            else -> listOf(checkNotNull(shell).command)
        }
        val bin = if (termux) "$prefix/bin" else "/usr/bin"
        if (githubCli) onLine("$manager: ${packageNames.joinToString()}")

        suspend fun run(argv: List<String>, asRoot: Boolean = true,
            stdin: ((java.io.OutputStream) -> Unit)? = null): LocalCommandResult {
            currentCoroutineContext().ensureActive()
            if (rootChroot != null) {
                val install = checkNotNull(rootChroot.install)
                val registered = RuntimeEnvironments.byId(context, rootChroot.id) as? RuntimeEnvironment.Ubuntu
                check(registered?.install == install) { "Chroot 已移除或身份已变更" }
                // Explicit package management via existing root controller, NOT Agent stdio.
                fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
                val locale = if (manager == "apt") "export LC_ALL=C; " else ""
                val script = "export PATH=" + quote(nativePath) + "; export DEBIAN_FRONTEND=noninteractive; " + locale + "exec " +
                    argv.joinToString(" ", transform = ::quote)
                val args = mutableListOf("exec", "--root", install.path, "--term", "dumb")
                if (asRoot) args += "--as-root" else args += listOf("--user", install.user)
                args += listOf("--cmd", ChrootManager.b64(script))
                val result = withContext(NonCancellable) {
                    ChrootManager.runCtl(context, args, stdin = stdin, onLine = onLine, timeoutMs = 30 * 60_000L)
                }
                currentCoroutineContext().ensureActive()
                return LocalCommandResult(result.exitCode, (result.out + result.err).joinToString("\n"), 0)
            }
            require(stdin == null) { "Package archive transfer requires the root controller" }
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

        // Use the existing privileged controller for rootfs files that Android
        // cannot open directly. Each transferred archive is staged and checked
        // before publication; APT still authenticates it against its own indexes.
        suspend fun rootCacheStore(): File? {
            if (rootChroot == null) return null
            val os = checked(listOf("/bin/cat", "/etc/os-release")).output
            val arch = checked(listOf("/usr/bin/dpkg", "--print-architecture"))
                .output.lineSequence().lastOrNull { it.isNotBlank() }?.trim().orEmpty()
            val key = chrootAptCacheKey(os, arch) ?: error("无法确认 Chroot 软件包缓存兼容身份")
            val base = File(context.filesDir.canonicalFile, "components/native-packages")
            val store = File(base, key)
            check(store.canonicalFile == store.absoluteFile && store.toPath().startsWith(base.toPath()))
            Files.createDirectories(store.toPath())
            return store
        }

        suspend fun restoreRootArchives(store: File, cache: String) {
            for (archive in store.listFiles().orEmpty()) {
                currentCoroutineContext().ensureActive()
                if (!isDebArchiveName(archive.name) || !Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS) ||
                    archive.length() <= 0L) continue
                val digest = archiveSha256(archive)
                // Parameters, not interpolated shell commands. Reject redirected
                // cache directories, verify the streamed file, rename atomically.
                val script = """
                    set -eu
                    cache="${'$'}1"
                    name="${'$'}2"
                    expected="${'$'}3"
                    [ "${'$'}(readlink -f -- "${'$'}cache")" = "${'$'}cache" ]
                    tmp="${'$'}(mktemp -- "${'$'}cache/.archive-XXXXXXXX")"
                    trap 'rm -f -- "${'$'}tmp"' EXIT
                    cat > "${'$'}tmp"
                    actual="${'$'}(sha256sum -- "${'$'}tmp")"
                    [ "${'$'}{actual%% *}" = "${'$'}expected" ]
                    chmod 644 "${'$'}tmp"
                    mv -fT -- "${'$'}tmp" "${'$'}cache/${'$'}name"
                """.trimIndent()
                val result = run(listOf("/bin/sh", "-c", script, "sh", cache, archive.name, digest),
                    stdin = { output -> archive.inputStream().use { it.copyTo(output) } })
                check(result.exitCode == 0) { "Chroot 缓存导入失败：${archive.name}；${result.output.takeLast(1024)}" }
            }
        }

        suspend fun retainRootArchives(store: File, cache: String) {
            val install = checkNotNull(rootChroot?.install)
            val listed = checked(listOf("/bin/sh", "-c", """
                set -eu
                [ "${'$'}(readlink -f -- "${'$'}1")" = "${'$'}1" ]
                find "${'$'}1" -maxdepth 1 -type f -name '*.deb' -printf 'AGCLIO_ARCHIVE %f\n'
            """.trimIndent(), "sh", cache))
            val names = listed.output.lineSequence().filter { it.startsWith("AGCLIO_ARCHIVE ") }
                .map { it.removePrefix("AGCLIO_ARCHIVE ") }.filter(::isDebArchiveName).distinct().toList()
            for (name in names) {
                currentCoroutineContext().ensureActive()
                val registered = RuntimeEnvironments.byId(context, origin.id) as? RuntimeEnvironment.Ubuntu
                check(registered?.install == install) { "Chroot 已移除或身份已变更" }
                val guestPath = "$cache/$name"
                val hash = checked(listOf("/usr/bin/sha256sum", "--", guestPath)).output.lineSequence()
                    .map { it.substringBefore(' ') }.lastOrNull { it.matches(Regex("[a-f0-9]{64}")) }
                    ?: error("无法读取 Chroot 安装包校验值：$name")
                val dest = File(store, name)
                check(dest.canonicalFile == dest.absoluteFile)
                if (Files.isRegularFile(dest.toPath(), NOFOLLOW_LINKS) && archiveSha256(dest) == hash) continue
                val tmp = Files.createTempFile(store.toPath(), ".archive-", ".tmp").toFile()
                try {
                    val result = ChrootManager.copyOut(context, install, guestPath, tmp)
                    check(result.ok && tmp.length() > 0L && archiveSha256(tmp) == hash) {
                        "Chroot 安装包缓存校验失败：$name"
                    }
                    Files.move(tmp.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(tmp.toPath())
                }
            }
        }

        suspend fun transaction(): String {
            check(RuntimeEnvironments.byId(context, origin.id)?.isInstalled == true) { "目标环境已移除" }
            when (manager) {
                "apt" -> {
                    val cache = if (termux) "$prefix/var/cache/agclio-native/apt" else "/var/cache/agclio-native/apt"
                    val apt = "$bin/apt-get"
                    checked(listOf("$bin/mkdir", "-p", "$cache/partial"))
                    val hostCache = guestCache(runtime, cache)
                    val store = if (rootChroot != null) rootCacheStore() else packageCacheStore(context, runtime, "apt")
                    if (hostCache != null && store != null) copyAptArchives(store, hostCache)
                    else if (rootChroot != null && store != null) restoreRootArchives(store, cache)
                    val options = listOf(apt, "-o", "Dir::Cache::archives=$cache",
                        "-o", "APT::Keep-Downloaded-Packages=true",
                        "-o", "Binary::apt::APT::Keep-Downloaded-Packages=true")
                    suspend fun aptInstall(argv: List<String>) =
                        runAptWithDpkgRecovery(argv, "$bin/dpkg", { run(it) }, onLine)
                    if (!cachedOnly) {
                        val download = options + listOf("-y", "--no-remove", "--download-only", "install") + packageNames
                        val first = aptInstall(download)
                        if (first.exitCode != 0) {
                            check(first.exitCode >= 0) { "下载未确认退出：" + first.output.takeLast(1024) }
                            checked(options + "update")
                            checkedResult(download, aptInstall(download))
                        }
                        if (hostCache != null && store != null) copyAptArchives(hostCache, store)
                        else if (rootChroot != null && store != null) retainRootArchives(store, cache)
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
                    checked(args + (if (cachedOnly) listOf("--no-network") else emptyList()) + "add" + packageNames)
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
                    checked(args + (if (cachedOnly) listOf("--cacheonly") else emptyList()) + "install" + packageNames)
                    if (hostCache != null && store != null) copyRpmArchives(hostCache, store)
                }
                else -> error("不支持的原生包管理器：$manager")
            }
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
            return origin.id + " 原生安装并执行成功：" + version
        }
        if (rootChroot != null) transaction() else RuntimeEnvironments.withUse(runtime) { transaction() }
    }
}
