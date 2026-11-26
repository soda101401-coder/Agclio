package ai.antigem.ui.components

import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import java.util.UUID

/**
 * Capability descriptor for launching an agent's official native CLI / TUI
 * inside the app's existing PTY terminal view.
 */
data class NativeCliCapability(
    val agent: AgentKind,
    val supported: Boolean,
    val supportsSameSessionResume: Boolean,
    val cliBinary: String,
    val displayName: String,
    val handoffNote: String
)

/**
 * Builds POSIX-safe launch commands and opens dedicated [LocalPtySession]s
 * for native agent CLIs, reusing [LocalTerminalManager]'s PTY configuration.
 */
object NativeCliTuiLauncher {
    private const val TAG = "NativeCliTuiLauncher"

    private val DRAFT_SESSION_PREFIXES = listOf(
        "local-",
        "draft-",
        "new-",
        "pending-",
        "temp-",
        "placeholder-"
    )

    private val DRAFT_SESSION_EXACT = setOf(
        "new",
        "draft",
        "local",
        "pending"
    )

    fun capabilityFor(agent: AgentKind): NativeCliCapability = when (agent) {
        AgentKind.CODEX -> NativeCliCapability(
            agent = AgentKind.CODEX,
            supported = true,
            supportsSameSessionResume = true,
            cliBinary = "codex",
            displayName = "Codex CLI",
            handoffNote = "共享当前项目目录、终端运行环境与 Codex 登录配置；如存在有效会话 ID，将通过 codex resume 衔接同一会话，返回后统一聊天会自动刷新历史。"
        )

        AgentKind.OPENCODE -> NativeCliCapability(
            agent = AgentKind.OPENCODE,
            supported = true,
            supportsSameSessionResume = true,
            cliBinary = "opencode",
            displayName = "OpenCode TUI",
            handoffNote = "共享当前项目目录、终端运行环境与 OpenCode 配置；如存在有效会话 ID，将通过 opencode -s 衔接同一会话，返回后统一聊天会自动刷新历史。"
        )

        AgentKind.CLAUDE -> NativeCliCapability(
            agent = AgentKind.CLAUDE,
            supported = true,
            supportsSameSessionResume = true,
            cliBinary = "claude",
            displayName = "Claude Code",
            handoffNote = "共享当前项目目录、终端运行环境与 Claude 登录配置；如存在有效会话 ID，将通过 claude --resume 衔接同一会话，返回后统一聊天会自动刷新历史。"
        )

        AgentKind.AGY -> NativeCliCapability(
            agent = AgentKind.AGY,
            supported = true,
            supportsSameSessionResume = true,
            cliBinary = "agy",
            displayName = "Antigravity CLI",
            handoffNote = "共享当前项目目录、登录账户与 ~/.gemini/antigravity-cli/conversations 轨迹库；如存在有效会话 ID，将通过 agy --resume 衔接同一会话（已双向验证），返回后统一聊天自动刷新历史。"
        )
    }

    /**
     * Returns true when [sessionId] looks like a persisted backend thread/session ID
     * rather than a blank or local draft placeholder.
     */
    fun isResumableSessionId(sessionId: String?): Boolean {
        val trimmed = sessionId?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        if (lower in DRAFT_SESSION_EXACT) return false
        if (DRAFT_SESSION_PREFIXES.any { lower.startsWith(it) }) return false
        return true
    }

    /**
     * POSIX single-quote escaping safe for sh/bash/zsh.
     */
    fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    /**
     * Builds the shell command to launch the native CLI for [agent].
     * When [workingDir] is provided, switches to it before invoking the CLI so
     * local, chroot, and SSH PTY sessions all start in the same workspace.
     */
    private const val CLI_EXTRA_PATH =
        "export PATH=\"\$HOME/.opencode/bin:\$HOME/.local/bin:\$HOME/.bun/bin:\$HOME/.npm-global/bin:\$HOME/bin:\$PATH\"; "

