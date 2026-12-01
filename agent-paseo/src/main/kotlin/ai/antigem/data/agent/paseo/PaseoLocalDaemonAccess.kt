package ai.antigem.data.agent.paseo

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.system.Os
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import ai.antigem.data.local.AppRuntimeProcesses
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RuntimeExecutionHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant

/** Resolves a running Paseo supervisor before consulting any local runtime installer. */
internal class PaseoLocalDaemonAccess(private val context: Context) {
    data class Connection(
        val endpoint: String,
        val authMode: PaseoAuthMode,
        val secret: String? = null,
        val dataDirectory: String = "",
        val discoveredLocally: Boolean = false,
        val linuxRuntime: String? = null
    )

    private data class RunningDaemon(val home: File, val lock: JSONObject, val target: String,
        val guest: PaseoGuestService.Location? = null) {
        val endpoint: String get() = "ws://$target/ws"
    }

    private val guestService = PaseoGuestService(context)
    private val runtime get() = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.appRuntime(context))
    private val androidHome get() = File(runtime.homePath)
    private val managedRoot get() = File(context.filesDir.canonicalFile, "components/services/paseo")
    private val managedHome get() = File(context.filesDir, "service-data/paseo")
    private val defaultHome get() = if (PaseoManagedInstallation.resolve(managedRoot) != null) managedHome else File(androidHome, ".paseo")
    private val teamHome get() = File(androidHome, ".local/share/antigem-paseo-team/state")

    suspend fun connect(
        config: PaseoConnectionConfig = PaseoConnectionPreferences(context).load(),
        startIfMissing: Boolean = true
    ): Connection {
        if (config.mode == PaseoConnectionMode.MANUAL) return manualConnection(config)
        if (!startIfMissing) {
            val daemon = discoverRunningDaemon() ?: error("未发现运行中的本机 Paseo Daemon。")
            return connectionFor(daemon)
        }
        return startupMutex.withLock {
            val daemon = discoverRunningDaemon() ?: if (guestService.pinned) {
                val guest = guestService.pinnedLocation() ?: error("Paseo 原有 Linux 环境不可用，请恢复该环境。")
                startGuestInstallation(guest)
            } else startOfficialInstallation(findConfiguredHome() ?: defaultHome)
            connectionFor(daemon)
        }
    }

    suspend fun installationStatus(): PaseoLocalServiceStatus = withContext(Dispatchers.IO) {
        if (guestService.pinned) {
            val guest = guestService.pinnedLocation()
            return@withContext PaseoLocalServiceStatus(version = guest?.let { guestService.release(it)?.version },
                prerequisitesReady = guest?.let(guestService::prerequisitesReady) == true)
        }
        val version = PaseoManagedInstallation.resolve(managedRoot)?.version
        val prerequisites = PaseoManagedInstallation.prerequisitesReady(runtime)
        val legacy = version == null && findPaseoCli() != null
        val guest = guestInstallTarget(PaseoManagedInstallation.hasSelection(managedRoot) || version != null || legacy)
        PaseoLocalServiceStatus(version = version, legacyInstalled = legacy,
            prerequisitesReady = if (guest != null) guestService.prerequisitesReady(guest) else prerequisites)
    }

    fun installedVersions(): List<String> =
        if (guestService.pinned) guestService.pinnedLocation()?.let {
            PaseoManagedInstallation.installedVersions(it.directory)
        }.orEmpty() else PaseoManagedInstallation.installedVersions(managedRoot)

    suspend fun installManaged(origin: ai.antigem.data.local.RuntimeEnvironmentIdentity, requestedVersion: String, onOutput: (String) -> Unit) = withContext(Dispatchers.IO) {
        startupMutex.withLock {
            check(RuntimeEnvironments.current(context).identity == origin) { "Runtime changed; reopen Paseo settings." }
            check(discoverRunningDaemon() == null) { "Stop the local Paseo daemon before changing its installation." }
            val guest = if (guestService.pinned) {
                guestService.pinnedLocation() ?: error("Paseo 原有 Linux 环境不可用，请恢复该环境。")
            } else guestInstallTarget(PaseoManagedInstallation.hasSelection(managedRoot) || findPaseoCli() != null)
            if (guest != null) {
                guestService.install(guest, requestedVersion, onOutput)
                return@withLock
            }
            val dataHome = findConfiguredHome() ?: managedHome
            PaseoManagedInstallation.install(
                context, runtime, managedRoot, managedRoot.absolutePath, dataHome.absolutePath,
                context.cacheDir.canonicalFile, context.cacheDir.canonicalPath, requestedVersion, onOutput,
            )
        }
    }

    // Preserve existing host installations and their data; a new installation
    // may instead use the explicitly selected independent Linux environment.
    private fun guestInstallTarget(hasHostInstallation: Boolean): PaseoGuestService.Location? =
        if (hasHostInstallation || findConfiguredHome() != null) null else guestService.selectedLocation()

    /** On-demand startup may attach to an existing service, but never launch it passively. */
    fun hasRunningDaemon(): Boolean = discoverRunningDaemon() != null

    private fun discoverRunningDaemon(expectedHome: File? = null): RunningDaemon? {
        if (guestService.pinned) {
            val guest = guestService.pinnedLocation() ?: return null
            return discoverGuestDaemon(guest)
        }
        val found = mutableListOf<RunningDaemon>()
        val seenHomes = mutableSetOf<String>()

        fun tryAddCandidate(paseoHome: File, expectedPid: Int) {
            val key = canonicalAppPath(paseoHome)
            if (key in seenHomes) return
            val lock = readLiveLock(paseoHome, expectedPid) ?: return
            seenHomes.add(key)
            val target = configuredTarget(readConfig(paseoHome))
            if (normalizeTarget(lock.optString("listen")) != target)
                error("Paseo 配置监听地址与正在运行的 Daemon 不一致：${paseoHome.absolutePath}")
            found += RunningDaemon(paseoHome, lock, target)
        }

        if (expectedHome == null) {
            for (process in AppRuntimeProcesses.list()) {
                if (process.title() != "Paseo Supervisor") continue
                val rawHome = process.environment("PASEO_HOME") ?: continue
                val paseoHome = runCatching { File(rawHome).canonicalFile }.getOrNull() ?: continue
                if (!isInsideAndroidHome(paseoHome)) continue

                tryAddCandidate(paseoHome, process.pid)
            }
        }

        val homeCandidates = if (expectedHome != null) listOf(expectedHome) else candidateHomeDirs()
        for (candidate in homeCandidates) {
            if (!isInsideAndroidHome(candidate)) continue
            val lockFile = File(candidate, "paseo.pid")
            if (!lockFile.isFile) continue
            val lockPid = runCatching { JSONObject(lockFile.readText()).optInt("pid", -1) }.getOrDefault(-1)
            if (lockPid > 1) tryAddCandidate(candidate, lockPid)
        }

        if (found.isEmpty()) return null

        val duplicateEndpoint = found.groupBy { it.target }.entries.firstOrNull { entry ->
            entry.value.map { canonicalAppPath(it.home) }.distinct().size > 1
        }
        duplicateEndpoint?.let { (target, daemons) ->
            error("多个 Paseo Daemon 使用同一监听地址 $target：${daemons.joinToString { it.home.absolutePath }}")
        }

        return found.minByOrNull { daemon -> homePriority(daemon.home) }
    }

    private fun discoverGuestDaemon(guest: PaseoGuestService.Location): RunningDaemon? {
        val home = guest.home
        if (home.canonicalFile != home.absoluteFile) return null
        val lockFile = File(home, "paseo.pid")
        if (!lockFile.isFile || lockFile.canonicalFile != lockFile.absoluteFile) return null
        val pid = runCatching { JSONObject(lockFile.readText()).optInt("pid", -1) }.getOrDefault(-1)
        if (pid <= 1) return null
        val lock = readLiveLock(home, pid, guest) ?: return null
        val target = configuredTarget(readConfig(home))
        check(normalizeTarget(lock.optString("listen")) == target) { "Paseo 进程锁与监听配置不一致。" }
        return RunningDaemon(home, lock, target, guest)
    }

    private suspend fun startGuestInstallation(guest: PaseoGuestService.Location): RunningDaemon {
        if (wasExplicitlyStopped(guest.home)) error("Paseo Daemon 已由用户停止；请在原 Linux 环境手动重新启动。")
        val config = File(guest.home, "config.json")
        if (config.exists()) {
            require(config.canonicalFile == config.absoluteFile && config.isFile) { "Linux Paseo 配置路径异常。" }
            configuredTarget(readConfig(guest.home))
        }
        val handle = guestService.start(guest)
        var started = false
        try {
            repeat(180) {
                discoverGuestDaemon(guest)?.let {
                    if (File(guest.home, "local-credential").isFile && handle.process.isAlive) {
                        started = true
                        return it
                    }
                }
                check(handle.process.isAlive) {
                    "Linux Paseo Daemon 提前退出（exit=${handle.status().exitCode}）；启动输出：${paseoStartupLog(context, "guest-${guest.distro.container}").absolutePath}"
                }
                delay(500)
            }
            error("Linux Paseo Daemon 启动后未发现匹配的进程锁和本机凭据；启动输出：${paseoStartupLog(context, "guest-${guest.distro.container}").absolutePath}")
        } finally {
            if (!started) handle.terminateTree()
        }
    }

    private fun homePriority(home: File): Int = when {
        samePath(home, File(androidHome, ".paseo-android")) -> 0
        samePath(home, teamHome) -> 1
        System.getenv("PASEO_HOME")?.let { samePath(home, File(it)) } == true -> 2
        samePath(home, File(androidHome, ".paseo")) -> 3
        else -> 4
    }

    private fun connectionFor(daemon: RunningDaemon): Connection {
        val credential = readCredential(daemon)
        return Connection(daemon.endpoint, PaseoAuthMode.LOCAL_CREDENTIAL, credential, daemon.home.absolutePath,
            discoveredLocally = true, linuxRuntime = daemon.guest?.let { RuntimeEnvironments.independentSelection(it.distro) })
    }

    private fun manualConnection(config: PaseoConnectionConfig): Connection {
        require(config.endpoint.startsWith("ws://") || config.endpoint.startsWith("wss://")) {
            "Paseo 地址必须使用 ws:// 或 wss://"
        }
        return when (config.authMode) {
            PaseoAuthMode.LOCAL_CREDENTIAL -> {
                val directory = config.dataDirectory.trim()
                if (directory.isBlank()) error("手动 Local Credential 模式需要填写 Paseo 数据目录")
                val home = File(directory).canonicalFile
                Connection(config.endpoint.trim(), PaseoAuthMode.LOCAL_CREDENTIAL, readCredentialFile(home), home.absolutePath)
            }
            PaseoAuthMode.PASSWORD -> {
                val password = config.password?.takeIf(String::isNotBlank)
                    ?: error("手动密码模式未保存 Daemon 密码")
                Connection(config.endpoint.trim(), PaseoAuthMode.PASSWORD, password, config.dataDirectory.trim())
            }
            PaseoAuthMode.NONE -> {
                require(config.allowsExplicitNoAuth()) { "无认证模式仅允许用于本机 Paseo Daemon" }
                Connection(config.endpoint.trim(), PaseoAuthMode.NONE, null, config.dataDirectory.trim())
            }
        }
    }

    private fun readCredential(daemon: RunningDaemon): String {
        val latestLock = readLiveLock(daemon.home, daemon.lock.optInt("pid"), daemon.guest)
            ?: error("Paseo Daemon 已退出或进程锁已失效")
        if (!sameInstance(latestLock, daemon.lock)) error("Paseo Daemon 在认证期间已重启，请重试")
        if (normalizeTarget(latestLock.optString("listen")) != daemon.target || configuredTarget(readConfig(daemon.home)) != daemon.target)
            error("Paseo 监听配置在认证期间已变化，请重新连接")

        if (daemon.guest != null) {
            val credential = File(daemon.home, "local-credential")
            check(credential.canonicalFile == credential.absoluteFile) { "Linux Paseo 凭据路径异常。" }
        }
        val token = readCredentialFile(daemon.home)
        val afterRead = readLiveLock(daemon.home, daemon.lock.optInt("pid"), daemon.guest)
            ?: error("读取认证凭据时 Paseo Daemon 已退出")
        if (!sameInstance(afterRead, latestLock)) error("Paseo Daemon 在认证期间已重启，请重试")
        if (normalizeTarget(afterRead.optString("listen")) != daemon.target)
            error("Paseo Daemon 的监听地址在认证期间已变化")
        return token
    }

    private fun readCredentialFile(home: File): String {
        val credentialFile = File(home, "local-credential")
        val privatePermissions = runCatching { AppRuntimeProcesses.hasPrivatePermissions(credentialFile) }
            .getOrElse { error("Paseo 本机凭据不存在；Daemon 可能尚未完成启动") }
        if (!privatePermissions)
            error("Paseo 本机凭据权限不安全，拒绝连接")
        val token = runCatching { credentialFile.readText().trim() }
            .getOrElse { error("无法读取 Paseo 本机凭据") }
        if (!token.matches(Regex("[A-Za-z0-9_-]{43}"))) error("Paseo 本机凭据格式无效")

        return token
    }

    private fun readLiveLock(paseoHome: File, expectedPid: Int, guest: PaseoGuestService.Location? = null): JSONObject? = runCatching {
        if (!AppRuntimeProcesses.hasPrivatePermissions(paseoHome)) return null
        val lockFile = File(paseoHome, "paseo.pid")
        if (guest != null && (paseoHome.canonicalFile != paseoHome.absoluteFile || lockFile.canonicalFile != lockFile.absoluteFile)) return null
        if (!AppRuntimeProcesses.hasPrivatePermissions(lockFile)) return null

        val lock = JSONObject(lockFile.readText())
        val pid = lock.optInt("pid", -1)
        if (pid != expectedPid || pid <= 1) return null
        if (guest == null && lock.optInt("uid", -1) != AppRuntimeProcesses.ownerUid) return null
        // The official lock begins with listen:null before its worker is ready.
        val listen = lock.opt("listen") as? String ?: return null
        if (lock.optString("hostname").isBlank() || listen.isBlank()) return null
        val startedAt = lock.optString("startedAt").takeIf(String::isNotBlank) ?: return null
        val process = AppRuntimeProcesses.find(pid) ?: return null
        val title = process.title() ?: return null
        if (title != "Paseo Supervisor" && !title.contains("paseo", ignoreCase = true) && !title.contains("node", ignoreCase = true)) {
            return null
        }
        val processHome = process.environment("PASEO_HOME")
        if (guest != null) {
            if (processHome != guest.guestHome || !guestService.ownsDaemon(guest, lock.optInt("uid", -1), process)) return null
        } else if (processHome != null && !samePath(File(processHome), paseoHome)) return null

        val lockBoot = lock.optString("bootId")
        val currentBoot = AppRuntimeProcesses.bootId()
        val currentBootMatches = if (lockBoot.isNotBlank() && currentBoot != null) {
            lockBoot == currentBoot
        } else {
            val startedAtMs = runCatching { Instant.parse(startedAt).toEpochMilli() }.getOrNull() ?: return null
            startedAtMs >= AppRuntimeProcesses.bootTimeMillis() - 5_000L
        }
        if (!currentBootMatches) return null
        lock
    }.getOrNull()

    private fun candidateHomeDirs(): List<File> = buildList {
        add(File(androidHome, ".paseo-android"))
        add(teamHome)
        System.getenv("PASEO_HOME")?.takeIf(String::isNotBlank)?.let { add(File(it)) }
        add(File(androidHome, ".paseo"))
        add(managedHome)
    }.mapNotNull { candidate ->
        runCatching { candidate.canonicalFile }.getOrNull()?.takeIf(::isInsideAndroidHome)
    }.distinctBy(::canonicalAppPath)

    private fun findConfiguredHome(): File? =
        candidateHomeDirs().firstOrNull { File(it, "config.json").isFile }

    /** Honors the legacy launcher marker and explicit shutdown events in the current daemon log. */
    private fun wasExplicitlyStopped(paseoHome: File): Boolean {
        if (samePath(paseoHome, teamHome) && File(teamHome, "antigem-manual-stop").exists()) return true

        val config = runCatching { readConfig(paseoHome) }.getOrNull() ?: return false
        val configuredLog = config.optJSONObject("log")?.optJSONObject("file")?.optString("path")
            ?.takeIf(String::isNotBlank)
        val logFile = configuredLog?.let { path ->
            val candidate = File(path)
            if (candidate.isAbsolute) candidate else File(paseoHome, path)
        } ?: File(paseoHome, "daemon.log")
        val events = runCatching {
            RandomAccessFile(logFile, "r").use { file ->
                val start = (file.length() - 256L * 1024L).coerceAtLeast(0L)
                file.seek(start)
                if (start > 0) file.readLine() // Discard a potentially truncated JSON record.
                generateSequence { file.readLine() }.mapNotNull { line ->
                    runCatching { JSONObject(String(line.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)) }.getOrNull()
                }.toList()
            }
        }.getOrNull() ?: return false

        var lastStop = -1
        var lastStart = -1
        events.forEachIndexed { index, event ->
            val message = event.optString("msg")
            if (message == "Spawning worker" || message == "Worker ready") lastStart = index
            if (message in setOf("Supervisor shutdown requested", "Worker requested shutdown") &&
                event.optString("reason") == "client_shutdown_rpc") lastStop = index
        }
        return lastStop > lastStart
    }

    private fun findPaseoCli(): File? {
        PaseoManagedInstallation.resolve(managedRoot)?.let { return it.cli }
        // A selected managed release is authoritative, including when damaged.
        if (PaseoManagedInstallation.hasSelection(managedRoot)) return null
        val legacyRoot = File(androidHome, ".local/share/antigem-paseo-team")
        PaseoManagedInstallation.resolve(legacyRoot)?.let { return it.cli }
        val userCli = File(androidHome, ".local/bin/paseo")
        if (userCli.isFile) return userCli
        val installed = runCatching {
            runtime.resolveExecutable("paseo", runtime.homePath, emptyMap())
        }.getOrNull()
        if (installed != null) return File(installed)
        val checkoutCli = File(runtime.projectsPath, "paseo/packages/cli")
        return File(checkoutCli, "bin/paseo").takeIf {
            it.isFile && File(checkoutCli, "dist/index.js").isFile
        }
    }

    private suspend fun startOfficialInstallation(paseoHome: File): RunningDaemon {
        if (wasExplicitlyStopped(paseoHome))
            error("Paseo Daemon 已由用户停止；请在终端手动重新启动 paseo daemon start")
        if (!runtime.isInstalled) error("本机 Paseo 所需的应用运行环境尚未安装")
        val cli = findPaseoCli()
            ?: error("未找到 Paseo CLI，请在 Paseo 设置中下载本机服务。")
        require(isInsideAndroidHome(paseoHome)) { "Paseo HOME 不在受管理的应用目录内" }
        preparePaseoHome(paseoHome.canonicalFile)
        configuredTarget(readConfig(paseoHome))
        val selected = runtime
        val startedAt = SystemClock.elapsedRealtime()
        // Same official foreground mode as the independent Linux launcher.
        // No detached daemon creation outside Runtime Core's owned tree.
        var launched: RuntimeExecutionHandle? = null
        var started = false
        try {
            withContext(Dispatchers.IO) {
                launched = selected.start(RuntimeLaunchRequest(
                    paseoDaemonArgv(cli.absolutePath, paseoHome.absolutePath),
                    workingDirectory = selected.homePath,
                    environment = mapOf("PASEO_HOME" to paseoHome.absolutePath),
                    redirectErrorStream = true))
            }
            val handle = checkNotNull(launched)
            handle.process.outputStream.close()
            val startupLog = capturePaseoStartupOutput(context, handle, "host", outputScope)
            repeat(180) {
                discoverRunningDaemon(paseoHome)?.let {
                    if (File(paseoHome, "local-credential").isFile && handle.process.isAlive) {
                        started = true
                        Log.i("PaseoStartup", "Owned daemon ready in ${SystemClock.elapsedRealtime() - startedAt} ms")
                        return it
                    }
                }
                check(handle.process.isAlive) {
                    "Paseo Daemon 提前退出（exit=${handle.status().exitCode}）；启动输出：${startupLog.absolutePath}"
                }
                delay(500)
            }
            error("Paseo Daemon 启动后未发现匹配的进程锁和本机凭据；启动输出：${startupLog.absolutePath}")
        } finally {
            if (!started) launched?.terminateTree()
        }
    }

    private fun readConfig(paseoHome: File): JSONObject = runCatching { JSONObject(File(paseoHome, "config.json").readText()) }
        .getOrElse { error("无法读取 Paseo 配置：${it.message ?: "配置格式错误"}") }

    private fun configuredTarget(config: JSONObject): String {
        val listen = config.optJSONObject("daemon")?.optString("listen").orEmpty()
        val match = Regex("^(127\\.0\\.0\\.1|localhost):([1-9][0-9]{0,4})$").matchEntire(listen)
            ?: error("Paseo 监听配置不是受支持的本机地址")
        val port = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..65535 }
            ?: error("Paseo 监听端口配置无效")
        return "127.0.0.1:$port"
    }

    private fun canonicalAppPath(file: File): String {
        val raw = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val pkg = context.applicationContext.packageName
        return raw.replaceFirst("/data/user/0/$pkg", "/data/data/$pkg")
    }

    private fun isInsideAndroidHome(path: File): Boolean {
        val parent = canonicalAppPath(androidHome)
        val child = canonicalAppPath(path)
        return child.startsWith("$parent${File.separator}") || child == canonicalAppPath(managedHome)
    }

    private fun samePath(left: File, right: File): Boolean =
        canonicalAppPath(left) == canonicalAppPath(right)

    private fun sameInstance(left: JSONObject, right: JSONObject): Boolean =
        left.optInt("pid") == right.optInt("pid") && left.optString("startedAt") == right.optString("startedAt")

    private companion object {
        val startupMutex = Mutex()
        val outputScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private fun normalizeTarget(value: String) = value.replace("localhost", "127.0.0.1")
}

