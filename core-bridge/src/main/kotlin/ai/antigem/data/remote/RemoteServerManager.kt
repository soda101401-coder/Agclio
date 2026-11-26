package ai.antigem.data.remote

import android.content.Context
import android.util.Log
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.ssh.SshSessionFactory
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Remote mode: the IDE bridge and the agents run on a server (VPS) and the app manages them over SSH.
 *
 * One long-lived SSH connection ("control session") is kept open and re-opened when it drops. Over it the app
 *  - checks that the bridge binary is on the server (the user copies it there; the app never uploads it),
 *  - starts/stops/restarts the bridge inside a tmux session (it survives the SSH connection),
 *  - reads the bridge log,
 *  - opens reverse port forwards so the agents on the server can reach the MCP servers that live in this app
 *    (browser, Android, notes, ...): `127.0.0.1:<port>` on the server is the phone's MCP server.
 *
 * It reports through [LocalServerManager.status] so every existing status badge and button keeps working.
 */
object RemoteServerManager {

    private const val TAG = "RemoteServerManager"
    private const val TMUX_SESSION = "antigem-bridge"

    data class SshState(val connected: Boolean, val message: String)

    private val _ssh = MutableStateFlow(SshState(false, "未连接"))
    val sshState: StateFlow<SshState> = _ssh.asStateFlow()

    /** What the manager is doing right now ("Uploading bridge 45%"). Empty when idle. */
    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    private val _tunnels = MutableStateFlow<List<String>>(emptyList())
    val tunnels: StateFlow<List<String>> = _tunnels.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opLock = Mutex()
    private val connectLock = Mutex()

    @Volatile private var control: Session? = null
    private var supervisor: Job? = null
    @Volatile private var appContext: Context? = null

    val isRemote: Boolean get() = AuthPreferences.currentRemoteMode

    // ---------------------------------------------------------------------------------------------------------
    // SSH control session
    // ---------------------------------------------------------------------------------------------------------

    private data class Target(val host: String, val port: Int, val user: String, val pass: String)

    private suspend fun target(context: Context): Target? {
        val prefs = AuthPreferences.getInstance(context)
        val host = prefs.termuxSshHost.firstOrNull().orEmpty().trim()
        val port = prefs.termuxSshPort.firstOrNull() ?: 22
        val user = prefs.termuxSshUser.firstOrNull().orEmpty().trim()
        val pass = prefs.termuxSshPass.firstOrNull().orEmpty()
        if (host.isBlank() || user.isBlank()) return null
        if (pass.isBlank() && !SshSessionFactory.looksLikePrivateKey(AuthPreferences.currentSshPrivateKey)) return null
        return Target(host, port, user, pass)
    }

