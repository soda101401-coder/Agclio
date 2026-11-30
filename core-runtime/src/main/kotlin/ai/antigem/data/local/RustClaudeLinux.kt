package ai.antigem.data.local

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Reuse the existing Guest plan and durable Runtime Core stdio records. */
internal object RustClaudeLinux {
    // Same disposable read-only and namespace boundary as the legacy Go
    // probe, but compare the namespaces within the selected guest.
    val SANDBOX_PROBE = """set -eu
command -v bwrap >/dev/null
command -v socat >/dev/null
d=${'$'}(mktemp -d /tmp/agclio-claude-sandbox.XXXXXX)
trap 'rm -rf "${'$'}d"' EXIT
printf original > "${'$'}d/canary"
mnt=${'$'}(readlink /proc/self/ns/mnt)
net=${'$'}(readlink /proc/self/ns/net)
test -n "${'$'}mnt"
test -n "${'$'}net"
out=${'$'}(bwrap --die-with-parent --ro-bind / / --dev /dev --proc /proc --unshare-net --ro-bind "${'$'}d" "${'$'}d" -- /bin/sh -c 'set -eu
test "${'$'}(cat "${'$'}1")" = original
if (printf changed > "${'$'}1") 2>/dev/null; then exit 11; fi
mnt="${'$'}(readlink /proc/self/ns/mnt)"
net="${'$'}(readlink /proc/self/ns/net)"
test -n "${'$'}mnt" && test "${'$'}mnt" != "${'$'}2"
test -n "${'$'}net" && test "${'$'}net" != "${'$'}3"
printf agclio-boundary' agclio "${'$'}d/canary" "${'$'}mnt" "${'$'}net")
test "${'$'}out" = agclio-boundary
test "${'$'}(cat "${'$'}d/canary")" = original
printf agclio-boundary
""".trimIndent()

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

    /**
     * Each independent CLI subprocess has its own runtime record. A successful
     * login HTTP reply does not release its lease: observe native completion.
     */
    fun management(context: Context, runtime: RuntimeEnvironment,
                   host: RustLocalBridge.Session, plan: JSONObject,
                   invoke: (JSONObject) -> JSONObject): JSONObject {
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        require(linux != null || runtime is RuntimeEnvironment.Termux)
        val lease = if (linux != null) LinuxEnvironmentLease.use(context, linux.distro)
            else LinuxEnvironmentLease.useTermux(context)
        val id = RustTerminalRuntime.newId()
        try {
            val executor = if (linux != null) checkNotNull(linux.executorSelection().executor).id else "termux"
            RustTerminalRuntime.createStdioRecord(context, id, lease.supervisorUseLock())
            lease.arm("stdio", id, executor)
            plan.put("execution_id", id)
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
        try {
            return invoke(plan)
        } finally {
            // A transport failure may occur while Rust still owns the command.
            // Do not close the ticket until native cleanup or a sealed
            // non-launch is confirmed.
            Thread({
                try {
                    var uncertain = 0
                    while (true) {
                        val status = runCatching { RustTerminalRuntime.inspectStdio(context, id) }.getOrNull()
                        val code = status?.exitCode
                        if (code != null && LinuxEnvironmentLease.confirmed(context, id, code, true)) {
                            lease.complete(true)
                            break
                        }
                        if (status == null && host.isAlive) {
                            val sealed = runCatching {
                                host.call("/api/local/claude/control/abandon-record", JSONObject().put("execution_id", id), 4)
                                    .let { it.optBoolean("unstarted") && it.optString("execution_id") == id }
                            }.getOrDefault(false)
                            if (sealed) {
                                lease.abandonClaudeBeforeLaunch(id)
                                break
                            }
                        }
                        if (!host.isAlive || status == null || status.phase.terminal) {
                            if (++uncertain >= 15) { lease.close(); break }
                        } else uncertain = 0
                        Thread.sleep(2000)
                    }
                } catch (_: Exception) { lease.close() }
            }, "claude-control-lease").apply { isDaemon = true; start() }
        }
    }

    /** The ticket outlives the socket and remains durable on ambiguous startup. */
    fun bind(context: Context, runtime: RuntimeEnvironment, host: RustLocalBridge.Session,
             id: String, plan: JSONObject, recordCreated: (String) -> Unit): JSONObject {
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        require(linux != null || runtime is RuntimeEnvironment.Termux)
        val lease = if (linux != null) LinuxEnvironmentLease.use(context, linux.distro)
            else LinuxEnvironmentLease.useTermux(context)
        val executionId = RustTerminalRuntime.newId()
        try {
            val executor = if (linux != null) checkNotNull(linux.executorSelection().executor).id else "termux"
            RustTerminalRuntime.createStdioRecord(context, executionId, lease.supervisorUseLock())
            lease.arm("stdio", executionId, executor)
            plan.put(if (linux != null) "execution_id" else "host_execution_id", executionId)
            recordCreated(executionId)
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
            }, "claude-stdio-lease").apply { isDaemon = true; start() }
            return state
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
    }
}
