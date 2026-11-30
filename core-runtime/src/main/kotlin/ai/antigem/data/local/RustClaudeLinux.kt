package ai.antigem.data.local

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Reuse the existing Guest plan and durable Runtime Core stdio records. */
internal object RustClaudeLinux {
    fun root(context: Context, runtime: RuntimeEnvironment.IndependentLinux): File =
        LinuxEnvironmentManager.rootfs(context, runtime.distro).canonicalFile

    fun hostPath(context: Context, runtime: RuntimeEnvironment.IndependentLinux, guest: String): File {
        require(guest.startsWith("/") && guest.split('/').none { it == "." || it == ".." })
        val mount = LinuxEnvironmentManager.GUEST_PROJECTS
        val shared = guest == mount || guest.startsWith("$mount/")
        val base = if (shared) File(context.filesDir.canonicalFile, "home/projects") else root(context, runtime)
        val suffix = if (shared) guest.removePrefix(mount).trimStart('/') else guest.trimStart('/')
        val mapped = File(base, suffix).absoluteFile
        check(mapped.canonicalFile == mapped && mapped.toPath().startsWith(base.toPath())) {
            "Claude Linux path is not a direct mapping."
        }
        return mapped
    }

    fun guestPath(context: Context, runtime: RuntimeEnvironment.IndependentLinux, requested: String): String {
        val path = RuntimeEnvironments.projectPathForRuntime(context, runtime, requested)
        require(path.startsWith("/") && path.split('/').none { it == "." || it == ".." })
        return path
    }

    fun guestForHost(context: Context, runtime: RuntimeEnvironment.IndependentLinux, file: File): String {
        val base = File(context.filesDir.canonicalFile, "home/projects")
        val root = root(context, runtime)
        val path = file.canonicalFile.toPath()
        return when {
            path.startsWith(base.toPath()) -> LinuxEnvironmentManager.GUEST_PROJECTS +
                "/" + base.toPath().relativize(path).toString()
            path.startsWith(root.toPath()) -> "/" + root.toPath().relativize(path).toString()
            else -> error("Claude Linux file is outside current Guest.")
        }.trimEnd('/').ifEmpty { "/" }
    }

    fun executable(runtime: RuntimeEnvironment.IndependentLinux): String =
        runtime.resolveManagedCli("claude") ?: runtime.resolveExecutable("claude", runtime.homePath)

    fun launch(runtime: RuntimeEnvironment.IndependentLinux, guestCwd: String): JSONObject {
        val executable = executable(runtime)
        require(executable.startsWith("/"))
        val native = runtime.plan(RuntimeLaunchRequest(listOf(executable), guestCwd,
            runtime.processEnvironmentDefaults()))
        val argv = listOf(native.executable) + native.args.drop(1)
        check(argv.lastOrNull() == executable && argv.count { it == executable } == 1) {
            "Claude Linux executor plan cannot append CLI arguments."
        }
        return JSONObject().put("argv_prefix", JSONArray(argv))
            .put("cwd", native.cwd).put("env", JSONObject(native.environment.associate {
                it.substringBefore('=') to it.substringAfter('=')
            }))
    }

    /** The ticket outlives the socket and remains durable on ambiguous startup. */
    fun bind(context: Context, runtime: RuntimeEnvironment.IndependentLinux, host: RustLocalBridge.Session,
             id: String, plan: JSONObject): JSONObject {
        val lease = LinuxEnvironmentLease.use(context, runtime.distro)
        val executionId = RustTerminalRuntime.newId()
        try {
            val executor = checkNotNull(runtime.executorSelection().executor).id
            RustTerminalRuntime.createStdioRecord(context, executionId, lease.supervisorUseLock())
            lease.arm("stdio", executionId, executor)
            plan.put("execution_id", executionId)
            val state = host.call("/api/local/claude/$id/bind", plan, 25)
            Thread({
                try {
                    var lost = 0
                    while (true) {
                        val live = host.isAlive && runCatching {
                            val current = host.call("/api/local/claude/$id/binding")
                            current.optBoolean("exists") && current.optBoolean("live") &&
                                current.optLong("generation") == state.optLong("generation")
                        }.getOrDefault(false)
                        if (live) { Thread.sleep(2000); continue }
                        val status = runCatching { RustTerminalRuntime.inspectStdio(context, executionId) }.getOrNull()
                        val code = status?.exitCode
                        if (code != null && LinuxEnvironmentLease.confirmed(context, executionId, code, true)) {
                            lease.complete(true)
                            break
                        }
                        if (!host.isAlive || status?.phase?.terminal == true) {
                            if (++lost >= 15) { lease.close(); break }
                        } else lost = 0
                        Thread.sleep(1000)
                    }
                } catch (_: Exception) { lease.close() }
            }, "claude-linux-stdio-lease").apply { isDaemon = true; start() }
            return state
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
    }
}
