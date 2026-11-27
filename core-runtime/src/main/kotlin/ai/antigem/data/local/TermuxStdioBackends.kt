package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import java.io.File
import java.io.IOException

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

    internal fun rustSelected(context: Context): Boolean =
        AuthPreferences.getInstance(context).useRustStdioSync()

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
        if (TermuxProcessEnvironment.isGlibcExecutable(executable)) {
            throw IOException("Rust stdio requires a Termux/Bionic CLI. Select Go for glibc.")
        }
        return RustProcessRuntime.start(context, listOf(executable.absolutePath) + argv.drop(1),
            workingDir, TermuxProcessEnvironment.variables(context) + overrides, redirectErrorStream, ownedTree)
    }
}