/** Keep the latest startup transcript per service environment in the private app cache.
 * Drain after the size cap too, so a noisy daemon cannot block on its stdout pipe.
 * Never forward raw output (which may contain secrets) to Android logcat. */
internal fun paseoStartupLog(context: Context, label: String): File {
    require(label.matches(Regex("[a-zA-Z0-9_-]+")))
    return File(context.cacheDir, "paseo-$label-startup.log")
}

internal fun capturePaseoStartupOutput(
    context: Context, handle: RuntimeExecutionHandle, label: String, scope: CoroutineScope
): File {
    val log = paseoStartupLog(context, label)
    val output = try {
        Files.deleteIfExists(log.toPath())
        Files.newOutputStream(log.toPath(), CREATE_NEW, WRITE).also {
            try { Os.chmod(log.absolutePath, 384) } catch (failure: Exception) {
                it.close()
                throw failure
            }
        }
    } catch (failure: Exception) {
        handle.terminateTree()
        throw failure
    }
    scope.launch {
        try {
            output.use { saved ->
                handle.process.inputStream.use { stream ->
                    val buffer = ByteArray(8192)
                    var remaining = 2 * 1024 * 1024
                    var truncated = false
                    var writable = true
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (!writable) continue
                        try {
                            val retained = minOf(count, remaining)
                            if (retained > 0) saved.write(buffer, 0, retained)
                            remaining -= retained
                            if (retained < count && !truncated) {
                                saved.write("\n[Agclio: startup output truncated at 2 MiB]\n".toByteArray())
                                truncated = true
                            }
                            saved.flush()
                        } catch (_: java.io.IOException) {
                            writable = false
                            Log.w("PaseoStartup", "Could not save complete startup output")
                        }
                    }
                }
            }
        } catch (_: java.io.IOException) {
            Log.w("PaseoStartup", "Startup output stream closed")
        }
    }
    return log
}
