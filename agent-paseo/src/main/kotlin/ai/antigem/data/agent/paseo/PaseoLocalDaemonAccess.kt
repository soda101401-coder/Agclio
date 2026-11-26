package ai.antigem.data.agent.paseo

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.util.Log
import ai.antigem.data.local.LocalEnvironmentManager
import kotlinx.coroutines.delay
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
        val discoveredLocally: Boolean = false
    )

    private data class RunningDaemon(val home: File, val lock: JSONObject, val target: String) {
        val endpoint: String get() = "ws://$target/ws"
    }

    private val androidHome = LocalEnvironmentManager.getHomeDir(context.applicationContext)
    private val defaultHome = File(androidHome, ".paseo")
    private val teamHome = File(androidHome, ".local/share/antigem-paseo-team/state")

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
            val daemon = discoverRunningDaemon() ?: startOfficialInstallation(findConfiguredHome() ?: defaultHome)
            connectionFor(daemon)
        }
    }

    suspend fun startOnAppLaunch(): Unit = startupMutex.withLock {
        val config = PaseoConnectionPreferences(context).load()
        if (config.mode != PaseoConnectionMode.AUTO || config.startupPolicy != PaseoStartupPolicy.MANAGED) return@withLock
        if (discoverRunningDaemon() != null) return@withLock
        val home = findConfiguredHome() ?: defaultHome.takeIf { findPaseoCli() != null } ?: return@withLock
        if (!wasExplicitlyStopped(home)) startOfficialInstallation(home)
    }

    private fun discoverRunningDaemon(expectedHome: File? = null): RunningDaemon? {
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
            val processes = File("/proc").listFiles().orEmpty()
            for (proc in processes) {
                val pid = proc.name.toIntOrNull() ?: continue
                if (runCatching { Os.stat(proc.absolutePath).st_uid != Process.myUid() }.getOrDefault(true)) continue
                val title = readProcessTitle(proc) ?: continue
                if (title != "Paseo Supervisor") continue

                val rawHome = readProcessEnvironment(proc, "PASEO_HOME") ?: continue
                val paseoHome = runCatching { File(rawHome).canonicalFile }.getOrNull() ?: continue
                if (!isInsideAndroidHome(paseoHome)) continue

                tryAddCandidate(paseoHome, pid)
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

    private fun homePriority(home: File): Int = when {
        samePath(home, File(androidHome, ".paseo-android")) -> 0
        samePath(home, teamHome) -> 1
        System.getenv("PASEO_HOME")?.let { samePath(home, File(it)) } == true -> 2
        samePath(home, File(androidHome, ".paseo")) -> 3
        else -> 4
    }

    private suspend fun waitForDaemon(expectedHome: File): RunningDaemon {
        repeat(30) {
            discoverRunningDaemon(expectedHome)?.let { return it }
            delay(500)
        }
        error("Paseo Daemon 启动命令已完成，但未发现匹配的本机进程锁")
    }

    private fun connectionFor(daemon: RunningDaemon): Connection {
        val credential = readCredential(daemon)
        return Connection(daemon.endpoint, PaseoAuthMode.LOCAL_CREDENTIAL, credential, daemon.home.absolutePath, discoveredLocally = true)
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
        val latestLock = readLiveLock(daemon.home, daemon.lock.optInt("pid"))
            ?: error("Paseo Daemon 已退出或进程锁已失效")
        if (!sameInstance(latestLock, daemon.lock)) error("Paseo Daemon 在认证期间已重启，请重试")
        if (normalizeTarget(latestLock.optString("listen")) != daemon.target || configuredTarget(readConfig(daemon.home)) != daemon.target)
            error("Paseo 监听配置在认证期间已变化，请重新连接")

        val token = readCredentialFile(daemon.home)
        val afterRead = readLiveLock(daemon.home, daemon.lock.optInt("pid"))
            ?: error("读取认证凭据时 Paseo Daemon 已退出")
        if (!sameInstance(afterRead, latestLock)) error("Paseo Daemon 在认证期间已重启，请重试")
        if (normalizeTarget(afterRead.optString("listen")) != daemon.target)
            error("Paseo Daemon 的监听地址在认证期间已变化")
        return token
    }

    private fun readCredentialFile(home: File): String {
        val credentialFile = File(home, "local-credential")
        val stat = runCatching { Os.stat(credentialFile.absolutePath) }
            .getOrElse { error("Paseo 本机凭据不存在；Daemon 可能尚未完成启动") }
        if (stat.st_uid != Process.myUid() || stat.st_mode and 0x3f != 0)
            error("Paseo 本机凭据权限不安全，拒绝连接")
        val token = runCatching { credentialFile.readText().trim() }
            .getOrElse { error("无法读取 Paseo 本机凭据") }
        if (!token.matches(Regex("[A-Za-z0-9_-]{43}"))) error("Paseo 本机凭据格式无效")

        return token
    }

    private fun readLiveLock(paseoHome: File, expectedPid: Int): JSONObject? = runCatching {
        val homeStat = Os.stat(paseoHome.absolutePath)
        if (homeStat.st_uid != Process.myUid() || homeStat.st_mode and 0x3f != 0) return null
        val lockFile = File(paseoHome, "paseo.pid")
        val lockStat = Os.stat(lockFile.absolutePath)
        if (lockStat.st_uid != Process.myUid() || lockStat.st_mode and 0x3f != 0) return null

        val lock = JSONObject(lockFile.readText())
        val pid = lock.optInt("pid", -1)
        if (pid != expectedPid || pid <= 1 || lock.optInt("uid", -1) != Process.myUid()) return null
        if (lock.optString("hostname").isBlank() || lock.optString("listen").isBlank()) return null
        val startedAt = lock.optString("startedAt").takeIf(String::isNotBlank) ?: return null
        val proc = File("/proc/$pid")
        if (!proc.isDirectory || Os.stat(proc.absolutePath).st_uid != Process.myUid()) return null
        val title = readProcessTitle(proc) ?: return null
        if (title != "Paseo Supervisor" && !title.contains("paseo", ignoreCase = true) && !title.contains("node", ignoreCase = true)) {
            return null
        }
        val processHome = readProcessEnvironment(proc, "PASEO_HOME")
        if (processHome != null && !samePath(File(processHome), paseoHome)) return null

        val lockBoot = lock.optString("bootId")
        val currentBoot = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull()
        val currentBootMatches = if (lockBoot.isNotBlank() && currentBoot != null) {
            lockBoot == currentBoot
        } else {
            val startedAtMs = runCatching { Instant.parse(startedAt).toEpochMilli() }.getOrNull() ?: return null
            startedAtMs >= System.currentTimeMillis() - SystemClock.elapsedRealtime() - 5_000L
        }
        if (!currentBootMatches) return null
        lock
    }.getOrNull()

    private fun candidateHomeDirs(): List<File> = buildList {
        add(File(androidHome, ".paseo-android"))
        add(teamHome)
        System.getenv("PASEO_HOME")?.takeIf(String::isNotBlank)?.let { add(File(it)) }
        add(File(androidHome, ".paseo"))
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
        val installed = sequenceOf(
            File(androidHome, ".local/bin/paseo"),
            File(LocalEnvironmentManager.getBinDir(context), "paseo"),
            File(LocalEnvironmentManager.getPrefixDir(context), "bin/paseo")
        ).firstOrNull { it.isFile }
        if (installed != null) return installed
        val checkoutCli = File(androidHome, "projects/paseo/packages/cli")
        return File(checkoutCli, "bin/paseo").takeIf {
            it.isFile && File(checkoutCli, "dist/index.js").isFile
        }
    }

    private suspend fun startOfficialInstallation(paseoHome: File): RunningDaemon {
        if (wasExplicitlyStopped(paseoHome))
            error("Paseo Daemon 已由用户停止；请在终端手动重新启动 paseo daemon start")
        if (!LocalEnvironmentManager.isTermuxInstalled(context)) error("AntiGem 终端环境尚未安装")
        if (File(paseoHome, "config.json").isFile) {
            configuredTarget(readConfig(paseoHome))
        }
        val homeArgument = shellQuote(paseoHome.absolutePath)
        val cli = findPaseoCli()
            ?: error("未找到 Paseo CLI，请按 Paseo 的 Android 安装说明安装兼容的运行时。")
        val command = "PASEO_HOME=$homeArgument node ${shellQuote(cli.absolutePath)} daemon start --home $homeArgument --timeout 90"
        val result = LocalEnvironmentManager.executeCommandLive(context, command) { }
        if (result.exitCode != 0) {
            val detail = result.output.lineSequence().lastOrNull { it.isNotBlank() }
            error(detail ?: "Paseo Daemon 启动失败")
        }
        val lockWaitStarted = SystemClock.elapsedRealtime()
        return waitForDaemon(paseoHome).also {
            Log.i("PaseoStartup", "Daemon CLI ready in ${result.durationMs} ms; process lock verified in ${SystemClock.elapsedRealtime() - lockWaitStarted} ms")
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

    private fun readProcessTitle(proc: File): String? = runCatching {
        File(proc, "cmdline").readBytes().toString(Charsets.UTF_8).trim('\u0000', ' ')
    }.getOrNull()

    private fun readProcessEnvironment(proc: File, name: String): String? = runCatching {
        File(proc, "environ").readBytes().toString(Charsets.UTF_8).split('\u0000')
            .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf(String::isNotBlank)
    }.getOrNull()

    private fun canonicalAppPath(file: File): String {
        val raw = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val pkg = context.applicationContext.packageName
        return raw.replaceFirst("/data/user/0/$pkg", "/data/data/$pkg")
    }

    private fun isInsideAndroidHome(path: File): Boolean {
        val parent = canonicalAppPath(androidHome)
        val child = canonicalAppPath(path)
        return child.startsWith("$parent${File.separator}")
    }

    private fun samePath(left: File, right: File): Boolean =
        canonicalAppPath(left) == canonicalAppPath(right)

    private fun sameInstance(left: JSONObject, right: JSONObject): Boolean =
        left.optInt("pid") == right.optInt("pid") && left.optString("startedAt") == right.optString("startedAt")

    private companion object {
        val startupMutex = Mutex()
    }

    private fun normalizeTarget(value: String) = value.replace("localhost", "127.0.0.1")
    private fun shellQuote(value: String) = "'${value.replace("'", "'\\''")}'"
}
