package com.agclio.data.remote

import android.content.Context
import android.util.Log
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.preferences.SshConnectionSettings
import com.agclio.domain.model.AgentKind
import com.agclio.data.ssh.SshSessionFactory
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Remote mode: the IDE bridge and the agents run on a server (VPS) and the app manages them over SSH.
 *
 * One long-lived SSH connection ("control session") is kept open and re-opened when it drops. Over it the app
 *  - checks that the bridge binary is on the server (the user copies it there; the app never uploads it),
 *  - starts/stops/restarts the bridge inside a tmux session (it survives the SSH connection),
 *  - reads the bridge log,
 *  - opens reverse port forwards so the agents on the server can reach the MCP servers that live in this app
 *    (terminal, Android, notes, theme): `127.0.0.1:<port>` on the server is the phone's MCP server.
 *
 * It reports through [LocalServerManager.status] so every existing status badge and button keeps working.
 */
object RemoteServerManager {

    private const val TAG = "RemoteServerManager"
    private const val RUST_TMUX_SESSION = "agclio-rust-bridge"

    data class SshState(val connected: Boolean, val message: String)

    private val _ssh = MutableStateFlow(SshState(false, "未连接"))
    val sshState: StateFlow<SshState> = _ssh.asStateFlow()

    /** What the manager is doing right now ("Uploading bridge 45%"). Empty when idle. */
    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    data class LocalForwardStatus(val serverPort: Int, val opened: Boolean)

    private val _localForwards = MutableStateFlow<Map<Int, LocalForwardStatus>>(emptyMap())
    val localForwards: StateFlow<Map<Int, LocalForwardStatus>> = _localForwards.asStateFlow()

    private val _tunnels = MutableStateFlow<List<String>>(emptyList())
    val tunnels: StateFlow<List<String>> = _tunnels.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opLock = Mutex()
    private val connectLock = Mutex()

    @Volatile private var control: Session? = null
    private var supervisor: Job? = null
    @Volatile private var appContext: Context? = null

    val isRemote: Boolean get() = AuthPreferences.currentRemoteMode

    fun initContext(context: Context) {
        appContext = context.applicationContext
    }

    // ---------------------------------------------------------------------------------------------------------
    // SSH control session
    // ---------------------------------------------------------------------------------------------------------

    private suspend fun target(context: Context): SshConnectionSettings? {
        val settings = AuthPreferences.getInstance(context).sshSettings.firstOrNull() ?: return null
        val host = settings.host.trim()
        val user = settings.user.trim()
        if (host.isBlank() || user.isBlank()) return null
        if (settings.password.isBlank() && !SshSessionFactory.looksLikePrivateKey(AuthPreferences.currentSshPrivateKey)) return null
        return settings.copy(host = host, user = user)
    }

