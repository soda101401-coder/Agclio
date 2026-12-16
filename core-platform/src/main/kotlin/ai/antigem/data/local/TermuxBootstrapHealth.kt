package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Fixed application-UID probe after archive verification; no user shell profiles or agent environment. */
internal object TermuxBootstrapHealth {
    private const val READY = "AGCLIO_TERMUX_BASH_READY"

    suspend fun verify(context: Context, prefix: File, home: File) {
        val bash = File(prefix, "bin/bash")
        if (!Files.isRegularFile(bash.toPath(), NOFOLLOW_LINKS) || !bash.canExecute()) {
            throw FixedTermuxArchive.StartupCheckFailed()
        }
        val id = RustTerminalRuntime.newId()
        var frameMayBeSent = false
        // The importer already holds this environment's exclusive lease. Use the existing
        // owned supervisor directly; taking a second shared lease would deadlock admission.
        val handle = try {
            RustProcessRuntime.start(
                context, listOf(bash.absolutePath, "--noprofile", "--norc", "-c", "builtin printf '%s\\n' $READY"),
                workingDir = home,
                environment = mapOf(
                    "HOME" to home.absolutePath,
                    "PREFIX" to prefix.absolutePath,
                    "PATH" to "${prefix.absolutePath}/bin:/system/bin",
                    "TMPDIR" to File(prefix, "tmp").absolutePath,
                    "ANDROID_ROOT" to "/system",
                    "ANDROID_DATA" to "/data",
                ),
                redirectErrorStream = true, ownedTree = true, recordId = id,
                beforeLaunch = { frameMayBeSent = true },
            )
        } catch (failure: Exception) {
            val unconfirmed = frameMayBeSent && runCatching {
                !RustTerminalRuntime.canPrune(RustTerminalRuntime.inspectStdio(context, id), id)
            }.getOrDefault(true)
            if (!unconfirmed && failure is CancellationException) throw failure
            throw FixedTermuxArchive.StartupCheckFailed(unconfirmed, failure)
        }
        val result = try {
            collectRuntimeCommand(handle, System.nanoTime(), timeoutSeconds = 5, trimOutput = false, maxOutputBytes = 4096) {}
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw FixedTermuxArchive.StartupCheckFailed(cause = failure)
        } finally {
            withContext(NonCancellable) {
                val process = handle.process
                if (process.isAlive) handle.terminateTree()
                if (!process.waitFor(4, TimeUnit.SECONDS) ||
                    !LinuxEnvironmentLease.confirmed(context, id, process.exitValue(), stdio = true)
                ) throw FixedTermuxArchive.StartupCheckFailed(cleanupUnconfirmed = true)
            }
        }
        if (!ready(result.exitCode, result.output)) throw FixedTermuxArchive.StartupCheckFailed()
    }

    internal fun ready(exitCode: Int, output: String): Boolean =
        exitCode == 0 && output == "$READY\n"
}
