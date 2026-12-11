package ai.antigem.data.local

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private val termuxPtyEnvPrepared = AtomicBoolean(false)

internal data class LocalPtyLaunch(
    val executable: String,
    val cwd: String,
    val args: Array<String>,
    val environment: Array<String>,
    val interactiveShell: String? = null
) {
    // PTY argv[0] may be a login-shell name; Rust exec uses the executable path.
    val execArgv: List<String> get() = listOf(executable) + args.drop(1)
    val envMap: Map<String, String> get() = environment.associate {
        it.substringBefore('=') to it.substringAfter('=')
    }
}

internal fun RuntimeEnvironment.ptyLaunch(
    workingDirectory: String?,
    initialCommand: String?,
    execShellAfterCommand: Boolean,
    forceShell: String?,
    safeCols: Int,
    safeRows: Int,
    environmentOverrides: Map<String, String> = emptyMap(),
    usePreferredShell: Boolean = true
): LocalPtyLaunch = when (this) {
    is RuntimeEnvironment.Termux -> termuxPtyLaunch(
        workingDirectory, initialCommand, execShellAfterCommand, forceShell, safeCols, safeRows, environmentOverrides,
        usePreferredShell
    )
    else -> error("A native PTY requires an on-device runtime")
}

private fun RuntimeEnvironment.Termux.termuxPtyLaunch(
    workingDirectory: String?,
    initialCommand: String?,
    execShellAfterCommand: Boolean,
    forceShell: String?,
    safeCols: Int,
    safeRows: Int,
    environmentOverrides: Map<String, String>,
    usePreferredShell: Boolean
): LocalPtyLaunch {
    val bin = LocalEnvironmentManager.getBinDir(context)
    val home = LocalEnvironmentManager.getHomeDir(context)

    if (termuxPtyEnvPrepared.compareAndSet(false, true)) {
        try {
            LocalEnvironmentManager.ensureGlibcEnvironment(context)
            LocalEnvironmentManager.ensureTermuxApiDispatcher(context)
            TermuxBridgeAssets.ensureBundledHelpers(context)
        } catch (t: Throwable) {
            termuxPtyEnvPrepared.set(false)
            throw t
        }
    }

    val shellCandidates = listOf("login", "bash", "zsh", "fish", "sh").map { File(bin, it) }

    val preferred = if (usePreferredShell && initialCommand.isNullOrBlank() && forceShell.isNullOrBlank())
        TerminalShells.selectedPath(context, this) else null
    val configuredShell = (forceShell?.takeIf { it.isNotBlank() } ?: preferred)?.let { name ->
        val requested = File(name)
        val candidate = if (requested.isAbsolute) requested else File(bin, name)
        require(candidate.isFile && candidate.canExecute()) { "Requested Termux shell is unavailable: $name" }
        candidate
    }
    val shellBinary = (configuredShell
        ?: shellCandidates.firstOrNull { it.isFile && it.canExecute() })
        ?.absolutePath ?: throw java.io.IOException("No executable Termux login shell; repair the environment")

    val envMap = LinkedHashMap<String, String>()
    try {
        System.getenv().forEach { (k, v) ->
            if (v != null) envMap[k] = v
        }
    } catch (_: Exception) {}

    envMap.putAll(TermuxProcessEnvironment.variables(context))
    envMap.putAll(TermuxProcessEnvironment.networkEnvironment(context, envMap + environmentOverrides))
    envMap["TERMUX__USER_ID"] = "0"
    envMap["SHELL"] = shellBinary
    envMap["COLUMNS"] = "$safeCols"
    envMap["LINES"] = "$safeRows"
    envMap["PS1"] = "$ "

    envMap.putAll(environmentOverrides)
    val envList = envMap.map { "${it.key}=${it.value}" }.toTypedArray()

    val isLoginShell = shellBinary != "/system/bin/sh"
    val processName = (if (isLoginShell) "-" else "") + File(shellBinary).name
    val requestedDirectory = workingDirectory?.let(::File) ?: home
    require(requestedDirectory.isAbsolute && requestedDirectory.isDirectory && requestedDirectory.canExecute()) {
        "Termux working directory is unavailable: $requestedDirectory"
    }
    val cwd = requestedDirectory.absolutePath
    val shellArgs = if (!initialCommand.isNullOrBlank()) {
        if (execShellAfterCommand) {
            val quotedShell = "'" + shellBinary.replace("'", "'\\''") + "'"
            arrayOf(processName, "-c", "$initialCommand\nexec $quotedShell")
        } else {
            arrayOf(processName, "-c", initialCommand)
        }
    } else if (preferred != null) {
        arrayOf(processName, "-l")
    } else {
        arrayOf(processName)
    }
    return LocalPtyLaunch(shellBinary, cwd, shellArgs, envList, preferred)
}