    /** Keeps the SSH control session (and the port forwards on it) alive for as long as Remote mode is on. */
    fun ensureSupervisor(context: Context) {
        appContext = context.applicationContext
        if (!isRemote) return
        if (supervisor?.isActive == true) return
        supervisor = scope.launch {
            var attempt = 0
            var tick = 0
            while (isActive && isRemote) {
                val s = control
                if (s != null && s.isConnected) {
                    val isForeground = com.agclio.data.local.LocalAgentLifecycleSignal.window.value.foreground
                    appContext?.let { ctx -> runCatching { AdbTunnel.sync(ctx, s) } }
                    if (++tick % 3 == 0) runCatching { reconcileStatus() }
                    delay(if (isForeground) 4_000L else 30_000L)
                    attempt = 0
                    continue
                }
                try {
                    connectControl()
                    attempt = 0
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    _ssh.value = SshState(false, friendly(e))
                    if (isPermanentSshError(e)) break
                    delay(com.agclio.data.session.computeFullJitterBackoffMs(attempt++, baseMs = 3_000L, capMs = 30_000L))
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
        val ctx = appContext
        val reachable = if (ctx != null && rustSelected(ctx)) {
            val s = control?.takeIf { it.isConnected }
            s != null && runCatching { rustOwned(s, ctx) && rustAgentsReady(ctx) }.getOrDefault(false)
        } else false
        if (reachable) {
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
        val s = SshSessionFactory.open(t.host, t.port, t.user, t.password, connectTimeoutMs = 12_000, keepAliveMs = 20_000)
        s.setServerAliveCountMax(6)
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
        _localForwards.value = emptyMap()
        _tunnels.value = emptyList()
        _ssh.value = SshState(false, "未连接")
    }

    private fun isPermanentSshError(e: Throwable): Boolean {
        val m = e.message.orEmpty()
        return m.contains("Auth fail", true) ||
            m.contains("Auth cancel", true) ||
            m.contains("HostKey has been changed", true) ||
            m.contains("reject HostKey", true) ||
            m.contains("invalid privatekey", true) ||
            m.contains("passphrase", true) ||
            m.contains("请在 设置", true)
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
    private fun syncLocalForwards(s: Session, active: MutableList<String>): Map<Int, LocalForwardStatus> {
        val statuses = mutableMapOf<Int, LocalForwardStatus>()
        if (ownedSession !== s) { ownedLocal.clear(); ownedSession = s }
        val wanted = linkedMapOf<Int, Pair<Int, String>>()
        if (AuthPreferences.currentRemoteTunnel) {
            val p = appContext?.let { plan(it) }
            val bp = p?.bridgePort ?: com.agclio.data.preferences.AppBuildConfig.bridgePort
            val hp = p?.hubPort ?: com.agclio.data.preferences.AppBuildConfig.hubPort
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
                statuses[lp] = LocalForwardStatus(rp, opened = true)
                active += "手机 127.0.0.1:$lp → 服务器 :$rp（$label）"
                return@forEach
            }
            try {
                s.setPortForwardingL("127.0.0.1", lp, "127.0.0.1", rp)
                ownedLocal[lp] = rp
                statuses[lp] = LocalForwardStatus(rp, opened = true)
                active += "手机 127.0.0.1:$lp → 服务器 :$rp（$label）"
            } catch (e: Exception) {
                statuses[lp] = LocalForwardStatus(rp, opened = false)
                Log.w(TAG, "Local forward $lp -> $rp failed: ${e.message}")
                active += "$label：手机端口 $lp 未转发（${e.message?.take(60)}）"
            }
        }
        return statuses
    }

    @Synchronized
    private fun syncTunnels(s: Session) {
        val active = mutableListOf<String>()
        val localStatuses = syncLocalForwards(s, active)

        // reverse: the agents on the server reach the phone's MCP server (terminal, Android, notes, theme)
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
        if (control === s && s.isConnected) {
            _localForwards.value = localStatuses
            _tunnels.value = active
            val bridgePort = appContext?.let { plan(it).bridgePort }
            if (AuthPreferences.currentRemoteTunnel && bridgePort != null && localStatuses[bridgePort]?.opened == true) {
                com.agclio.data.local.bindRemoteRustBridgeTunnel(s, bridgePort) {
                    control === s && s.isConnected && localForwards.value[bridgePort]?.opened == true
                }
            }
        }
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

    fun exec(s: Session, command: String, timeoutMs: Long = 30_000): Pair<Int, String> =
        execWithInput(s, command, timeoutMs, null)

    private fun execWithInput(s: Session, command: String, timeoutMs: Long, stdin: ByteArray?): Pair<Int, String> {
        val channel = s.openChannel("exec") as ChannelExec
        channel.setCommand("sh -c ${q(command)} 2>&1")
        if (stdin != null) channel.setInputStream(ByteArrayInputStream(stdin))
        val input = channel.inputStream
        try {
            channel.connect(10_000)
        } catch (failure: Exception) {
            channel.disconnect()
            throw failure
        }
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
                bu?.port?.takeIf { it > 0 } ?: com.agclio.data.preferences.AppBuildConfig.bridgePort,
                hu?.port?.takeIf { it > 0 } ?: com.agclio.data.preferences.AppBuildConfig.hubPort,
                "127.0.0.1"
            )
        }
        val bridgeDirect = isDirect(bu, com.agclio.data.preferences.AppBuildConfig.bridgePort)
        val hubDirect = isDirect(hu, com.agclio.data.preferences.AppBuildConfig.hubPort)
        val bridgePort = bp.toIntOrNull()
            ?: if (bridgeDirect) bu!!.port else com.agclio.data.preferences.AppBuildConfig.bridgePort
        val hubPort = hp.toIntOrNull()
            ?: if (hubDirect) hu!!.port else com.agclio.data.preferences.AppBuildConfig.hubPort
        return Plan(bridgePort, hubPort, bind.ifBlank { if (bridgeDirect) "0.0.0.0" else "127.0.0.1" })
    }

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
        "~/" + installDir.trim().trim('/').ifBlank { ".antigem" } + "/agclio-local-bridge"

    internal fun resolveBridgeBin(configured: String, installDir: String): String =
        configured.trim().ifBlank { defaultBridgeBin(installDir) }

    private fun effectiveBridgeBin(prefs: AuthPreferences): String =
        resolveBridgeBin(prefs.getRemoteBridgeBinSync(), prefs.getRemoteInstallDirSync())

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
                val build = "Linux Rust 服务端套件（agclio-local-bridge + agclio-runtime-core，$arch；GitHub Actions: Linux server artifacts）"
                throw IllegalStateException(
                    "服务器上没有桥接程序。请你自己把 $build 复制过去命名为 $path，并加上执行权限 " +
                        "（chmod +x）。应用不会替你上传它。服务器 CPU：$arch。"
                )
            }
        }
    }

