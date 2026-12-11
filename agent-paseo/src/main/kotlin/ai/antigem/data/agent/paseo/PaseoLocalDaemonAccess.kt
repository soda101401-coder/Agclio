package ai.antigem.data.agent.paseo

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import ai.antigem.data.local.AppRuntimeProcesses
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RustPaseoRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    private val runtime get() = RuntimeEnvironments.appRuntime(context)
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
        val target = RuntimeEnvironments.current(context)
        return startupMutex(target.id).withLock {
            val existing = discoverRunningDaemon(target)
            val daemon = existing ?: if (!startIfMissing) {
                error("当前运行环境未发现 Paseo Daemon。")
            } else {
                startOrAttachRunningDaemon(target)
            }
            connectionFor(daemon)
        }
    }

    suspend fun installationStatus(target: RuntimeEnvironment = RuntimeEnvironments.current(context)): PaseoLocalServiceStatus = withContext(Dispatchers.IO) {
        if (target.id != "app:termux") {
            val guest = guestService.locationFor(target)
            return@withContext PaseoLocalServiceStatus(version = guest?.let { guestService.release(it)?.version },
                prerequisitesReady = guest?.let(guestService::prerequisitesReady) == true, runtimeId = target.id)
        }
        val version = PaseoManagedInstallation.resolve(managedRoot)?.version
        PaseoLocalServiceStatus(version = version, legacyInstalled = version == null && findPaseoCli() != null,
            prerequisitesReady = PaseoManagedInstallation.prerequisitesReady(target), runtimeId = target.id)
    }

    fun installedVersions(): List<String> {
        val target = RuntimeEnvironments.current(context)
        return if (target.id == "app:termux") PaseoManagedInstallation.installedVersions(managedRoot)
        else guestService.locationFor(target)?.let { PaseoManagedInstallation.installedVersions(it.directory) }.orEmpty()
    }

    suspend fun installManaged(origin: ai.antigem.data.local.RuntimeEnvironmentIdentity, requestedVersion: String, onOutput: (String) -> Unit) = withContext(Dispatchers.IO) {
        startupMutex(origin.id).withLock {
            val target = RuntimeEnvironments.byId(context, origin.id)
            check(target != null && target.identity == origin && target.isInstalled) { "目标运行环境不可用。" }
            check(discoverRunningDaemon(target) == null) { "请先停止目标环境的 Paseo Daemon。" }
            if (target.id != "app:termux") {
                val guest = guestService.locationFor(target) ?: error("目标运行环境不支持本机 Paseo。")
                guestService.install(guest, requestedVersion, onOutput)
                return@withLock
            }
            val dataHome = findConfiguredHome() ?: managedHome
            PaseoManagedInstallation.install(
                context, target, managedRoot, managedRoot.absolutePath, dataHome.absolutePath,
                context.cacheDir.canonicalFile, context.cacheDir.canonicalPath, requestedVersion, onOutput,
            )
        }
    }

    /** Existing clients keep their connection; a new connection uses its selected environment. */
    fun hasRunningDaemon(): Boolean = discoverRunningDaemon(RuntimeEnvironments.current(context)) != null

    private fun discoverRunningDaemon(target: RuntimeEnvironment): RunningDaemon? =
        if (target.id == "app:termux") discoverTermuxDaemon()
        else guestService.locationFor(target)?.let(::discoverGuestDaemon)

    private fun discoverTermuxDaemon(expectedHome: File? = null): RunningDaemon? {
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

    private suspend fun startOrAttachRunningDaemon(target: RuntimeEnvironment): RunningDaemon {
        return try {
            if (target.id == "app:termux") {
                startOfficialInstallation(findConfiguredHome() ?: defaultHome)
            } else {
                val guest = guestService.locationFor(target) ?: error("当前运行环境不支持本机 Paseo。")
                startGuestInstallation(guest)
            }
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val message = failure.message.orEmpty()
            if (!message.contains("already running in this environment", ignoreCase = true)) throw failure
            Log.w(TAG, "Paseo already live in ${target.id}; waiting to attach existing daemon")
            awaitRunningDaemon(target)
                ?: error("本机 Paseo 服务正在运行但尚未就绪，请稍后重试。")
        }
    }

    private suspend fun awaitRunningDaemon(target: RuntimeEnvironment, timeoutMs: Long = 45_000L): RunningDaemon? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            discoverRunningDaemon(target)?.let { return it }
            delay(150L)
        }
        return discoverRunningDaemon(target)
    }

    private suspend fun startGuestInstallation(guest: PaseoGuestService.Location): RunningDaemon {
        if (wasExplicitlyStopped(guest.home)) error("Paseo Daemon 已由用户停止；请在原 Linux 环境手动重新启动。")
        cleanupOrphanedGuestDaemon(guest)
        return guestService.start(guest) {
            checkNotNull(discoverGuestDaemon(guest)) { "Linux Paseo Daemon 未通过本机实例验证。" }
        }
    }

    /**
     * When local-bridge restarts or an earlier guest container exits uncleanly,
     * a previous Paseo process (or stale paseo.pid) can remain in the same PASEO_HOME.
     * Because discoverGuestDaemon requires current bridge ownership, spawning a new
     * `paseo daemon run` without clearing that orphan causes Paseo to hit the existing
     * lock/port and immediately exit with status 0.
     */
    private suspend fun cleanupOrphanedGuestDaemon(guest: PaseoGuestService.Location) {
        val home = guest.home
        if (home.canonicalFile != home.absoluteFile || !home.isDirectory) return
        val lockFile = File(home, "paseo.pid")
        val lockJson = runCatching {
            if (lockFile.isFile && lockFile.canonicalFile == lockFile.absoluteFile) {
                JSONObject(lockFile.readText())
            } else null
        }.getOrNull()
        val lockPid = lockJson?.optInt("pid", -1) ?: -1

        val orphanPids = linkedSetOf<Int>()
        fun isGuestPaseoProcess(entry: AppRuntimeProcesses.Entry): Boolean {
            if (entry.environment("PASEO_HOME") != guest.guestHome) return false
            val title = entry.title().orEmpty()
            return title == "Paseo Supervisor" ||
                title.contains("paseo", ignoreCase = true) ||
                title.contains("node", ignoreCase = true)
        }

        if (lockPid > 1) {
            val lockedProc = AppRuntimeProcesses.find(lockPid)
            if (lockedProc != null && isGuestPaseoProcess(lockedProc) &&
                !guestService.ownsDaemon(guest, lockedProc.pid)
            ) {
                orphanPids += lockedProc.pid
            }
        }
        for (proc in AppRuntimeProcesses.list()) {
            if (proc.pid in orphanPids) continue
            if (!isGuestPaseoProcess(proc)) continue
            if (guestService.ownsDaemon(guest, proc.pid)) continue
            orphanPids += proc.pid
        }

        if (orphanPids.isNotEmpty()) {
            Log.w(TAG, "Cleaning up ${orphanPids.size} orphaned guest Paseo process(es) for ${guest.distro.container}: $orphanPids")
            orphanPids.forEach { pid -> runCatching { Os.kill(pid, OsConstants.SIGTERM) } }
            val termDeadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < termDeadline && orphanPids.any { AppRuntimeProcesses.find(it) != null }) {
                delay(100L)
            }
            val survivors = orphanPids.filter { AppRuntimeProcesses.find(it) != null }
            if (survivors.isNotEmpty()) {
                survivors.forEach { pid -> runCatching { Os.kill(pid, OsConstants.SIGKILL) } }
                val killDeadline = System.currentTimeMillis() + 600L
                while (System.currentTimeMillis() < killDeadline && survivors.any { AppRuntimeProcesses.find(it) != null }) {
                    delay(80L)
                }
            }
        }

        if (lockFile.isFile && lockFile.canonicalFile == lockFile.absoluteFile) {
            val remainingPid = runCatching { JSONObject(lockFile.readText()).optInt("pid", -1) }.getOrDefault(-1)
            val stillAlive = remainingPid > 1 && AppRuntimeProcesses.find(remainingPid) != null
            if (!stillAlive) {
                runCatching { lockFile.delete() }
            }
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
        validatedPaseoLock(lock, expectedPid) { pid ->
            // Linux services are already bound to the selected environment and HOME
            // by the Rust supervisor. Guest UID, boot ID and /proc cmdline/environ
            // are not reliable Android-side identity evidence across guest executors.
            if (guest != null) guestService.ownsDaemon(guest, pid)
            else legacyTermuxOwnsLock(paseoHome, lock, pid)
        }
    }.onFailure { error ->
        if (error !is kotlinx.coroutines.CancellationException) {
            Log.w(TAG, "readLiveLock failed for ${paseoHome.absolutePath}: ${error.message}")
        }
    }.getOrNull()

    /** Legacy, externally launched Termux daemons have no Rust ownership record. */
    private fun legacyTermuxOwnsLock(paseoHome: File, lock: JSONObject, pid: Int): Boolean {
        if (lock.optInt("uid", -1) != AppRuntimeProcesses.ownerUid) return false
        val process = AppRuntimeProcesses.find(pid) ?: return false
        val title = process.title() ?: return false
        if (title != "Paseo Supervisor" && !title.contains("paseo", ignoreCase = true) && !title.contains("node", ignoreCase = true)) {
            return false
        }
        val processHome = process.environment("PASEO_HOME")
        if (processHome != null && !samePath(File(processHome), paseoHome)) return false

        val lockBoot = lock.optString("bootId")
        val currentBoot = AppRuntimeProcesses.bootId()
        val currentBootMatches = if (lockBoot.isNotBlank() && currentBoot != null) {
            lockBoot == currentBoot
        } else {
            val startedAtMs = runCatching { Instant.parse(lock.optString("startedAt")).toEpochMilli() }.getOrNull() ?: return false
            startedAtMs >= AppRuntimeProcesses.bootTimeMillis() - 5_000L
        }
        return currentBootMatches
    }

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
        val staleLock = File(paseoHome, "paseo.pid")
        if (staleLock.isFile && staleLock.canonicalFile == staleLock.absoluteFile) {
            val pid = runCatching { JSONObject(staleLock.readText()).optInt("pid", -1) }.getOrDefault(-1)
            if (pid <= 1 || AppRuntimeProcesses.find(pid) == null) {
                runCatching { staleLock.delete() }
            }
        }
        return RustPaseoRuntime.start(context, runtime,
            paseoDaemonArgv(cli.absolutePath, paseoHome.absolutePath),
            paseoHome.canonicalFile, paseoHome.absolutePath, paseoStartupLog(context, "host")) {
            checkNotNull(discoverTermuxDaemon(paseoHome)) { "Paseo Daemon 未通过本机实例验证。" }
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
        private const val TAG = "PaseoLocalDaemonAccess"
        private val startupLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
        fun startupMutex(runtimeId: String): Mutex = startupLocks.getOrPut(runtimeId) { Mutex() }
    }

    private fun normalizeTarget(value: String) = value.replace("localhost", "127.0.0.1")
}

