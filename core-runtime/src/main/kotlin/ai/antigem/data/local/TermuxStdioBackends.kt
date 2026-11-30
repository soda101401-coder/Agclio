package ai.antigem.data.local

import android.os.Build
import android.content.Context
import java.io.File

internal fun interface TermuxStdioBackend {
    fun start(
        context: Context,
        argv: List<String>,
        workingDir: File,
        overrides: Map<String, String>,
        redirectErrorStream: Boolean
    ): RuntimeStdioProcess
}

/** Selection applies to future launches. Each returned process owns its own shutdown path. */
object TermuxStdioBackends {
    private val legacy = TermuxStdioBackend(TermuxProcessEnvironment::startLegacyStdioProcess)

    internal fun selected(context: Context): TermuxStdioBackend =
        selected(rustSelected(context))

    internal fun selected(rust: Boolean): TermuxStdioBackend = if (rust) RustStdioBackend else legacy

    /** Production ARM64 always uses the Rust supervisor. Old UI preferences
     * cannot opt out of native ownership. The Android process launcher is
     * retained for unsupported development ABIs, not as a Go Bridge fallback. */
    fun rustSelected(context: Context): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" || rustPackaged(context)

    internal fun rustExecutable(context: Context): File? =
        RustProcessRuntime.executable(context)?.takeIf(File::canExecute)

    fun rustPackaged(context: Context): Boolean = rustExecutable(context) != null

    internal fun startOwned(
        context: Context,
        argv: List<String>,
        workingDir: File,
        redirectErrorStream: Boolean
    ): RuntimeStdioProcess = RustStdioBackend.start(context, argv, workingDir, emptyMap(), redirectErrorStream, ownedTree = true)

    /** Blocking health check. Use from an IO dispatcher. */
    fun checkRust(context: Context) = RustProcessRuntime.checkHealth(context)
}

private object RustStdioBackend : TermuxStdioBackend {
    override fun start(
        context: Context, argv: List<String>, workingDir: File, overrides: Map<String, String>,
        redirectErrorStream: Boolean
    ): RuntimeStdioProcess = start(context, argv, workingDir, overrides, redirectErrorStream, false)

    fun start(
        context: Context, argv: List<String>, workingDir: File, overrides: Map<String, String>,
        redirectErrorStream: Boolean, ownedTree: Boolean
    ): RuntimeStdioProcess {
        require(argv.isNotEmpty()) { "Missing executable" }
        val executable = TermuxProcessEnvironment.resolveStdioExecutable(context, argv.first(), workingDir, overrides)
        val glibc = TermuxProcessEnvironment.glibcStdioPlan(context, executable, argv.drop(1))
        val arguments = glibc?.argv ?: (listOf(executable.absolutePath) + argv.drop(1))
        val environment = (TermuxProcessEnvironment.variables(context) + overrides).toMutableMap()
        glibc?.sanitize(environment)
        return RustProcessRuntime.start(context, arguments, workingDir, environment, redirectErrorStream, ownedTree)
    }
}