    fun buildLaunchCommand(
        agent: AgentKind,
        sessionId: String?,
        workingDir: String?,
        serverUrl: String? = null,
        binaryOverride: String? = null
    ): String {
        val trimmedId = sessionId?.trim()?.takeIf { isResumableSessionId(it) }
        val trimmedServer = serverUrl?.trim()?.takeIf { it.isNotEmpty() }
        val bin = binaryOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { shellQuote(it) }
        val cliCommand = when (agent) {
            AgentKind.CODEX -> {
                val exe = bin ?: "codex"
                if (trimmedId != null) "$exe resume ${shellQuote(trimmedId)}" else exe
            }

            AgentKind.OPENCODE -> buildString {
                append(bin ?: "opencode")
                if (trimmedServer != null) append(" --server ${shellQuote(trimmedServer)}")
                if (trimmedId != null) append(" --session ${shellQuote(trimmedId)}")
            }

            AgentKind.CLAUDE -> {
                val exe = bin ?: "claude"
                if (trimmedId != null) "$exe --resume ${shellQuote(trimmedId)}" else exe
            }

            AgentKind.AGY -> {
                val exe = bin ?: "agy"
                if (trimmedId != null) "$exe --resume ${shellQuote(trimmedId)}" else exe
            }
        }

        val resolvedDir = workingDir?.trim()?.takeIf { it.isNotEmpty() }
        return if (resolvedDir != null) {
            "${CLI_EXTRA_PATH}cd ${shellQuote(resolvedDir)} 2>/dev/null; $cliCommand"
        } else {
            "$CLI_EXTRA_PATH$cliCommand"
        }
    }

    /**
     * Opens a dedicated [LocalPtySession] configured with [LocalTerminalManager]'s
     * current terminal dimensions and local/SSH transport preferences.
     */
    fun openSession(
        context: Context,
        agent: AgentKind,
        sessionId: String?,
        workingDir: String?,
        binaryOverride: String? = null
    ): LocalPtySession? {
        val capability = capabilityFor(agent)
        if (!capability.supported) return null

        val effectiveSessionId = if (capability.supportsSameSessionResume) sessionId else null
        val resolvedDir = workingDir?.trim()?.takeIf { it.isNotEmpty() }
        val launchCommand = buildLaunchCommand(
            agent = agent,
            sessionId = effectiveSessionId,
            workingDir = resolvedDir,
            binaryOverride = binaryOverride
        )
        val ptyId = "native-cli-${agent.name.lowercase()}-${UUID.randomUUID().toString().take(8)}"

        return try {
            val appContext = context.applicationContext
            val authPrefs = AuthPreferences.getInstance(appContext)
            val useSsh = AuthPreferences.remoteShell || runBlocking(Dispatchers.IO) {
                authPrefs.useSshTerminal.firstOrNull() ?: false
            }

            if (useSsh) {
                val (host, port, user, pass) = runBlocking(Dispatchers.IO) {
                    val h = authPrefs.termuxSshHost.firstOrNull() ?: "127.0.0.1"
                    val p = authPrefs.termuxSshPort.firstOrNull() ?: 8022
                    val u = authPrefs.termuxSshUser.firstOrNull() ?: "root"
                    val pw = authPrefs.termuxSshPass.firstOrNull() ?: "root"
                    SshConfig(h, p, u, pw)
                }
                LocalPtySession(
                    id = ptyId,
                    initialTitle = capability.displayName,
                    context = appContext,
                    isSsh = true,
                    sshHost = host,
                    sshPort = port,
                    sshUser = user,
                    sshPass = pass,
                    tmuxSessionName = "antigem_cli_${agent.name.lowercase()}_${System.currentTimeMillis() % 100000}",
                    initialWorkingDir = resolvedDir,
                    initialCommand = launchCommand,
                    execShellAfterCommand = true,
                    initialCols = LocalTerminalManager.lastKnownCols,
                    initialRows = LocalTerminalManager.lastKnownRows,
                    initialWidthPx = LocalTerminalManager.lastKnownWidthPx,
                    initialHeightPx = LocalTerminalManager.lastKnownHeightPx,
                    showExitNotice = true
                )
            } else {
                LocalPtySession(
                    id = ptyId,
                    initialTitle = capability.displayName,
                    context = appContext,
                    isSsh = false,
                    initialWorkingDir = resolvedDir,
                    initialCommand = launchCommand,
                    execShellAfterCommand = true,
                    initialCols = LocalTerminalManager.lastKnownCols,
                    initialRows = LocalTerminalManager.lastKnownRows,
                    initialWidthPx = LocalTerminalManager.lastKnownWidthPx,
                    initialHeightPx = LocalTerminalManager.lastKnownHeightPx,
                    showExitNotice = true
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open native CLI PTY session for $agent", e)
            null
        }
    }

    private data class SshConfig(
        val host: String,
        val port: Int,
        val user: String,
        val pass: String
    )
}
