package com.agclio.data.local

import android.app.Service
import android.os.Bundle
import android.os.Messenger
import android.os.SystemClock
import kotlinx.coroutines.*
import com.agclio.data.local.RuntimeHostService.Entry

private fun RuntimeHostService.observeRunning(entry: Entry, execution: RuntimeExecutionHandle, stdio: Boolean): Job? {
    val id = execution.persistedId ?: return null
    return scope.launch {
        RustTerminalRuntime.withReceiptChanges(this@observeRunning, id, stdio) { awaitChange ->
            while (execution.process.isAlive && !entry.stop && !destroyed) {
                val receipt = runCatching {
                    if (stdio) RustTerminalRuntime.inspectStdio(this@observeRunning, id)
                    else RustTerminalRuntime.inspect(this@observeRunning, id)
                }.getOrNull()
                if (receipt?.phase == RuntimeExecutionPhase.RUNNING) {
                    main.post {
                        if (entry.active && !entry.stop && entry.execution === execution &&
                            entry.session.phase == RuntimeHostPhase.STARTING && execution.process.isAlive) {
                            entry.session = entry.session.copy(phase = RuntimeHostPhase.RUNNING)
                            publish()
                        }
                    }
                    break
                }
                if (receipt?.phase?.terminal == true) break
                awaitChange(15_000L)
            }
        }
    }
}

internal suspend fun RuntimeHostService.execute(entry: Entry, command: String, distro: LinuxTerminalRuntime?, policy: LinuxExecPolicy,
    packageTargetIdentity: String? = null) {
    val tail = RuntimeHostTail()
    var handle: RuntimeExecutionHandle? = null
    var runningObserver: Job? = null
    var outcome = RuntimeHostPhase.FAILED
    var code: Int? = null
    var detail: String? = null
    try {
        journal.write(entry.session)
        if (entry.stop || destroyed) { outcome = RuntimeHostPhase.CANCELLED; return }
        val runtime = if (distro == null) RuntimeEnvironments.native(this)
            else RuntimeEnvironments.independentLinux(this, distro, policy)
        val shell = if (distro == null) "/system/bin/sh" else "/bin/sh"
        val execution = runtime.startOwned(this,
            RuntimeLaunchRequest(listOf(shell, "-c", command), redirectErrorStream = true,
                owner = RuntimeExecutionOwner(RuntimeExecutionRole.COMMAND)),
            beforeLaunch = {
                if (entry.stop || destroyed) throw CancellationException("Stopped before command launch")
                if (entry.session.packageAction != null) require(
                    LinuxMaintenanceTransaction.environmentIdentity(this, checkNotNull(distro)) == packageTargetIdentity
                ) { "Environment changed after package confirmation" }
            })
        handle = execution
        entry.execution = execution
        main.post {
            entry.session = entry.session.copy(phase = if (entry.stop) RuntimeHostPhase.STOPPING else RuntimeHostPhase.STARTING,
                executionId = execution.persistedId ?: execution.id.toString())
            publish()
        }
        // Persist the native registration ID without persisting the command.
        journal.write(entry.session.copy(executionId = execution.persistedId ?: execution.id.toString()))
        if (entry.stop || destroyed) execution.terminateTree()
        val process = execution.process
        runningObserver = observeRunning(entry, execution, stdio = true)
        process.outputStream.close()
        // Drain bounded chunks, not collectRuntimeCommand's full transcript.
        val buffer = ByteArray(4096)
        val input = process.inputStream
        var lastUpdate = 0L
        var outputComplete = true
        val drain = RuntimePostExitDrain()
        while (process.isAlive || input.available() > 0) {
            if (entry.stop || destroyed) execution.terminateTree()
            val available = input.available()
            if (!drain.allow(process.isAlive, available)) { outputComplete = false; break }
            if (available <= 0) { delay(25); continue }
            val count = input.read(buffer, 0, minOf(available, buffer.size))
            if (count > 0) { tail.append(buffer, count); drain.received(count) }
            else if (!process.isAlive) break
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 500) {
                lastUpdate = now
                val output = tail.toString()
                main.post {
                    if (entry.active) { entry.session = entry.session.copy(outputTail = output); publish() }
                }
            }
        }
        code = process.waitFor()
        val observed = execution.persistedId?.let { id ->
            runCatching { RustTerminalRuntime.inspectStdio(this, id) }.getOrNull()
        }
        outcome = when {
            observed == null || !observed.confirmsCleanup(execution.persistedId, code, true) -> RuntimeHostPhase.LOST
            observed.phase == RuntimeExecutionPhase.CANCELLED -> RuntimeHostPhase.CANCELLED
            observed.phase != RuntimeExecutionPhase.EXITED -> RuntimeHostPhase.LOST
            code == 0 -> RuntimeHostPhase.EXITED
            else -> RuntimeHostPhase.NONZERO
        }
        if (outcome == RuntimeHostPhase.LOST) detail = "Supervisor completion not confirmed"
        else if (outcome == RuntimeHostPhase.NONZERO) {
            val evidence = LinuxCompatibility.observedError(tail.toString())
            detail = listOfNotNull(evidence?.let { "Command output reported: $it" },
                if (code != null && code >= 128) "Exit code alone cannot distinguish signal from explicit exit" else null)
                .joinToString("; ").ifBlank { null }
        }
        if (!outputComplete) detail = listOfNotNull(detail, "Output drain limit reached; final output may be incomplete").joinToString("; ")
    } catch (failure: Exception) {
        detail = LinuxCompatibility.failureDetail(if (handle == null) "Command launch" else "Command supervision", failure).take(512)
        outcome = if (handle != null) RuntimeHostPhase.LOST else
            if (entry.stop && failure is CancellationException) RuntimeHostPhase.CANCELLED else RuntimeHostPhase.FAILED
    } finally {
        runningObserver?.cancel()
        handle?.let { owned ->
            val p = owned.process
            if (p.isAlive) {
                runCatching { owned.terminateTree() }
                // Do not release foreground ownership while cleanup is pending.
                withContext(NonCancellable) {
                    if (!destroyed) p.waitFor()
                }
            }
            runCatching { p.inputStream.close() }
            runCatching { p.errorStream.close() }
            runCatching { p.outputStream.close() }
        }
        tail.finish()
        val output = tail.toString()
        val finished = entry.session.copy(phase = outcome, exitCode = code, detail = detail, outputTail = output,
            executionId = handle?.persistedId ?: entry.session.executionId)
        val saved = runCatching { journal.write(finished) }.isSuccess
        main.post {
            entry.active = false
            if (entry.execution?.process?.isAlive != true) entry.execution = null
            entry.session = if (saved) finished else finished.copy(detail = listOfNotNull(finished.detail,
                "Service metadata write failed").joinToString("; "))
            reconcileDns()
            publish()
            idleIfNeeded()
        }
    }
}