    /** Where the app expects the bridge binary on the server (with `~` for the home folder). */
    fun bridgeBinaryPath(context: Context): String = effectiveBridgeBin(AuthPreferences.getInstance(context))

    // Only Rust can be launched by the app. Explicit older server paths are
    // connection-only compatibility; they must be supervised externally.
    internal fun isRustBridgePath(path: String): Boolean =
        path.substringAfterLast('/') == "agclio-local-bridge"

    private fun rustSelected(context: Context): Boolean =
        isRustBridgePath(effectiveBridgeBin(AuthPreferences.getInstance(context)))

    private fun hasRemoteRustCapability(capability: String): Boolean =
        AuthPreferences.isRemoteEndpoint() && RustPublicServices.hasSharedBridgeCapability(capability)

    fun usesSshManagedRust(context: Context): Boolean =
        AuthPreferences.isRemoteEndpoint() && isRemote && rustSelected(context)

    fun usesManagedRustCodex(context: Context): Boolean =
        usesSshManagedRust(context) ||
            hasRemoteRustCapability("server-managed-v1") ||
            hasRemoteRustCapability(AgclioSessionClient.CAPABILITY)

    fun usesManagedRustAgy(): Boolean {
        if (!AuthPreferences.isRemoteEndpoint()) return false
        val ctx = appContext
        if (ctx != null && AgentKind.AGY !in com.agclio.data.agent.AgentPreferences.enabledSync(ctx)) {
            return false
        }
        return (ctx != null && usesSshManagedRust(ctx)) ||
            hasRemoteRustCapability("server-managed-v1")
    }

    fun usesManagedRustClaude(context: Context): Boolean =
        usesSshManagedRust(context) || hasRemoteRustCapability("claude-remote-v1")

    fun usesManagedRustClaudeComponent(context: Context): Boolean =
        usesManagedRustClaude(context) && AuthPreferences.getInstance(context)
            .getRemoteClaudeBinSync().trim().let { it.isBlank() || it == DEFAULT_CLAUDE_BIN }

    fun usesManagedRustCodexComponent(context: Context): Boolean =
        usesManagedRustCodex(context) && AuthPreferences.getInstance(context)
            .getRemoteCodexBinSync().trim().let { it.isBlank() || it == DEFAULT_CODEX_BIN }