/** Native lock readiness and identity are separate; the owner decides how to prove identity. */
internal fun validatedPaseoLock(
    lock: JSONObject,
    expectedPid: Int,
    owns: (Int) -> Boolean,
): JSONObject? {
    val pid = lock.optInt("pid", -1)
    if (pid != expectedPid || pid <= 1) return null
    // The official lock begins with listen:null before its worker is ready.
    val listen = lock.opt("listen") as? String ?: return null
    if (lock.optString("hostname").isBlank() || listen.isBlank() || lock.optString("startedAt").isBlank()) return null
    return lock.takeIf { owns(pid) }
}

/** Keep the latest startup transcript per service environment in the private app cache.
 * Drain after the size cap too, so a noisy daemon cannot block on its stdout pipe.
 * Never forward raw output (which may contain secrets) to Android logcat. */
internal fun paseoStartupLog(context: Context, label: String): File {
    require(label.matches(Regex("[a-zA-Z0-9_-]+")))
    return File(context.cacheDir, "paseo-$label-startup.log")
}

/**
 * Early app-launch pre-warmer for managed local Paseo daemons.
 * Shares [PaseoLocalDaemonAccess]'s per-runtime startup mutex so [PaseoChatBackend.startOnAppLaunch]
 * attaches immediately once the daemon is ready instead of racing a second launch.
 */
object PaseoStartupPrewarmer {
    suspend fun prewarmIfManaged(context: Context) {
        val app = context.applicationContext
        val config = PaseoConnectionPreferences(app).load()
        if (!config.enabled || config.mode != PaseoConnectionMode.AUTO || config.startupPolicy != PaseoStartupPolicy.MANAGED) return
        if (!RuntimeEnvironments.current(app).isInstalled) return
        runCatching {
            PaseoLocalDaemonAccess(app).connect(config, startIfMissing = true)
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            Log.d("PaseoStartupPrewarmer", "Early Paseo prewarm deferred: ${err.message}")
        }
    }
}