internal fun RuntimeHostService.ptyRequest(reply: Messenger, data: Bundle, operation: Int) {
    require(reply.binder in clients) { "Runtime client is not registered" }
    require(data.getString("generation") == generation) { "Service generation changed" }
    val entry = checkNotNull(jobs[data.getString("requestId")]) { "PTY not found" }
    val pty = checkNotNull(entry.pty) { "PTY history no longer retained" }
    when (operation) {
        RuntimeHostProtocol.PTY_READ -> {
            val offset = data.getLong("offset", -1)
            val immediate = pty.history.read(offset)
            if (immediate.bytes.isNotEmpty() || immediate.gap || !entry.active) {
                respond(reply, data) {
                    putLong("start", immediate.start); putLong("end", immediate.end); putLong("next", immediate.next)
                    putBoolean("gap", immediate.gap); putByteArray("bytes", immediate.bytes)
                    putPtySessionMeta(entry.session)
                }
            } else {
                val replyData = Bundle(data)
                scope.launch {
                    pty.history.awaitData(offset, timeoutMs = 1_500L) { entry.active && !destroyed }
                    val chunk = pty.history.read(offset)
                    respond(reply, replyData) {
                        putLong("start", chunk.start); putLong("end", chunk.end); putLong("next", chunk.next)
                        putBoolean("gap", chunk.gap); putByteArray("bytes", chunk.bytes)
                        putPtySessionMeta(entry.session)
                    }
                }
            }
        }
        RuntimeHostProtocol.PTY_WRITE -> {
            check(entry.active && !entry.stop) { "PTY is not accepting input" }
            pty.write(checkNotNull(data.getByteArray("bytes")))
            respond(reply, data) {}
        }
        RuntimeHostProtocol.PTY_RESIZE -> {
            check(entry.active && !entry.stop) { "PTY is not accepting resize" }
            val rows = data.getInt("rows")
            val cols = data.getInt("cols")
            require(rows in 1..512 && cols in 1..512)
            pty.resize(rows, cols)
            entry.session = entry.session.copy(rows = rows, cols = cols)
            respond(reply, data) {}
        }
    }
}

