package ai.antigem.ui.components

import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import java.io.File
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
        "codex-new-",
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
            supportsSameSessionResume = false,
            cliBinary = "agy",
            displayName = "Antigravity CLI",
            handoffNote = "独立官方终端。/resume 打开原生历史；仅在确认原会话已停止、没有后台任务和待决交互后选择历史。ACP/Hub 与 TUI 同会话接管尚未验收。"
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
        "export PATH=\"\$PATH:\$HOME/.opencode/bin:\$HOME/.local/bin:\$HOME/.bun/bin:\$HOME/.npm-global/bin:\$HOME/bin\"; "

    fun buildLaunchCommand(
        agent: AgentKind,
        sessionId: String?,
        workingDir: String?,
        serverUrl: String? = null,
        binaryOverride: String? = null,
        agySettings: String? = null,
        localCodex: Boolean = false,
    ): String {
        val trimmedId = sessionId?.trim()?.takeIf { isResumableSessionId(it) }
        val trimmedServer = serverUrl?.trim()?.takeIf { it.isNotEmpty() }
        val bin = binaryOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { shellQuote(it) }
        val cliCommand = when (agent) {
            AgentKind.CODEX -> {
                val exe = bin ?: "codex"
                val remote = trimmedServer?.let { " --remote ${shellQuote(it)}" }.orEmpty()
                val local = if (localCodex && trimmedServer == null) " -c " + shellQuote("default_permissions=\":danger-full-access\"") else ""
                if (trimmedId != null) "$exe$local$remote resume ${shellQuote(trimmedId)}" else "$exe$local$remote"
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
                require(sessionId == null) { "AGY same-session launch requires verified native ownership and is not enabled." }
                val exe = bin ?: "agy"
                val settings = agySettings?.let { " --settings ${shellQuote(it)}" }.orEmpty()
                "$exe$settings"
            }
        }

        val resolvedDir = workingDir?.trim()?.takeIf { it.isNotEmpty() }
        return if (resolvedDir != null) {
            "${CLI_EXTRA_PATH}cd ${shellQuote(resolvedDir)} && exec $cliCommand"
        } else {
            "${CLI_EXTRA_PATH}exec $cliCommand"
        }
    }

    /**
     * Opens a dedicated [LocalPtySession] configured with [LocalTerminalManager]'s
     * current terminal dimensions and local/SSH transport preferences.
     */
    suspend fun openSession(
        context: Context,
        agent: AgentKind,
        sessionId: String?,
        workingDir: String?,
        binaryOverride: String? = null,
        expectedCodexBindingId: String? = null,
        observeAgyStatusline: Boolean = false,
        sessionRuntimeId: String? = null,
        expectedOpenCodeGeneration: String? = null,
    ): LocalPtySession? {
        val capability = capabilityFor(agent)
        if (!capability.supported || (agent == AgentKind.AGY && sessionId != null)) return null

        val effectiveSessionId = if (capability.supportsSameSessionResume) sessionId else null
        val nativeOpenCode = agent == AgentKind.OPENCODE &&
            ai.antigem.data.local.RustOpenCodeRuntime.managesLocal(context)
        val nativeCodex = agent == AgentKind.CODEX &&
            ai.antigem.data.local.RustCodexRuntime.managesLocal(context)
        val ptyId = "native-cli-${agent.name.lowercase()}-${UUID.randomUUID().toString().take(8)}"

        return try {
            if (!AuthPreferences.isRemoteEndpoint() && effectiveSessionId != null &&
                agent in setOf(AgentKind.CODEX, AgentKind.OPENCODE)) {
                checkNotNull(sessionRuntimeId) { "会话所属运行环境尚未确认。" }
                check(nativeCodex || nativeOpenCode) { "会话原生运行服务不可用。" }
            }
            val target = if (nativeOpenCode)
                ai.antigem.data.local.RustOpenCodeRuntime.terminalTarget(context, sessionRuntimeId,
                    expectedOpenCodeGeneration) else null
            val claudeTarget = if (agent == AgentKind.CLAUDE && !AuthPreferences.isRemoteEndpoint()) {
                val runtimeId = if (effectiveSessionId != null)
                    checkNotNull(ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(context, effectiveSessionId)) {
                        "Claude 会话所属运行环境尚未确认。"
                    }
                else null
                ai.antigem.data.local.RustClaudeRuntime.terminalTarget(context, workingDir, runtimeId)
            } else null
            // AGY's standalone TUI uses the same managed CLI selection as ACP,
            // even when optional statusline capture is disabled or unsupported.
            val agyTarget = if (agent == AgentKind.AGY && !AuthPreferences.isRemoteEndpoint()) {
                withContext(Dispatchers.IO) {
                    val selected = RuntimeEnvironments.current(context)
                    val requested = workingDir?.trim()?.takeIf { it.isNotEmpty() }
                    val translated = requested?.let { RuntimeEnvironments.projectPathForRuntime(context, selected, it) }
                    val distro = RuntimeEnvironments.independentDistro(selected)
                    val workspace = if (distro != null && requested != null && translated == requested)
                        File(requested).takeIf { it.isAbsolute && it.isDirectory && it.canExecute() } else null
                    val runtime = RuntimeEnvironments.withWorkspace(selected, workspace)
                    check(runtime.isInstalled && runtime.supportsStdio) { "AGY runtime is unavailable." }
                    ai.antigem.data.local.AgyLocalSandbox.apply(context, runtime)
                    val cwd = if (workspace != null) runtime.projectsPath else translated
                    val executable = runtime.resolveExecutable(
                        binaryOverride ?: RuntimeEnvironments.resolveManagedCli(runtime, "agy") ?: "agy",
                        cwd ?: runtime.homePath)
                    Triple(runtime, executable, cwd)
                }
            } else null
            val boundRuntime = target?.runtime ?: claudeTarget?.runtime
            val targetDir = agyTarget?.third ?: workingDir?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (boundRuntime != null) RuntimeEnvironments.projectPathForRuntime(context, boundRuntime, it)
                else RuntimeEnvironments.projectPathForCurrent(context, it)
            }
            // Match the native backend's executable and runtime. If explicitly enabled,
            // join the same official server; otherwise preserve the resume handoff.
            suspend fun launch(codex: ai.antigem.data.local.RustCodexRuntime.Binding?): LocalPtySession {
                val codexDir = codex?.let {
                    ai.antigem.data.local.RustCodexRuntime.workingDirectory(context, it.runtime, workingDir)
                }
                val feedback = if (agent == AgentKind.AGY && observeAgyStatusline)
                    ai.antigem.data.local.AgyStatuslineLease.prepare(context, agyTarget?.second ?: binaryOverride, targetDir)
                else null
                try {
                val launchCommand = if (agyTarget != null) {
                    val args = feedback?.settingsJson?.let { listOf("--settings", it) }.orEmpty()
                    val command = RuntimeEnvironments.nativeCliPtyCommand(agyTarget.first, agyTarget.second, args)
                    val directory = targetDir?.let { "cd ${shellQuote(it)} && " }.orEmpty()
                    CLI_EXTRA_PATH + directory + "{ $command; }"
                } else if (claudeTarget != null) {
                    val sandboxArgs = if (ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(context)) emptyList()
                        else listOf("--settings", """{"sandbox":{"enabled":false}}""")
                    val args = sandboxArgs +
                        effectiveSessionId?.trim()?.takeIf { isResumableSessionId(it) }
                            ?.let { listOf("--resume", it) }.orEmpty()
                    val command = RuntimeEnvironments.nativeCliPtyCommand(claudeTarget.runtime, claudeTarget.executable, args)
                    val directory = targetDir?.let { "cd ${shellQuote(it)} && " }.orEmpty()
                    CLI_EXTRA_PATH + directory + "{ $command; }"
                } else if (target != null) {
                    // OpenCode v2 uses --server to join the authenticated existing server.
                    // Its shared Termux binary may require the same glibc loader as serve.
                    val args = buildList {
                        add("--server")
                        add(target.serverUrl)
                        effectiveSessionId?.trim()?.takeIf { isResumableSessionId(it) }?.let {
                            add("--session")
                            add(it)
                        }
                    }
                    val command = RuntimeEnvironments.nativeCliPtyCommand(target.runtime, target.executable, args)
                    CLI_EXTRA_PATH + targetDir?.let { "cd ${shellQuote(it)} && " }.orEmpty() + "{ $command; }"
                } else buildLaunchCommand(
                    agent = agent,
                    sessionId = effectiveSessionId,
                    workingDir = codexDir ?: targetDir,
                    serverUrl = codex?.sharedServerUrl ?: target?.serverUrl,
                    binaryOverride = codex?.executable ?: target?.executable ?: claudeTarget?.executable ?: agyTarget?.second ?: feedback?.executable ?: binaryOverride,
                    agySettings = feedback?.settingsJson,
                    localCodex = agent == AgentKind.CODEX && !AuthPreferences.isRemoteEndpoint() &&
                        !ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(context)
                )
                return LocalTerminalManager.openDedicatedSession(
                    context = context,
                    id = ptyId,
                    title = capability.displayName,
                    tmuxSessionName = "antigem_cli_${agent.name.lowercase()}_${System.currentTimeMillis() % 100000}",
                    workingDirectory = codexDir ?: targetDir,
                    command = feedback?.hookEnvironment()?.entries?.joinToString("") { (key, value) ->
                        "export $key=${shellQuote(value)}; "
                    }.orEmpty() + launchCommand,
                    localRuntime = codex?.runtime ?: target?.runtime ?: claudeTarget?.runtime ?: agyTarget?.first ?: feedback?.runtime,
                    environment = codex?.environment ?: target?.environment.orEmpty(),
                    nativeFeedback = feedback,
                )
                } catch (failure: Throwable) {
                    feedback?.close()
                    throw failure
                }
            }
            if (expectedCodexBindingId != null) {
                check(nativeCodex) { "Codex runtime has changed." }
                ai.antigem.data.local.RustCodexRuntime.withExistingBinding(context, sessionRuntimeId) { binding ->
                    check(binding.bindingId == expectedCodexBindingId) { "Codex service has restarted; repeat handoff." }
                    launch(binding)
                }
            } else if (nativeCodex) {
                val binding = ai.antigem.data.local.RustCodexRuntime.binding(context)
                    ?: error("Codex is not available in the selected runtime.")
                launch(binding)
            } else launch(null)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            // A native launch plan contains private process environment.
            if (nativeOpenCode || nativeCodex) Log.e(TAG, "Failed to attach native TUI for $agent: ${e.javaClass.simpleName}")
            else Log.e(TAG, "Failed to open native CLI PTY session for $agent", e)
            null
        }
    }
}