    /** Keeps the SSH control session (and the port forwards on it) alive for as long as Remote mode is on. */
    fun ensureSupervisor(context: Context) {
        appContext = context.applicationContext
        if (!isRemote) return
        if (supervisor?.isActive == true) return
        supervisor = scope.launch {
            var backoff = 3_000L
            var tick = 0
            while (isActive && isRemote) {
                val s = control
                if (s != null && s.isConnected) {
                    appContext?.let { ctx -> runCatching { AdbTunnel.sync(ctx, s) } }
                    if (++tick % 3 == 0) runCatching { reconcileStatus() }
                    delay(4_000)
                    backoff = 3_000L
                    continue
                }
                try {
                    connectControl()
                    backoff = 3_000L
                } catch (e: Exception) {
                    _ssh.value = SshState(false, friendly(e))
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    private var downStrikes = 0

    /** Keeps the shown status true: a bridge that died shows an error, one that is up (started elsewhere) shows running. */
    private suspend fun reconcileStatus() {
        if (pendingOps.isNotEmpty() || opLock.isLocked) return
        val st = LocalServerManager.status.value
        if (st is LocalServerStatus.Starting || st is LocalServerStatus.Stopping) return
        if (bridgeReachable()) {
            downStrikes = 0
            if (st !is LocalServerStatus.Running) LocalServerManager.publishRemoteStatus(LocalServerStatus.Running())
        } else if (st is LocalServerStatus.Running && ++downStrikes >= 2) {
            downStrikes = 0
            LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(
                "应用无法连接 ${AuthPreferences.currentBridgeHttpUrl} 上的桥接。它可能已停止，或者网络断了。点「启动」检查。"
            ))
        }
    }

    // the supervisor and a start/stop request can both ask for the connection: open it only once
    private suspend fun connectControl(): Session = connectLock.withLock { withContext(Dispatchers.IO) {
        val ctx = appContext ?: throw IllegalStateException("应用尚未就绪")
        control?.takeIf { it.isConnected }?.let { return@withContext it }
        val t = target(ctx) ?: throw IllegalStateException("请在 设置 › 服务器 里填写 SSH 主机、用户名，以及密码或密钥")
        _ssh.value = SshState(false, "正在连接 ${t.user}@${t.host}:${t.port}…")
        val s = SshSessionFactory.open(t.host, t.port, t.user, t.pass, connectTimeoutMs = 12_000, keepAliveMs = 20_000)
        control = s
        _ssh.value = SshState(true, "已连接 ${t.user}@${t.host}")
        AdbTunnel.onNewSession()
        syncTunnels(s)
        s
    } }

    /** The live control session, or null. */
    fun controlSession(): Session? = control?.takeIf { it.isConnected }

    private suspend fun session(): Session = control?.takeIf { it.isConnected } ?: connectControl()

    fun disconnect() {
        supervisor?.cancel()
        supervisor = null
        try { control?.disconnect() } catch (_: Exception) {}
        control = null
        _tunnels.value = emptyList()
        _ssh.value = SshState(false, "未连接")
    }

    fun friendly(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            m.contains("Auth fail", true) || m.contains("Auth cancel", true) ->
                "SSH 登录失败。请检查用户名和密码，或私钥。"
            m.contains("HostKey has been changed", true) || m.contains("reject HostKey", true) ->
                "服务器的 SSH 主机密钥变了。如果你重装过服务器，请在 设置 › 服务器 里点「忘记主机密钥」。"
            m.contains("timeout", true) || m.contains("timed out", true) ->
                "SSH 连接超时。请检查主机、SSH 端口和防火墙。"
            m.contains("refused", true) -> "SSH 连接被拒绝。那个端口上的 sshd 在运行吗？"
            m.contains("UnknownHost", true) || m.contains("unresolved", true) -> "找不到这个主机名。"
            m.contains("invalid privatekey", true) || m.contains("passphrase", true) ->
                "无法读取 SSH 私钥（格式不对或口令错误）。"
            else -> m.ifBlank { e.javaClass.simpleName }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Reverse port forwards: the agents on the server reach the MCP servers inside this app
    // ---------------------------------------------------------------------------------------------------------

    // local forwards opened for the SSH-tunnel mode and the user's own list: phone port -> server port, per session
    private val ownedLocal = mutableMapOf<Int, Int>()
    private var ownedSession: Session? = null

    /**
     * Phone 127.0.0.1:<local> -> server 127.0.0.1:<server> for the bridge and the hub (SSH-tunnel mode) and every enabled
     * user forward. A forward that already runs is left alone, so open connections through it are not cut.
     */
    private fun syncLocalForwards(s: Session, active: MutableList<String>) {
        if (ownedSession !== s) { ownedLocal.clear(); ownedSession = s }
        val wanted = linkedMapOf<Int, Pair<Int, String>>()
        if (AuthPreferences.currentRemoteTunnel) {
            val p = appContext?.let { plan(it) }
            val bp = p?.bridgePort ?: ai.antigem.data.preferences.AppBuildConfig.bridgePort
            val hp = p?.hubPort ?: ai.antigem.data.preferences.AppBuildConfig.hubPort
            wanted[bp] = bp to "桥接"
            wanted[hp] = hp to "中枢"
        }
        appContext?.let { ctx ->
            AuthPreferences.getInstance(ctx).getPortForwardsSync().filter { it.enabled }.forEach { f ->
                if (f.localPort !in wanted) wanted[f.localPort] = f.serverPort to f.name.ifBlank { "转发" }
            }
        }
        // close what is no longer wanted (or now points at another server port)
        ownedLocal.entries.toList().forEach { (lp, rp) ->
            if (wanted[lp]?.first != rp) {
                try { s.delPortForwardingL("127.0.0.1", lp) } catch (_: Exception) {}
                ownedLocal.remove(lp)
            }
        }
        wanted.forEach { (lp, v) ->
            val (rp, label) = v
            if (ownedLocal[lp] == rp) {
                active += "手机 127.0.0.1:$lp → 服务器 :$rp（$label）"
                return@forEach
            }
            try {
                s.setPortForwardingL("127.0.0.1", lp, "127.0.0.1", rp)
                ownedLocal[lp] = rp
                active += "手机 127.0.0.1:$lp → 服务器 :$rp（$label）"
            } catch (e: Exception) {
                Log.w(TAG, "Local forward $lp -> $rp failed: ${e.message}")
                active += "$label：手机端口 $lp 未转发（${e.message?.take(60)}）"
            }
        }
    }

    @Synchronized
    private fun syncTunnels(s: Session) {
        val active = mutableListOf<String>()
        syncLocalForwards(s, active)

        // reverse: the agents/plugin host on the server reach the phone's MCP server (browser, Android, notes ...)
        val remotePort = DataUiBridge.localBridgeDefaultPort()
        val localPort = DataUiBridge.localBridgeBoundPort()
        try { s.delPortForwardingR("127.0.0.1", remotePort) } catch (_: Exception) {}
        try {
            s.setPortForwardingR("127.0.0.1", remotePort, "127.0.0.1", localPort)
            active += "服务器 127.0.0.1:$remotePort → 手机 :$localPort（手机工具）"
        } catch (e: Exception) {
            Log.w(TAG, "Reverse forward $remotePort failed: ${e.message}")
            active += "端口 $remotePort 未转发（${e.message?.take(60)}）"
        }

        // local: the app talks to the browser-plugin host that runs on the server
        val hostPort = DataUiBridge.extensionHostPort()
        try { s.delPortForwardingL("127.0.0.1", hostPort) } catch (_: Exception) {}
        try {
            s.setPortForwardingL("127.0.0.1", hostPort, "127.0.0.1", hostPort)
            active += "手机 127.0.0.1:$hostPort → 服务器 :$hostPort（插件宿主）"
        } catch (e: Exception) {
            Log.w(TAG, "Local forward $hostPort failed: ${e.message}")
            active += "插件宿主端口 $hostPort 未转发（${e.message?.take(60)}）"
        }
        _tunnels.value = active
    }

    /** Re-opens the forwards, e.g. after the phone's MCP server rebound to another port. */
    fun resyncTunnels() {
        val s = control ?: return
        if (s.isConnected) scope.launch { syncTunnels(s) }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Remote commands
    // ---------------------------------------------------------------------------------------------------------

    internal fun q(text: String) = "'" + text.replace("'", "'\\''") + "'"

    fun exec(s: Session, command: String, timeoutMs: Long = 30_000): Pair<Int, String> {
        val channel = s.openChannel("exec") as ChannelExec
        channel.setCommand("sh -c ${q(command)} 2>&1")
        val input = channel.inputStream
        channel.connect(10_000)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (true) {
                while (input.available() > 0) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                if (channel.isClosed) {
                    while (input.available() > 0) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    break
                }
                if (System.currentTimeMillis() > deadline) {
                    return -1 to (out.toString(Charsets.UTF_8.name()) + "\n[timed out]").trim()
                }
                Thread.sleep(40)
            }
            return channel.exitStatus to out.toString(Charsets.UTF_8.name()).trim()
        } finally {
            channel.disconnect()
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Where and how the bridge runs on the server
    // ---------------------------------------------------------------------------------------------------------

    private data class Plan(val bridgePort: Int, val hubPort: Int, val bind: String)

    /** `1.2.3.4` or `[::1]`: an address you reach the machine itself on, with no proxy in between. */
    private fun isIpLiteral(host: String): Boolean =
        host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}")) || host.contains(':')

    /**
     * Does this address point straight at the service's own port? Yes for an IP address with a port, or a plain-http
     * host name on exactly the app's default port. Everything else (https, no port, a host name on another port such
     * as http://hub.example.com:8081) is a reverse proxy that forwards to the service on the server's loopback.
     */
    private fun isDirect(uri: java.net.URI?, defaultPort: Int): Boolean {
        if (uri == null || uri.port <= 0 || uri.scheme.equals("https", true)) return false
        return isIpLiteral(uri.host.orEmpty()) || uri.port == defaultPort
    }

    /**
     * Bridge/hub listen ports and bind address on the server. Behind a reverse proxy the services listen on the app's
     * default ports (the proxy's own port in the address, like :8081, is never used for them) and the bridge only on
     * the server's loopback; with a direct address they listen on the typed port on every interface. Settings
     * (Advanced) can override each part.
     */
    private fun plan(context: Context): Plan {
        val prefs = AuthPreferences.getInstance(context)
        val (bp, hp, bind) = prefs.getRemoteListenSync()
        val bu = runCatching { java.net.URI(AuthPreferences.currentBridgeHttpUrl) }.getOrNull()
        val hu = runCatching { java.net.URI(AuthPreferences.currentHubUrl) }.getOrNull()
        if (AuthPreferences.currentRemoteTunnel) {
            // SSH tunnel: the port in each 127.0.0.1 address is the server port, and nothing listens beyond loopback
            return Plan(
                bu?.port?.takeIf { it > 0 } ?: ai.antigem.data.preferences.AppBuildConfig.bridgePort,
                hu?.port?.takeIf { it > 0 } ?: ai.antigem.data.preferences.AppBuildConfig.hubPort,
                "127.0.0.1"
            )
        }
        val bridgeDirect = isDirect(bu, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
        val hubDirect = isDirect(hu, ai.antigem.data.preferences.AppBuildConfig.hubPort)
        val bridgePort = bp.toIntOrNull()
            ?: if (bridgeDirect) bu!!.port else ai.antigem.data.preferences.AppBuildConfig.bridgePort
        val hubPort = hp.toIntOrNull()
            ?: if (hubDirect) hu!!.port else ai.antigem.data.preferences.AppBuildConfig.hubPort
        return Plan(bridgePort, hubPort, bind.ifBlank { if (bridgeDirect) "0.0.0.0" else "127.0.0.1" })
    }

    private fun unreachableHint(): String =
        if (AuthPreferences.currentRemoteTunnel) "请检查 设置 › 服务器 里的 SSH 隧道（地址里的桥接端口必须是服务器上它监听的端口）。"
        else "请检查反向代理、防火墙和网址。"

    private suspend fun bridgeReachable(): Boolean =
        AgyBridgeService.instance.checkServerHealth(AuthPreferences.currentBridgeHttpUrl)

    private fun serverLoopbackHealthy(s: Session, port: Int): Boolean {
        val cmd = "(curl -s -m 4 -o /dev/null -w '%{http_code}' http://127.0.0.1:$port/api/health 2>/dev/null) || " +
            "(bash -c 'exec 3<>/dev/tcp/127.0.0.1/$port' >/dev/null 2>&1 && echo 200) || echo 000"
        val (_, out) = exec(s, cmd, 12_000)
        return out.trim().endsWith("200")
    }

    /** Defaults shown in Settings (and used when a field is left blank). `~` is the SSH user's home on the server. */
    const val DEFAULT_AGY_BIN = "~/.local/bin/agy"
    const val DEFAULT_CLAUDE_BIN = "~/.local/bin/claude"
    const val DEFAULT_OPENCODE_BIN = "~/.opencode/bin/opencode"
    const val DEFAULT_CODEX_BIN = "~/.local/bin/codex"
    fun defaultBridgeBin(installDir: String): String =
        "~/" + installDir.trim().trim('/').ifBlank { ".antigem" } + "/agy_ide_bridge"

    private fun effectiveBridgeBin(prefs: AuthPreferences): String =
        prefs.getRemoteBridgeBinSync().trim().ifBlank { defaultBridgeBin(prefs.getRemoteInstallDirSync()) }

    private fun effectiveAgyBin(prefs: AuthPreferences): String = prefs.getRemoteAgyBinSync().trim().ifBlank { DEFAULT_AGY_BIN }
    private fun effectiveClaudeBin(prefs: AuthPreferences): String = prefs.getRemoteClaudeBinSync().trim().ifBlank { DEFAULT_CLAUDE_BIN }
    private fun effectiveOpenCodeBin(prefs: AuthPreferences): String = prefs.getRemoteOpenCodeBinSync().trim().ifBlank { DEFAULT_OPENCODE_BIN }
    private fun effectiveCodexBin(prefs: AuthPreferences): String = prefs.getRemoteCodexBinSync().trim().ifBlank { DEFAULT_CODEX_BIN }

    private fun serverHome(s: Session): String {
        val (_, home) = exec(s, "printf %s \"\$HOME\"")
        if (home.isBlank()) throw IllegalStateException("无法读取服务器的主目录。")
        return home.trim().trimEnd('/')
    }

    private fun expandHome(path: String, home: String): String = when {
        path == "~" -> home
        path.startsWith("~/") -> home + path.substring(1)
        else -> path
    }

    /**
     * The bridge binary is never uploaded by the app: the user puts it in the server folder. Returns its absolute path
     * or throws a message that says exactly what to do.
     */
    private fun ensureBridgeBinary(context: Context, s: Session, home: String): String {
        val path = expandHome(effectiveBridgeBin(AuthPreferences.getInstance(context)), home)
        _detail.value = "正在检查服务器上的桥接…"
        val (_, state) = exec(
            s,
            "p=${q(path)}; if [ ! -e \"\$p\" ]; then echo missing; elif [ -d \"\$p\" ]; then echo dir; " +
                "elif [ ! -x \"\$p\" ]; then echo noexec; else echo ok; fi"
        )
        when (state.trim().lines().lastOrNull()) {
            "ok" -> return path
            "dir" -> throw IllegalStateException("服务器上的桥接路径是个文件夹，不是文件：$path")
            "noexec" -> throw IllegalStateException("服务器上的桥接没有执行权限。请在服务器上运行：chmod +x $path")
            else -> {
                val arch = exec(s, "uname -m").second.trim().ifBlank { "未知 CPU" }
                val build = when (arch) {
                    "x86_64", "amd64" -> "agy_ide_bridge_linux_amd64"
                    "aarch64", "arm64" -> "agy_ide_bridge_linux_arm64"
                    else -> "适用于 $arch 的 Linux 版本"
                }
                throw IllegalStateException(
                    "服务器上没有桥接程序。请你自己把 $build 复制过去命名为 $path，并加上执行权限 " +
                        "（chmod +x）。应用不会替你上传它。服务器 CPU：$arch。"
                )
            }
        }
    }

    /**
     * The path to hand to the bridge for an agent, or null to let the bridge find it itself. A missing agent must not stop
     * the bridge from starting (the app can install agy from Settings > Agents), so a path that does not exist is left
     * out; a bare name such as `claude` is always passed (the bridge looks it up in PATH).
     */
    private fun agentPathOrNull(s: Session, path: String): String? {
        if (!path.contains('/')) return path
        return if (exec(s, "test -x ${q(path)}").first == 0) path else null
    }

    /** Where the app expects the bridge binary on the server (with `~` for the home folder). */
    fun bridgeBinaryPath(context: Context): String = effectiveBridgeBin(AuthPreferences.getInstance(context))

    private fun launchScript(context: Context, bin: String, agyPath: String?, claudePath: String?, openCodePath: String? = null, codexPath: String? = null): String {
        val prefs = AuthPreferences.getInstance(context)
        val installDir = bin.substringBeforeLast('/')
        val p = plan(context)
        val tz = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        val enabledAgents = ai.antigem.data.agent.AgentPreferences.enabledSync(context)
        val claudeEnabled = ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents
        val agyEnabled = ai.antigem.domain.model.AgentKind.AGY in enabledAgents
        val core = buildString {
            append(q(bin)).append(" -f --token ").append(AuthPreferences.currentSecurityToken)
            append(" -p ").append(p.bridgePort)
            append(" --hub-port ").append(p.hubPort)
            append(" --bind ").append(q(p.bind))
            append(" --tz-offset ").append(tz)
            if (agyEnabled && agyPath != null) append(" --bin ").append(q(agyPath))
            if (claudeEnabled && claudePath != null) append(" --claude-bin ").append(q(claudePath))
            if (ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents && openCodePath != null) append(" --opencode-bin ").append(q(openCodePath))
            if (ai.antigem.domain.model.AgentKind.CODEX in enabledAgents && codexPath != null) append(" --codex-bin ").append(q(codexPath))
            append(ai.antigem.data.agent.AgentPreferences.bridgeFlags(context))
        }
        val log = "$installDir/bridge.log"
        val pathExport = "export PATH=\"\$HOME/.local/bin:\$HOME/.gemini/bin:\$HOME/.antigravity/bin:/usr/local/bin:\$PATH\"; "
        return """
            export PATH="${'$'}HOME/.local/bin:${'$'}HOME/.gemini/bin:${'$'}HOME/.antigravity/bin:/usr/local/bin:${'$'}PATH"
            mkdir -p ${q(installDir)}
            : > ${q(log)}
            cd "${'$'}HOME"
            tmux kill-session -t $TMUX_SESSION 2>/dev/null
            if command -v tmux >/dev/null 2>&1; then
              tmux new-session -d -s $TMUX_SESSION ${q(pathExport + "$core 2>&1 | tee -a ${q(log)}")}
            else
              nohup setsid $core >> ${q(log)} 2>&1 < /dev/null &
            fi
            true
        """.trimIndent()
    }

    // ---------------------------------------------------------------------------------------------------------
    // Public controls (same names LocalServerManager has, so the callers just forward here)
    // ---------------------------------------------------------------------------------------------------------

    // Operations are never cancelled half way (a cancelled SSH command keeps running on the server anyway): they run
    // one after the other, and asking for an operation that is already running or queued does nothing.
    private val pendingOps = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun submit(kind: String, block: suspend () -> Unit) {
        if (!pendingOps.add(kind)) return
        scope.launch {
            try { block() } finally { pendingOps.remove(kind) }
        }
    }

    fun autoStart(context: Context) {
        if (!isRemote) return
        ensureSupervisor(context)
        start(context, force = false)
    }

    fun start(context: Context, force: Boolean = false) {
        appContext = context.applicationContext
        ensureSupervisor(context)
        submit(if (force) "restart" else "start") { startInternal(context.applicationContext, force) }
    }

    fun stop() {
        submit("stop") { stopInternal() }
    }

    fun restart(context: Context) {
        appContext = context.applicationContext
        ensureSupervisor(context)
        submit("restart") { startInternal(context.applicationContext, force = true) }
    }

    suspend fun restartAndWait(context: Context) {
        appContext = context.applicationContext
        ensureSupervisor(context)
        startInternal(context.applicationContext, force = true)
    }

    suspend fun stopCompletely() {
        stopInternal()
    }

    /** `[a]gy_ide_bridge.* -f --token`: matches the running bridge but not the shell that runs pgrep. */
    private fun bridgePattern(context: Context): String {
        val name = effectiveBridgeBin(AuthPreferences.getInstance(context)).substringAfterLast('/').ifBlank { "agy_ide_bridge" }
        return "[" + name.first() + "]" + name.drop(1) + ".* -f --token"
    }

    private fun bridgeProcessAlive(s: Session, context: Context): Boolean =
        exec(s, "pgrep -f ${q(bridgePattern(context))} >/dev/null 2>&1 && echo yes || echo no", 8_000).second.trim().endsWith("yes")

    private fun logTail(s: Session, bin: String): String =
        runCatching { exec(s, "tail -n 12 ${q(bin.substringBeforeLast('/') + "/bridge.log")} 2>/dev/null | sed 's/\\x1b\\[[0-9;]*[A-Za-z]//g'", 8_000).second }.getOrDefault("")

    private suspend fun startInternal(context: Context, force: Boolean) = opLock.withLock {
        withContext(Dispatchers.IO) {
            LocalServerManager.publishRemoteStatus(LocalServerStatus.Starting)
            try {
                _detail.value = "正在通过 SSH 连接…"
                val s = session()
                val p = plan(context)
                val prefs = AuthPreferences.getInstance(context)

                if (!force) {
                    if (bridgeReachable()) {
                        LocalServerManager.publishRemoteStatus(LocalServerStatus.Running())
                        _detail.value = ""
                        refreshLogInternal(context, s)
                        return@withContext
                    }
                    // Running on the server but the app cannot reach it: do not kill a healthy bridge, say what is wrong
                    if (runCatching { serverLoopbackHealthy(s, p.bridgePort) }.getOrDefault(false)) {
                        _detail.value = ""
                        LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(
                            "服务器上的桥接正在运行（端口 ${p.bridgePort}），但应用连不上 " +
                                "${AuthPreferences.currentBridgeHttpUrl}。${unreachableHint()} " +
                                "（「重启」会重新启动桥接）。"
                        ))
                        refreshLogInternal(context, s)
                        return@withContext
                    }
                }

                // check everything first, so a Restart with a missing binary does not stop a working bridge
                val home = serverHome(s)
                val bin = ensureBridgeBinary(context, s, home)
                val enabledAgents = ai.antigem.data.agent.AgentPreferences.enabledSync(context)
                val agyPath = agentPathOrNull(s, expandHome(effectiveAgyBin(prefs), home))
                val claudePath = agentPathOrNull(s, expandHome(effectiveClaudeBin(prefs), home))
                val openCodePath = agentPathOrNull(s, expandHome(effectiveOpenCodeBin(prefs), home))
                val codexPath = agentPathOrNull(s, expandHome(effectiveCodexBin(prefs), home))

                // Never launch over an old copy: graceful on a restart, only leftovers on a plain start
                _detail.value = if (force) "正在停止旧桥接…" else "正在启动桥接…"
                stopServerProcesses(s, context, graceful = force)

                _detail.value = "正在启动桥接…"
                val (code, out) = exec(s, launchScript(context, bin, agyPath, claudePath, openCodePath, codexPath), 30_000)
                if (code != 0) throw IllegalStateException("无法启动桥接：$out")

                _detail.value = "正在等待桥接…"
                var up = false
                var died = false
                for (i in 0 until 80) {
                    if (bridgeReachable()) { up = true; break }
                    // after a few seconds, stop waiting if the process is gone: it crashed, no need to wait 40 s
                    if (i >= 6 && i % 4 == 2 && !bridgeProcessAlive(s, context)) { died = true; break }
                    delay(500)
                }
                if (up) {
                    LocalServerManager.publishRemoteStatus(LocalServerStatus.Running())
                    syncTunnels(s)
                } else {
                    val onLoopback = runCatching { serverLoopbackHealthy(s, p.bridgePort) }.getOrDefault(false)
                    val msg = when {
                        onLoopback ->
                            "服务器上的桥接正在运行（端口 ${p.bridgePort}），但应用连不上 " +
                                "${AuthPreferences.currentBridgeHttpUrl}。${unreachableHint()}"
                        else -> {
                            val tail = logTail(s, bin).trim()
                            (if (died) "桥接在服务器上启动后马上就停止了。" else "桥接没能在服务器上及时启动。") +
                                if (tail.isNotBlank()) "\n最后的日志：\n$tail" else " 请查看服务器日志。"
                        }
                    }
                    LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(msg))
                }
                _detail.value = ""
                refreshLogInternal(context, s)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
                _detail.value = ""
                LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(friendly(e)))
            }
        }
    }

    private suspend fun stopInternal() = opLock.withLock {
        withContext(Dispatchers.IO) {
            LocalServerManager.publishRemoteStatus(LocalServerStatus.Stopping)
            try {
                val ctx = appContext
                // try to bring SSH back if it dropped: stopping through the tmux session is the reliable way
                val s = runCatching { session() }.getOrNull()
                if (s != null && ctx != null) {
                    stopServerProcesses(s, ctx, graceful = true)
                } else {
                    gracefulShutdownOverHttp()
                    for (i in 0 until 16) { if (!bridgeReachable()) break; delay(250) }
                }
                val stillUp = bridgeReachable() ||
                    (s != null && ctx != null && runCatching { serverLoopbackHealthy(s, plan(ctx).bridgePort) }.getOrDefault(false))
                if (stillUp) {
                    LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(
                        if (s == null) "无法停止桥接服务：SSH 未连接，且桥接服务没有接受关闭请求。"
                        else "发出停止请求后，服务器上的桥接仍在运行。"
                    ))
                } else {
                    AgyBridgeService.instance.notifyLocalStopped()
                    LocalServerManager.publishRemoteStatus(LocalServerStatus.Stopped(exitCode = 0))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "stop failed", e)
                LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(friendly(e)))
            }
        }
    }

    private suspend fun gracefulShutdownOverHttp(): Boolean = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("${AuthPreferences.currentBridgeHttpUrl.trimEnd('/')}/api/shutdown")
                .post("{}".toRequestBody(null))
                .build()
            AgyBridgeService.instance.fastClient.newCall(req).execute().close()
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Graceful HTTP shutdown first (the bridge stops its agents cleanly), then the tmux session and leftovers. */
    private suspend fun stopServerProcesses(s: Session, context: Context, graceful: Boolean) {
        if (graceful) {
            gracefulShutdownOverHttp()
            for (i in 0 until 16) {
                if (!bridgeReachable()) break
                delay(250)
            }
        }
        extensionHostReady = false // the plugin host session is killed below too
        val pat = q(bridgePattern(context))
        // The bracket in [a] keeps these patterns from matching the shell that runs them.
        exec(
            s,
            "tmux kill-session -t $TMUX_SESSION 2>/dev/null; tmux kill-session -t $EXT_TMUX 2>/dev/null; " +
                "pids=\$(pgrep -f $pat); " +
                "if [ -n \"\$pids\" ]; then kill \$pids 2>/dev/null; sleep 1; " +
                "pids=\$(pgrep -f $pat); [ -n \"\$pids\" ] && kill -9 \$pids 2>/dev/null; fi; true",
            20_000
        )
        // an agent hub the bridge could not stop itself (only when it is still bound to the port)
        val hubPort = plan(context).hubPort
        exec(s, "pids=\$(pgrep -f '[a]gy --hub-port=$hubPort'); [ -n \"\$pids\" ] && kill \$pids 2>/dev/null; true", 10_000)
    }

    /** Ends a tmux session on the server (the one a finished Run configuration lived in). */
    fun killTmuxSession(name: String) {
        if (!name.matches(Regex("[A-Za-z0-9_-]+"))) return
        scope.launch {
            val s = control?.takeIf { it.isConnected } ?: return@launch
            runCatching { exec(s, "tmux kill-session -t $name 2>/dev/null; true", 10_000) }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Browser-plugin host (Node.js) on the server
    // ---------------------------------------------------------------------------------------------------------

    private const val EXT_TMUX = "antigem-exthost"
    private val extLock = Mutex()

    /** True once the plugin host answers on the server. */
    @Volatile
    var extensionHostReady: Boolean = false
        private set

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Writes a small file on the server: over SFTP, or `cat > file` when sshd has no SFTP subsystem. */
    private fun uploadBytes(s: Session, bytes: ByteArray, remotePath: String) {
        try {
            val sftp = s.openChannel("sftp") as ChannelSftp
            sftp.connect(15_000)
            try { sftp.put(java.io.ByteArrayInputStream(bytes), remotePath, ChannelSftp.OVERWRITE) } finally { sftp.disconnect() }
        } catch (e: Exception) {
            val ch = s.openChannel("exec") as ChannelExec
            ch.setCommand("cat > ${q(remotePath)}")
            val out = ch.outputStream
            ch.connect(15_000)
            try {
                out.write(bytes); out.flush(); out.close()
                var waited = 0
                while (!ch.isClosed && waited < 20_000) { Thread.sleep(50); waited += 50 }
            } finally {
                ch.disconnect()
            }
        }
    }

    private fun extensionHostHealthy(s: Session, node: String, port: Int, deviceId: String): Boolean {
        val script = "fetch('http://127.0.0.1:$port/health',{method:'POST',headers:{'x-device-id':'$deviceId','content-type':'application/json'},body:'{}'})" +
            ".then(r=>r.text()).then(t=>console.log(t)).catch(()=>{})"
        val (_, out) = exec(s, "${q(node)} -e ${q(script)}", 10_000)
        return out.replace(" ", "").contains("\"ready\":true")
    }

    /**
     * Browser plugins (the Node.js "extension host") run on the server, next to the plugin folders the bridge manages
     * there. This installs the runtime (only Node's built-in modules), starts it in tmux and leaves the app talking to
     * it through the local forward; the host reaches the phone's browser/MCP server through the reverse tunnel.
     * Throws a readable message when Node.js is missing on the server.
     */
    suspend fun ensureExtensionHost(context: Context) = extLock.withLock { withContext(Dispatchers.IO) {
        extensionHostReady = false
        appContext = context.applicationContext
        val hostPort = DataUiBridge.extensionHostPort()
        val mcpPort = DataUiBridge.localBridgeDefaultPort()
        val deviceId = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()
        val s = session()

        // Node.js: PATH of a non-interactive SSH login is short, so look in the usual places too
        val findNode = "c=\$(command -v node 2>/dev/null); [ -x \"\$c\" ] && { echo \"\$c\"; exit 0; }; " +
            "for c in \"\$HOME/.local/bin/node\" /usr/local/bin/node /usr/bin/node; do [ -x \"\$c\" ] && { echo \"\$c\"; exit 0; }; done; " +
            "for c in \"\$HOME\"/.nvm/versions/node/*/bin/node; do [ -x \"\$c\" ] && last=\"\$c\"; done; [ -n \"\$last\" ] && echo \"\$last\"; true"
        val node = exec(s, findNode, 15_000).second.lines().lastOrNull { it.startsWith("/") }?.trim()
            ?: throw IllegalStateException(
                "服务器上没有安装 Node.js。浏览器插件需要那里有 Node.js 18 或更新版本" +
                    "（例如：sudo apt install nodejs，或给这个 SSH 用户用 nvm 安装）。"
            )
        val version = exec(s, "${q(node)} --version", 10_000).second.trim()
        val major = version.removePrefix("v").substringBefore('.').toIntOrNull() ?: 0
        if (major < 18) throw IllegalStateException("服务器上的 Node.js $version 对浏览器插件来说太旧了（需要 18 或更新版本）。")

        val home = exec(s, "printf %s \"\$HOME\"").second.trim()
        if (home.isBlank()) throw IllegalStateException("无法读取服务器的主目录。")
        val base = "$home/.antigem"
        val runtimeDir = "$base/browser-runtime"
        val rootDir = "$base/browser-extensions"
        exec(s, "mkdir -p ${q(runtimeDir)} ${q(rootDir)}")

        // runtime files: upload what differs
        _detail.value = "正在安装浏览器插件宿主…"
        val remoteHashes = exec(s, "cd ${q(runtimeDir)} 2>/dev/null && sha256sum *.mjs 2>/dev/null").second.lines()
            .mapNotNull { l -> l.trim().split(Regex("\\s+")).takeIf { it.size >= 2 }?.let { it[1].removePrefix("*") to it[0] } }.toMap()
        var changed = false
        for (name in context.assets.list("browser-runtime").orEmpty().filter { it.endsWith(".mjs") }) {
            val bytes = context.assets.open("browser-runtime/$name").use { it.readBytes() }
            if (remoteHashes[name] != sha256Hex(bytes)) {
                uploadBytes(s, bytes, "$runtimeDir/$name")
                changed = true
            }
        }

        if (!changed && extensionHostHealthy(s, node, hostPort, deviceId)) {
            _detail.value = ""
            syncTunnels(s)
            extensionHostReady = true
            return@withContext
        }

        // plugin folders that exist now (the bridge puts installs in ~/extensions)
        val roots = exec(
            s,
            "for d in \"\$HOME/extensions\" \"\$HOME/projects/antiGem/extensions\" \"\$HOME/.antigem/extensions\"; do [ -d \"\$d\" ] && echo \"\$d\"; done; true"
        ).second.lines().filter { it.startsWith("/") }
        val log = "$base/extension-host.log"
        val core = buildString {
            append(q(node)).append(" --experimental-vm-modules ").append(q("$runtimeDir/extension-host.mjs"))
            append(" --serve --port ").append(hostPort)
            append(" --root ").append(q(rootDir))
            roots.forEach { append(" --extra-root ").append(q(it)) }
            append(" --device-id ").append(q(deviceId))
            append(" --bridge-url http://127.0.0.1:").append(mcpPort)
        }
        _detail.value = "正在启动浏览器插件宿主…"
        val launch = """
            tmux kill-session -t $EXT_TMUX 2>/dev/null
            pids=${'$'}(pgrep -f '[e]xtension-host.mjs --serve --port $hostPort'); [ -n "${'$'}pids" ] && kill ${'$'}pids 2>/dev/null
            [ "${'$'}(wc -c < ${q(log)} 2>/dev/null || echo 0)" -gt 2000000 ] && : > ${q(log)}
            cd "${'$'}HOME"
            if command -v tmux >/dev/null 2>&1; then
              tmux new-session -d -s $EXT_TMUX ${q("$core 2>&1 | tee -a ${q(log)}")}
            else
              nohup setsid $core >> ${q(log)} 2>&1 < /dev/null &
            fi
            true
        """.trimIndent()
        val (code, out) = exec(s, launch, 20_000)
        if (code != 0) throw IllegalStateException("无法启动浏览器插件宿主：$out")

        var up = false
        for (i in 0 until 60) {
            if (extensionHostHealthy(s, node, hostPort, deviceId)) { up = true; break }
            delay(500)
        }
        _detail.value = ""
        if (!up) {
            val tail = exec(s, "tail -n 12 ${q(log)} 2>/dev/null", 8_000).second
            throw IllegalStateException("浏览器插件宿主没能在服务器上启动。" + if (tail.isNotBlank()) "\n$tail" else "")
        }
        syncTunnels(s)
        extensionHostReady = true
    } }

    // ---------------------------------------------------------------------------------------------------------
    // Log
    // ---------------------------------------------------------------------------------------------------------

    fun refreshLog(context: Context) {
        scope.launch {
            val s = control?.takeIf { it.isConnected } ?: return@launch
            refreshLogInternal(context, s)
        }
    }

    private fun refreshLogInternal(context: Context, s: Session) {
        try {
            val prefs = AuthPreferences.getInstance(context)
            val dir = effectiveBridgeBin(prefs).substringBeforeLast('/').replaceFirst("~", "\$HOME")
            val (_, out) = exec(s, "tail -n 300 \"$dir/bridge.log\" 2>/dev/null | sed 's/\\x1b\\[[0-9;]*[A-Za-z]//g'", 10_000)
            _log.value = out
        } catch (e: Exception) {
            _log.value = "无法读取服务器日志：${e.message}"
        }
    }

    /** One-shot checks for the Settings "Test" buttons (works before the server is started). */
    suspend fun testSsh(host: String, port: Int, user: String, pass: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val s = SshSessionFactory.open(host, port, user, pass, connectTimeoutMs = 10_000)
            try {
                val (_, out) = exec(s, "uname -srm; id -un; command -v tmux >/dev/null && echo 'tmux: yes' || echo 'tmux: no'", 10_000)
                Result.success(out)
            } finally {
                s.disconnect()
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException(friendly(e), e))
        }
    }
}