    /** Restart the shared fixed-plan Rust service through its existing SSH owner. */
    suspend fun restartManagedRustServer(context: Context) = opLock.withLock {
        withContext(Dispatchers.IO) {
            check(AuthPreferences.isRemoteEndpoint() && isRemote && rustSelected(context)) { "当前未选择 SSH Rust 服务。" }
            appContext = context.applicationContext
            ensureSupervisor(context)
            LocalServerManager.publishRemoteStatus(LocalServerStatus.Starting)
            try {
                val s = session()
                startRustServer(context, s, force = true)
                syncTunnels(s)
                LocalServerManager.publishRemoteStatus(LocalServerStatus.Running())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(friendly(e)))
                throw e
            } finally {
                _detail.value = ""
            }
        }
    }

    private fun rustStatus(path: String = "/api/status"): org.json.JSONObject? = runCatching {
        val request = Request.Builder()
            .url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + path).get().build()
        AgyBridgeService.instance.fastClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()?.let { org.json.JSONObject(it) }
        }
    }.getOrNull()

    private fun rustPanePid(s: Session): Long? {
        val (code, output) = exec(s, "tmux display-message -p -t $RUST_TMUX_SESSION '#{pane_pid}'", 8_000)
        return if (code == 0) output.trim().toLongOrNull()?.takeIf { it > 1 } else null
    }

    private fun rustSessionExists(s: Session): Boolean {
        val (code, _) = exec(s, "tmux has-session -t $RUST_TMUX_SESSION 2>/dev/null", 8_000)
        check(code == 0 || code == 1) { "无法确认 Rust 远程服务的 tmux 状态。" }
        return code == 0
    }

    private fun rustOwned(s: Session, context: Context): Boolean {
        if (!rustSelected(context)) return false
        val pid = rustPanePid(s) ?: return false
        val status = rustStatus() ?: return false
        val caps = status.optJSONArray("capabilities") ?: return false
        return status.optString("backend") == "rust" && status.optLong("pid") == pid &&
            (0 until caps.length()).any { caps.optString(it) == "server-managed-v1" }
    }

    fun usesManagedRustOpenCode(context: Context): Boolean =
        (usesSshManagedRust(context) ||
            hasRemoteRustCapability("server-managed-v1") ||
            hasRemoteRustCapability(AgclioSessionClient.CAPABILITY)) &&
            AgentKind.OPENCODE in com.agclio.data.agent.AgentPreferences.enabledSync(context)

    fun usesManagedRustOpenCodeComponent(context: Context): Boolean =
        usesManagedRustOpenCode(context) && AuthPreferences.getInstance(context)
            .getRemoteOpenCodeBinSync().trim().let { it.isBlank() || it == DEFAULT_OPENCODE_BIN }

    private fun rustAgentsReady(context: Context): Boolean {
        val enabled = com.agclio.data.agent.AgentPreferences.enabledSync(context)
        return enabled.isNotEmpty() && enabled.all { agent ->
            if (agent == AgentKind.AGY) {
                val status = rustStatus("/api/agy/hub/status") ?: return@all false
                return@all status.optBoolean("success") && status.optString("phase") == "starting"
            }
            if (agent == AgentKind.CLAUDE) {
                val caps = rustStatus()?.optJSONArray("capabilities") ?: return@all false
                return@all (0 until caps.length()).any { caps.optString(it) == "claude-remote-v1" }
            }
            val path = when (agent) {
                AgentKind.CODEX -> "/api/codex/status"
                AgentKind.OPENCODE -> "/api/opencode/status"
                else -> return false
            }
            rustStatus(path)?.let { it.optBoolean("success") && it.optBoolean("running") } == true
        }
    }

    internal fun rustLaunchCommand(bin: String, home: String, core: String, codex: String?, tokenFile: String,
        port: Int, opencodePort: Int? = null, opencodePasswordFile: String? = null, claude: String? = null, opencode: String? = null, agy: String? = null, hubPort: Int? = null): String {
        require(port in 1..65535)
        require((opencodePort == null) == (opencodePasswordFile == null))
        require(codex != null || opencodePort != null || claude != null || opencode != null || agy != null)
        require((agy == null) == (hubPort == null))
        require(hubPort == null || (hubPort in 1..65535 && hubPort != port && hubPort != opencodePort))
        require(opencode == null || opencodePort == null)
        require(opencodePort == null || (opencodePort in 1..65535 && opencodePort != port))
        return buildString {
            append("exec ${q(bin)} --server-managed --port $port --token-file ${q(tokenFile)} --home-dir ${q(home)}")
            if (codex != null) append(" --codex-stdio ${q(core)} ${q(codex)}")
            if (claude != null) append(" --claude-stdio ${q(core)} ${q(claude)}")
            if (agy != null) append(" --agy-hub ${q(core)} ${q(agy)} $hubPort")
            if (opencode != null) append(" --opencode-stdio ${q(core)} ${q(opencode)}")
            if (opencodePort != null) append(" --opencode-port $opencodePort --opencode-password-file ${q(checkNotNull(opencodePasswordFile))}")
        }
    }

    private suspend fun stopRustServer(s: Session, context: Context) {
        if (!rustSessionExists(s)) {
            check(!serverLoopbackHealthy(s, plan(context).bridgePort)) {
                "端口上仍有服务，但不属于应用管理的 Rust tmux 会话；请在服务器上确认。"
            }
            return
        }
        check(rustOwned(s, context)) { "无法确认 Rust 远程进程身份或认证，未停止任何进程。" }
        val request = Request.Builder()
            .url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/shutdown")
            .post("{}".toRequestBody(null)).build()
        val accepted = AgyBridgeService.instance.fastClient.newCall(request).execute().use { response ->
            response.isSuccessful && response.body?.string()?.let { org.json.JSONObject(it).optBoolean("success") } == true
        }
        check(accepted) { "Rust 远程服务没有接受关闭请求。" }
        repeat(30) {
            if (!rustSessionExists(s) && !serverLoopbackHealthy(s, plan(context).bridgePort)) return
            delay(500)
        }
        error("Rust 远程服务退出尚未确认；未强制结束其他进程。")
    }

    /** Publish the token through SSH stdin, never in argv or logs. Refuse conflicting credentials. */
    internal fun rustTokenInstallCommand(tokenPath: String): String {
        require(tokenPath.startsWith("/") && !tokenPath.endsWith("/"))
        return "set -eu; umask 077; token=${q(tokenPath)}; " +
            "dir=\$(dirname -- \"\$token\"); test -d \"\$dir\"; " +
            "stage=\$(mktemp \"\$dir/.bridge-token.XXXXXXXX\"); " +
            "trap 'rm -f -- \"\$stage\"' EXIT; " +
            "cat > \"\$stage\"; test \"\$(wc -c < \"\$stage\")\" -eq 12; chmod 600 \"\$stage\"; " +
            "if [ ! -e \"\$token\" ] && [ ! -L \"\$token\" ]; then " +
            "ln -T -- \"\$stage\" \"\$token\"; fi; " +
            "test -f \"\$token\" && test ! -L \"\$token\" && " +
            "test \"\$(stat -c %a -- \"\$token\")\" = 600 && " +
            "test \"\$(stat -c %u -- \"\$token\")\" = \"\$(id -u)\" && " +
            "cmp -s -- \"\$stage\" \"\$token\""
    }

    private fun prepareRustToken(s: Session, tokenPath: String) {
        val secret = AuthPreferences.currentSecurityToken
        check(secret.matches(Regex("[A-Za-z0-9]{12}"))) { "应用安全令牌无效。" }
        val bytes = secret.toByteArray(Charsets.US_ASCII)
        try {
            val (code, _) = execWithInput(s, rustTokenInstallCommand(tokenPath), 10_000, bytes)
            check(code == 0) { "无法安全初始化远程 bridge.token，或现有令牌与应用不一致。请检查服务器私有令牌文件。" }
        } finally { bytes.fill(0) }
    }

    private suspend fun startRustServer(context: Context, s: Session, force: Boolean) {
        val p = plan(context)
        check(p.bind == "127.0.0.1") { "Rust 远程服务仅支持 SSH 隧道或回环反向代理。" }
        val enabled = com.agclio.data.agent.AgentPreferences.enabledSync(context)
        check(enabled.isNotEmpty() && enabled.all { it == AgentKind.CODEX || it == AgentKind.OPENCODE || it == AgentKind.CLAUDE || it == AgentKind.AGY }) {
            "Rust 远程模式当前支持 Codex、Claude Code、OpenCode v2 和 AGY Hub；其他 Agent 尚未迁移。"
        }
        check(exec(s, "command -v tmux >/dev/null && command -v curl >/dev/null").first == 0) {
            "Rust 远程服务需要服务器安装 tmux 和 curl。"
        }
        val home = serverHome(s)
        val bin = ensureBridgeBinary(context, s, home)
        check(bin.startsWith('/')) { "Rust 桥接路径必须是绝对路径或 ~/ 路径。" }
        val dir = bin.substringBeforeLast('/')
        val core = "$dir/agclio-runtime-core"
        val token = "$dir/bridge.token"
        val log = "$dir/bridge.log"
        val prefs = AuthPreferences.getInstance(context)
        fun resolveAgent(tool: String, configuredPath: String, useComponent: Boolean): String {
            val managed = if (useComponent) {
                val (code, output) = exec(s, "${q(bin)} component-tool --server-managed ${q("$home/components")} ${q(tool)} --active-path", 10_000)
                when (code) {
                    0 -> output.trim().also {
                        check(it.startsWith('/') && !it.contains('\n') && exec(s, "test -x ${q(it)}").first == 0) {
                            "远程 $tool 组件路径无效。"
                        }
                    }
                    3 -> null
                    else -> error("无法读取远程 $tool 组件：${output.take(200)}")
                }
            } else null
            val configured = managed ?: expandHome(configuredPath, home)
            val resolved = if (configured.startsWith('/')) {
                configured.takeIf { exec(s, "test -x ${q(it)}").first == 0 }
            } else if (!configured.contains('/')) {
                val (code, path) = exec(s, "export PATH=\"\$HOME/.local/bin:/usr/local/bin:\$PATH\"; command -v ${q(configured)}")
                path.trim().takeIf { code == 0 && it.startsWith('/') && !it.contains('\n') && exec(s, "test -x ${q(it)}").first == 0 }
            } else null
            return checkNotNull(resolved) { "服务器上的 $tool CLI 尚未安装或不可执行。" }
        }
        val codex = if (AgentKind.CODEX in enabled)
            resolveAgent("codex", effectiveCodexBin(prefs), usesManagedRustCodexComponent(context)) else null
        val claude = if (AgentKind.CLAUDE in enabled)
            resolveAgent("claude", effectiveClaudeBin(prefs), usesManagedRustClaudeComponent(context)) else null
        val opencode = if (AgentKind.OPENCODE in enabled)
            resolveAgent("opencode", effectiveOpenCodeBin(prefs), usesManagedRustOpenCodeComponent(context)) else null
        val agy = if (AgentKind.AGY in enabled) {
            check(AuthPreferences.currentRemoteTunnel) { "Rust AGY Hub 当前要求 SSH 隧道验证原生 RPC。" }
            resolveAgent("agy", effectiveAgyBin(prefs), prefs.getRemoteAgyBinSync().trim()
                .let { it.isBlank() || it == DEFAULT_AGY_BIN })
        } else null
        check((codex == null && claude == null && opencode == null && agy == null) || exec(s, "test -x ${q(core)}").first == 0) {
            "请在 Rust 桥接目录安装同版本 Linux agclio-runtime-core。"
        }
        if (rustSessionExists(s)) {
            check(rustOwned(s, context)) { "已有 Rust tmux 会话，但无法确认服务身份；未停止或覆盖。" }
            if (!force) {
                check(rustAgentsReady(context)) { "Rust 服务已启动，但选定 Agent 尚未通过原生就绪检查。" }
                return
            }
            stopRustServer(s, context)
        }
        check(!serverLoopbackHealthy(s, p.bridgePort) && !bridgeReachable()) {
            "当前端口或应用地址已有服务；请先停止旧服务，不会自动替换。"
        }
        prepareRustToken(s, token)
        val command = "umask 077; export PATH=\"\$HOME/.local/bin:/usr/local/bin:\$PATH\"; " +
            "cd ${q(home)} && " + rustLaunchCommand(bin, home, core, codex, token, p.bridgePort, claude = claude, opencode = opencode, agy = agy, hubPort = p.hubPort.takeIf { agy != null }) +
            " >> ${q(log)} 2>&1"
        val (code, _) = exec(s, "tmux new-session -d -s $RUST_TMUX_SESSION ${q(command)}", 30_000)
        check(code == 0) { "无法创建 Rust 远程 tmux 会话。" }
        repeat(100) {
            if (rustOwned(s, context) && rustAgentsReady(context)) return
            check(rustSessionExists(s)) { "Rust 远程进程已退出，请查看 $log。" }
            delay(500)
        }
        error("Rust 远程服务或选定 Agent 尚未通过认证就绪检查，请查看 $log。")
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

    @Volatile
    private var foregroundCheckJob: kotlinx.coroutines.Job? = null

    /**
     * Proactively verifies the SSH control session and remote bridge when returning from background,
     * waking any backoff sleep or replacing half-open sockets immediately.
     */
    fun onAppForegrounded(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!isRemote) return
        if (foregroundCheckJob?.isActive == true) return
        foregroundCheckJob = scope.launch {
            try {
                downStrikes = 0
                AgyBridgeService.instance.evictIdleConnections()
                val s = control
                val alive = s != null && s.isConnected && kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                    kotlinx.coroutines.coroutineScope {
                        val probe = async(Dispatchers.IO) {
                            runCatching {
                                s.sendKeepAliveMsg()
                                true
                            }.getOrDefault(false)
                        }
                        try {
                            probe.await()
                        } finally {
                            if (probe.isActive) {
                                probe.cancel()
                                runCatching { s.disconnect() }
                            }
                        }
                    }
                } == true
                if (!alive) {
                    runCatching { s?.disconnect() }
                    synchronized(this@RemoteServerManager) {
                        if (control === s) control = null
                        supervisor?.cancel()
                        supervisor = null
                    }
                    ensureSupervisor(app)
                } else {
                    ensureSupervisor(app)
                    runCatching { reconcileStatus() }
                }
            } finally {
                foregroundCheckJob = null
            }
        }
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

    suspend fun stopCompletely() {
        stopInternal()
    }

    private suspend fun startInternal(context: Context, force: Boolean) = opLock.withLock {
        withContext(Dispatchers.IO) {
            LocalServerManager.publishRemoteStatus(LocalServerStatus.Starting)
            try {
                _detail.value = "正在通过 SSH 连接…"
                val s = session()
                check(rustSelected(context)) { "当前未选择 Rust 远程服务（agclio-local-bridge）。请部署 Rust 服务端并恢复默认桥接路径。" }
                startRustServer(context, s, force)
                syncTunnels(s)
                LocalServerManager.publishRemoteStatus(LocalServerStatus.Running())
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
                check(ctx != null && s != null) { "SSH 未连接，无法确认远程服务身份。" }
                check(rustSelected(ctx)) { "当前未选择 Rust 远程服务（agclio-local-bridge），未停止任何进程。" }
                stopRustServer(s, ctx)
                val stillUp = bridgeReachable() ||
                    serverLoopbackHealthy(s, plan(ctx).bridgePort)
                if (stillUp) {
                    LocalServerManager.publishRemoteStatus(LocalServerStatus.Error(
                        "发出停止请求后，服务器上的桥接仍在运行。"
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

    /** Ends a tmux session on the server (the one a finished Run configuration lived in). */
    fun killTmuxSession(name: String) {
        if (!name.matches(Regex("[A-Za-z0-9_-]+"))) return
        scope.launch {
            val s = control?.takeIf { it.isConnected } ?: return@launch
            runCatching { exec(s, "tmux kill-session -t $name 2>/dev/null; true", 10_000) }
        }
    }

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