internal suspend fun RuntimeHostService.executePty(entry: Entry, pty: RuntimeHostPty, distro: LinuxTerminalRuntime?,
    policy: LinuxExecPolicy, cwd: String?, rows: Int, cols: Int, command: String? = null, storageProfile: String? = null) {
    var lease: LinuxEnvironmentLease.Use? = null
    var execution: RuntimeExecutionHandle? = null
    var writer: Job? = null
    var code: Int? = null
    var phase = RuntimeHostPhase.FAILED
    var detail: String? = null
    var recordId: String? = null
    var launchAttempted = false
    var executor = entry.session.executor
    try {
        journal.write(entry.session)
        if (entry.stop || destroyed) { phase = RuntimeHostPhase.CANCELLED; return }
        val runtime = when {
            entry.session.kind == RuntimeHostKind.TERMUX_PTY -> RuntimeEnvironments.termuxTerminalRuntime(this)
            distro == null -> RuntimeEnvironments.native(this)
            else -> RuntimeEnvironments.independentLinux(this, distro, policy)
        }
        val linux = runtime as? RuntimeEnvironment.IndependentLinux
        lease = if (linux != null) LinuxEnvironmentLease.use(this, linux.distro)
            else LinuxEnvironmentLease.useTermux(this)
        val plan = when (runtime) {
            is RuntimeEnvironment.Termux -> {
                check(runtime.isInstalled) { "Termux environment is unavailable" }
                val directory = cwd?.let { RuntimeEnvironments.projectPathForRuntime(this, runtime, it) }
                runtime.ptyLaunch(directory, command, false, if (command != null) "bash" else null, cols, rows,
                    storageProfile = storageProfile)
            }
            is RuntimeEnvironment.IndependentLinux -> {
                val directory = cwd?.let { RuntimeEnvironments.projectPathForRuntime(this, runtime, it) } ?: runtime.homePath
                runtime.plan(command?.let { RuntimeLaunchRequest(listOf("/bin/sh", "-c", it), directory, storageProfile = storageProfile) }
                    ?: runtime.terminalRequest(directory))
            }
            else -> {
                val shell = AndroidHostRuntime.terminalLaunch(this, cwd)
                if (command == null) shell else AndroidHostRuntime.plan(this, RuntimeLaunchRequest(listOf("/system/bin/sh", "-c", command), shell.cwd))
            }
        }
        executor = linux?.executorSelection()?.executor?.id ?: entry.session.executor
        if (entry.stop || destroyed) { phase = RuntimeHostPhase.CANCELLED; return }
        val id = RustTerminalRuntime.newId()
        recordId = id
        journal.write(entry.session.copy(executionId = id, executor = executor))
        val handle = RuntimeExecutions.start(id, runtime.id, RuntimeExecutionOwner(RuntimeExecutionRole.HOST_PTY)) {
            RustProcessRuntime.start(this, plan.execArgv, java.io.File(plan.cwd),
                plan.envMap,
                false, true, id, rows to cols, environmentLock = lease?.supervisorUseLock(),
                beforeLaunch = {
                    if (entry.stop || destroyed) throw CancellationException("Stopped before PTY launch")
                    val leaseExecutor = when (runtime) {
                        is RuntimeEnvironment.IndependentLinux -> executor
                        is RuntimeEnvironment.Termux -> "termux"
                        else -> "android"
                    }
                    lease?.arm("pty", id, leaseExecutor)
                    launchAttempted = true
                })
        }
        execution = handle
        entry.execution = handle
        main.post {
            entry.session = entry.session.copy(executionId = id, executor = executor,
                phase = if (entry.stop) RuntimeHostPhase.STOPPING else RuntimeHostPhase.STARTING)
            publish()
        }
        if (entry.stop || destroyed) handle.terminateTree()
        writer = scope.launch {
            try { pty.drainInput(handle.process) }
            catch (_: Exception) { if (handle.process.isAlive) handle.terminateTree() }
        }
        val probe = observeRunning(entry, handle, stdio = false)
        val outputComplete = try {
            drainRuntimePtyOutput(handle.process, pty.history, onActivity = ::noteActiveIo).also { code = handle.process.exitValue() }
        } finally { probe?.cancel() }
        val observed = runCatching { RustTerminalRuntime.inspect(this, id) }.getOrNull()
        phase = when {
            observed == null || !observed.confirmsCleanup(id, code, false) -> RuntimeHostPhase.LOST
            observed.phase == RuntimeExecutionPhase.CANCELLED -> RuntimeHostPhase.CANCELLED
            observed.phase != RuntimeExecutionPhase.EXITED -> RuntimeHostPhase.LOST
            code == 0 -> RuntimeHostPhase.EXITED
            else -> RuntimeHostPhase.NONZERO
        }
        if (phase == RuntimeHostPhase.LOST) detail = "PTY supervisor completion not confirmed"
        if (!outputComplete) detail = listOfNotNull(detail, "PTY output drain limit reached; final output may be incomplete").joinToString("; ")
    } catch (failure: Exception) {
        phase = when {
            launchAttempted -> RuntimeHostPhase.LOST
            failure is CancellationException && (entry.stop || destroyed) -> RuntimeHostPhase.CANCELLED
            else -> RuntimeHostPhase.FAILED
        }
        detail = LinuxCompatibility.failureDetail("PTY launch/supervision", failure).take(512)
    } finally {
        pty.finish()
        execution?.let { handle ->
            if (handle.process.isAlive) {
                runCatching { handle.terminateTree() }
                withContext(NonCancellable) {
                    if (!destroyed) handle.process.waitFor()
                }
            }
            writer?.cancel()
            runCatching { handle.process.inputStream.close() }
            runCatching { handle.process.outputStream.close() }
            runCatching { handle.process.errorStream.close() }
        }
        val finalCode = code
        val finalId = recordId
        runCatching {
            if (finalId != null) lease?.finishFromRecord(this, finalId, false) else lease?.close()
        }
        val finished = entry.session.copy(phase = phase, exitCode = finalCode, detail = detail,
            executionId = finalId, executor = executor, finishedAt = System.currentTimeMillis())
        val saved = runCatching { journal.write(finished) }.isSuccess
        main.post {
            entry.active = false
            if (entry.execution?.process?.isAlive != true) entry.execution = null
            entry.session = if (saved) finished else finished.copy(detail = "PTY metadata write failed")
            // At most four completed transcripts in RAM; active sessions are never evicted.
            jobs.values.toList().asReversed().filter { !it.active && it.pty != null }
                .drop(4).forEach { it.pty = null }
            reconcileDns()
            publish()
            idleIfNeeded()
        }
    }
}

internal fun RuntimeHostService.stopEntry(entry: Entry) {
    if (!entry.active || entry.session.packageAction != null) return
    entry.stop = true
    entry.session = entry.session.copy(phase = RuntimeHostPhase.STOPPING)
    entry.execution?.let { execution -> scope.launch { runCatching { execution.terminateTree() } } }
    publish()
}

private fun Bundle.putPtySessionMeta(session: RuntimeHostSession) {
    putString("sessionGeneration", session.generation)
    putString("sessionRequestId", session.requestId)
    putString("sessionPhase", session.phase.name)
    session.executionId?.let { putString("sessionExecutionId", it) }
    session.exitCode?.let { putInt("sessionExitCode", it) }
    session.detail?.let { putString("sessionDetail", it) }
    putInt("sessionRows", session.rows)
    putInt("sessionCols", session.cols)
}
