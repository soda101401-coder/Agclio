package ai.antigem.data.local

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** Private :runtime process. Owns explicit commands and PTYs, and the Android/Guest DNS writer. Rust remains the reaper. */
class RuntimeHostService : Service() {
    private val generation = UUID.randomUUID().toString()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val claims = RuntimeHostRequests()
    private val clients = LinkedHashMap<IBinder, Pair<Messenger, IBinder.DeathRecipient>>()
    private val jobs = LinkedHashMap<String, Entry>()
    private val journal by lazy { RuntimeHostJournal(this) }
    private val dnsDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var foreground = false
    private var notifiedActiveCount: Int? = null
    private var lastPublishedSnapshot: RuntimeHostSnapshot? = null
    private var startedId = 0
    @Volatile private var destroyed = false
    private val clientEnvironments = mutableMapOf<IBinder, MutableSet<LinuxTerminalRuntime>>()
    private val inspections = mutableMapOf<IBinder, MutableSet<Job>>()
    private val desiredDns = java.util.concurrent.atomic.AtomicReference<Set<LinuxTerminalRuntime>>(emptySet())
    private var wake: PowerManager.WakeLock? = null
    private var dnsJob: Job? = null
    private var lastDns = emptyMap<LinuxTerminalRuntime, LinuxDnsState>()

    private class Entry(@Volatile var session: RuntimeHostSession, val distro: LinuxTerminalRuntime? = null) {
        @Volatile var execution: RuntimeExecutionHandle? = null
        var pty: RuntimeHostPty? = null
        @Volatile var stop = false
        @Volatile var active = true
    }

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.sendingUid != android.os.Process.myUid() || destroyed) return
            val reply = msg.replyTo ?: return
            val data = msg.data.apply { classLoader = RuntimeHostSnapshot::class.java.classLoader }
            if (data.getInt("version") != RuntimeHostProtocol.VERSION) return
            try {
                when (msg.what) {
                    RuntimeHostProtocol.REGISTER -> {
                        addClient(reply)
                        sendSnapshot(reply)
                        lastDns.forEach { (distro, state) -> sendDns(reply, distro, state) }
                        val restored = data.getStringArrayList("dnsSubscriptions").orEmpty()
                            .mapNotNull { name -> LinuxTerminalRuntime.entries.firstOrNull { it.name == name } }
                            .toSet()
                        clientEnvironments[reply.binder]?.addAll(restored)
                        val restoreTermux = data.getBoolean("observeTermux")
                        if (restored.isNotEmpty() || restoreTermux) {
                            reconcileDns()
                            scope.launch(dnsDispatcher) {
                                if (restoreTermux) LinuxGuestDns.observeTermux(this@RuntimeHostService)
                                for (distro in restored) {
                                    if (distro in desiredDns.get() && LinuxEnvironmentManager.installed(this@RuntimeHostService, distro))
                                        runCatching { LinuxGuestDns.prepare(this@RuntimeHostService, distro) }
                                            .onFailure { android.util.Log.w("RuntimeHostService", "DNS subscription restoration unavailable", it) }
                                }
                                main.post { reconcileDns() }
                            }
                        }
                    }
                    RuntimeHostProtocol.UNREGISTER -> removeClient(reply.binder)
                    RuntimeHostProtocol.QUERY -> respond(reply, data) {
                        putSerializable("snapshot", current())
                        putSerializable("session", data.getString("requestId")?.let { jobs[it]?.session })
                    }
                    RuntimeHostProtocol.STOP -> {
                        require(data.getString("generation") == generation) { "Service generation changed" }
                        val id = checkNotNull(data.getString("requestId"))
                        val entry = checkNotNull(jobs[id]) { "Unknown execution; not restarted" }
                        require(entry.session.generation == generation) { "Execution belongs to an earlier service generation" }
                        require(entry.session.packageAction == null || !entry.active) {
                            "Package transaction cannot be safely interrupted; wait for native completion"
                        }
                        stopEntry(entry)
                        respond(reply, data) {}
                    }
                    RuntimeHostProtocol.STOP_ALL -> {
                        require(data.getString("generation") == generation) { "Service generation changed" }
                        jobs.values.filter { it.active && it.session.generation == generation && it.session.packageAction == null }.forEach(::stopEntry)
                        respond(reply, data) {}
                    }
                    RuntimeHostProtocol.DNS -> dnsRequest(reply, data)
                    RuntimeHostProtocol.PTY_READ, RuntimeHostProtocol.PTY_WRITE,
                    RuntimeHostProtocol.PTY_RESIZE -> ptyRequest(reply, data, msg.what)
                }
            } catch (failure: Exception) {
                respond(reply, data) { putString("error", failure.message.orEmpty().take(512)) }
            }
        }
    })

    override fun onCreate() {
        super.onCreate()
        check(isRuntimeProcess(this)) { "Runtime service must run in :runtime" }
        scope.launch {
            val previous = runCatching { journal.previous(generation) }.getOrDefault(emptyList())
            main.post {
                if (!destroyed) {
                    previous.asReversed().forEach { record ->
                        jobs.putIfAbsent(record.requestId, Entry(record).apply { active = false })
                    }
                    publish()
                }
            }
        }
        dnsJob = scope.launch {
            LinuxGuestDns.states.collect { observed ->
                main.post {
                    if (!destroyed) {
                        val removed = lastDns.keys - observed.keys
                        lastDns = observed
                        clients.values.toList().forEach { (client, _) ->
                            removed.forEach { sendDns(client, it, null) }
                            observed.forEach { (distro, state) -> sendDns(client, distro, state) }
                        }
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startedId = startId
        if (intent?.action == RuntimeHostProtocol.NOTIFICATION_STOP) {
            jobs.values.filter { it.active }.forEach(::stopEntry)
            idleIfNeeded()
            return START_NOT_STICKY
        }
        // A foreground-service start must be promoted promptly, even if its
        // generation is stale. No command starts before successful promotion.
        var promoted = false
        try {
            promote()
            promoted = true
            requireNotNull(intent)
            require(intent.action == RuntimeHostProtocol.START)
            require(intent.getIntExtra("version", 0) == RuntimeHostProtocol.VERSION)
            require(intent.getStringExtra("generation") == generation) { "Old service generation; command not replayed" }
            val id = checkNotNull(intent.getStringExtra("requestId"))
            require(RuntimeHostProtocol.validId(id))
            if (claims.contains(id)) { publish(); idleIfNeeded(); return START_NOT_STICKY }
            val interactive = intent.getBooleanExtra("pty", false)
            val termuxTmux = intent.getBooleanExtra("termuxTmux", false)
            val termuxPty = intent.getBooleanExtra("termuxPty", false)
            val packageAction = intent.getStringExtra("packageAction")?.let(LinuxSystemManagement.Action::valueOf)
            val packageName = intent.getStringExtra("packageName").orEmpty()
            val packageTargetIdentity = intent.getStringExtra("packageTargetIdentity")
            val command = intent.getStringExtra("command")
            if (!interactive && !termuxTmux) require(!command.isNullOrBlank() && command.toByteArray().size <= RuntimeHostProtocol.MAX_COMMAND && '\u0000' !in command)
            val distro = intent.getStringExtra("distro")?.let(LinuxTerminalRuntime::valueOf)
            require(!termuxPty || (interactive && !termuxTmux && command == null && distro == null && packageAction == null))
            if (termuxTmux) {
                require(!interactive && command == null && distro == null && packageAction == null)
                require(jobs.values.none { it.active && it.session.kind == RuntimeHostKind.TERMUX }) {
                    "Termux tmux server already starting or running"
                }
            }
            if (packageAction != null) {
                require(!interactive && distro != null && command == LinuxSystemManagement.packageCommand(distro, packageAction, packageName))
                require(packageTargetIdentity != null && packageTargetIdentity.matches(Regex("-?[0-9]+:-?[0-9]+")))
                require(jobs.values.none { it.active && it.distro == distro && it.session.packageAction != null }) {
                    "Another managed package transaction is active"
                }
            }
            val rows = intent.getIntExtra("rows", 24)
            val cols = intent.getIntExtra("cols", 80)
            val cwd = intent.getStringExtra("cwd")
            require(rows in 1..512 && cols in 1..512)
            require(cwd == null || cwd.length <= 4096 && '\u0000' !in cwd)
            val policy = LinuxExecPolicy.valueOf(checkNotNull(intent.getStringExtra("policy")))
            require(jobs.values.count { it.active } < RuntimeHostProtocol.MAX_ACTIVE) { "Active command limit reached" }
            check(claims.claim(id))
            val entry = Entry(RuntimeHostSession(id, generation, if (termuxTmux || termuxPty) "termux" else distro?.container ?: "android",
                if (termuxTmux) "tmux" else if (termuxPty) "Termux" else if (distro == null) "Android" else if (policy == LinuxExecPolicy.KERNEL_EXEC) "PRoot" else "Crest",
                android.os.Process.myPid(), RuntimeHostPhase.STARTING,
                kind = if (termuxTmux) RuntimeHostKind.TERMUX else if (!interactive) RuntimeHostKind.COMMAND else
                    if (termuxPty) RuntimeHostKind.TERMUX_PTY else if (distro == null) RuntimeHostKind.ANDROID_PTY else RuntimeHostKind.LINUX_PTY,
                rows = rows, cols = cols, packageAction = packageAction?.name,
                packageName = packageName.takeIf { packageAction != null }), distro)
            if (interactive) entry.pty = RuntimeHostPty()
            jobs[id] = entry
            reconcileDns()
            publish()
            scope.launch {
                if (interactive) executePty(entry, checkNotNull(entry.pty), distro, policy, cwd, rows, cols)
                else execute(entry, if (termuxTmux) "" else checkNotNull(command), distro, policy, packageTargetIdentity)
            }
        } catch (failure: Exception) {
            val id = intent?.getStringExtra("requestId")
            if (id != null && RuntimeHostProtocol.validId(id) && !claims.contains(id) &&
                intent?.getStringExtra("generation") == generation && claims.claim(id)) {
                jobs[id] = Entry(RuntimeHostSession(id, generation, "unknown", "unknown",
                    android.os.Process.myPid(), RuntimeHostPhase.FAILED, detail =
                        (if (promoted) failure.message.orEmpty() else
                            "Runtime foreground promotion failed (${failure.javaClass.simpleName}): " + failure.message.orEmpty()).take(512)))
                    .apply { active = false }
            }
            publish()
            idleIfNeeded()
        }
        return START_NOT_STICKY
    }

    private suspend fun execute(entry: Entry, command: String, distro: LinuxTerminalRuntime?, policy: LinuxExecPolicy,
        packageTargetIdentity: String? = null) {
        val tail = RuntimeHostTail()
        var handle: RuntimeExecutionHandle? = null
        var outcome = RuntimeHostPhase.FAILED
        var code: Int? = null
        var detail: String? = null
        try {
            journal.write(entry.session)
            if (entry.stop || destroyed) { outcome = RuntimeHostPhase.CANCELLED; return }
            val runtime = if (distro == null) RuntimeEnvironments.native(this)
                else RuntimeEnvironments.independentLinux(this, distro, policy)
            val shell = if (distro == null) "/system/bin/sh" else "/bin/sh"
            val execution = if (entry.session.kind == RuntimeHostKind.TERMUX) {
                val termux = RuntimeEnvironment.Termux(this)
                check(termux.isInstalled && RustProcessRuntime.packaged(this))
                val plan = RustTerminalRuntime.foregroundServerPlan(termux)
                val id = RustTerminalRuntime.newId()
                RuntimeExecutions.start(id, termux.id, RuntimeExecutionOwner(RuntimeExecutionRole.COMMAND)) {
                    RustProcessRuntime.startTermuxOwned(this, listOf(plan.executable) + plan.args.drop(1),
                        java.io.File(plan.cwd), plan.environment.associate {
                            it.substringBefore('=') to it.substringAfter('=')
                        }, true, id, beforeLaunch = {
                            if (entry.stop || destroyed) throw CancellationException("Stopped before tmux launch")
                        })
                }
            } else (runtime as RuntimeEnvironment.Owned).startOwned(
                RuntimeLaunchRequest(listOf(shell, "-c", command), redirectErrorStream = true,
                    owner = RuntimeExecutionOwner(RuntimeExecutionRole.COMMAND)),
                recordNative = true, beforeLaunch = {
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
            process.outputStream.close()
            // Drain bounded chunks, not collectRuntimeCommand's full transcript.
            val buffer = ByteArray(4096)
            val input = process.inputStream
            var lastUpdate = 0L
            var lastProbe = 0L
            var runningObserved = false
            var outputComplete = true
            val drain = RuntimePostExitDrain()
            while (process.isAlive || input.available() > 0) {
                if (entry.stop || destroyed) execution.terminateTree()
                val probeAt = android.os.SystemClock.elapsedRealtime()
                if (!runningObserved && !entry.stop && probeAt - lastProbe >= 500) {
                    lastProbe = probeAt
                    val registered = execution.persistedId?.let { id ->
                        runCatching { RustTerminalRuntime.inspectStdio(this, id) }.getOrNull()
                    }
                    if (registered?.phase == RuntimeExecutionPhase.RUNNING) {
                        runningObserved = true
                        main.post {
                            if (entry.active && !entry.stop) {
                                entry.session = entry.session.copy(phase = RuntimeHostPhase.RUNNING)
                                publish()
                            }
                        }
                    }
                }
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
            handle?.let { owned ->
                val p = owned.process
                if (p.isAlive) {
                    runCatching { owned.terminateTree() }
                    // Do not release foreground ownership while cleanup is pending.
                    withContext(NonCancellable) {
                        while (p.isAlive && !destroyed) delay(100)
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

    private fun ptyRequest(reply: Messenger, data: Bundle, operation: Int) {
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
                        putSerializable("session", entry.session)
                    }
                } else {
                    val replyData = Bundle(data)
                    scope.launch {
                        pty.history.awaitData(offset, timeoutMs = 1_500L) { entry.active && !destroyed }
                        val chunk = pty.history.read(offset)
                        respond(reply, replyData) {
                            putLong("start", chunk.start); putLong("end", chunk.end); putLong("next", chunk.next)
                            putBoolean("gap", chunk.gap); putByteArray("bytes", chunk.bytes)
                            putSerializable("session", entry.session)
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

    private suspend fun executePty(entry: Entry, pty: RuntimeHostPty, distro: LinuxTerminalRuntime?,
        policy: LinuxExecPolicy, cwd: String?, rows: Int, cols: Int) {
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
                entry.session.kind == RuntimeHostKind.TERMUX_PTY -> RuntimeEnvironments.appRuntime(this)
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
                    runtime.ptyLaunch(directory, null, false, null, cols, rows)
                }
                is RuntimeEnvironment.IndependentLinux -> runtime.plan(runtime.terminalRequest(
                    cwd?.let { RuntimeEnvironments.projectPathForRuntime(this, runtime, it) } ?: runtime.homePath))
                else -> AndroidHostRuntime.terminalLaunch(this, cwd)
            }
            executor = linux?.executorSelection()?.executor?.id ?: entry.session.executor
            if (entry.stop || destroyed) { phase = RuntimeHostPhase.CANCELLED; return }
            val id = RustTerminalRuntime.newId()
            recordId = id
            journal.write(entry.session.copy(executionId = id, executor = executor))
            val handle = RuntimeExecutions.start(id, runtime.id, RuntimeExecutionOwner(RuntimeExecutionRole.HOST_PTY)) {
                RustProcessRuntime.start(this, listOf(plan.executable) + plan.args.drop(1), java.io.File(plan.cwd),
                    plan.environment.associate { it.substringBefore('=') to it.substringAfter('=') },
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
            val probe = scope.launch {
                while (handle.process.isAlive && !entry.stop) {
                    val observed = runCatching { RustTerminalRuntime.inspect(this@RuntimeHostService, id) }.getOrNull()
                    if (observed?.phase == RuntimeExecutionPhase.RUNNING) {
                        main.post {
                            if (entry.active && !entry.stop) {
                                entry.session = entry.session.copy(phase = RuntimeHostPhase.RUNNING)
                                publish()
                            }
                        }
                        break
                    }
                    delay(250)
                }
            }
            val outputComplete = try {
                drainRuntimePtyOutput(handle.process, pty.history).also { code = handle.process.exitValue() }
            } finally { probe.cancel() }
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
                        while (handle.process.isAlive && !destroyed) delay(100)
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
                executionId = finalId, executor = executor)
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

    private fun stopEntry(entry: Entry) {
        if (!entry.active || entry.session.packageAction != null) return
        entry.stop = true
        entry.session = entry.session.copy(phase = RuntimeHostPhase.STOPPING)
        entry.execution?.let { execution -> scope.launch { runCatching { execution.terminateTree() } } }
        publish()
    }

    private fun addClient(client: Messenger) {
        val binder = client.binder
        if (binder in clients) return
        require(clients.size < 8) { "Too many runtime clients" }
        val death = IBinder.DeathRecipient { main.post { removeClient(binder) } }
        binder.linkToDeath(death, 0)
        clients[binder] = client to death
        clientEnvironments[binder] = mutableSetOf()
    }
    private fun removeClient(binder: IBinder) {
        clients.remove(binder)?.let { runCatching { binder.unlinkToDeath(it.second, 0) } }
        clientEnvironments.remove(binder)
        inspections.remove(binder)?.forEach { it.cancel() }
        reconcileDns()
        // Client death is not cancellation of its foreground jobs.
    }

    private fun reconcileDns() {
        desiredDns.set(clientEnvironments.values.flatten().toSet() +
            jobs.values.filter { it.active }.mapNotNull { it.distro })
        if (!destroyed) scope.launch { LinuxGuestDns.retainOnly { desiredDns.get() } }
    }
    private fun send(client: Messenger, what: Int, data: Bundle) {
        try { client.send(Message.obtain(null, what).apply { this.data = data }) }
        catch (_: Exception) { removeClient(client.binder) }
    }
    private fun respond(client: Messenger, request: Bundle, fill: Bundle.() -> Unit) =
        send(client, RuntimeHostProtocol.REPLY, RuntimeHostProtocol.envelope(request.getString("token").orEmpty()).apply(fill))
    private fun current(): RuntimeHostSnapshot {
        // Keep active sessions first and recent finished sessions next without sorting the entire history.
        val active = jobs.values.filter { it.active }.asReversed()
        val recent = java.util.ArrayDeque<Entry>(8)
        val remaining = (8 - active.size).coerceAtLeast(0)
        if (remaining > 0) for (entry in jobs.values) {
            if (entry.active) continue
            if (recent.size == remaining) recent.removeFirst()
            recent.addLast(entry)
        }
        return RuntimeHostSnapshot(generation, android.os.Process.myPid(), foreground, wake?.isHeld == true,
            active.size, (active.take(8) + recent.toList().asReversed()).map { it.session })
    }
    private fun sendSnapshot(client: Messenger, snapshot: RuntimeHostSnapshot = current()) = send(client, RuntimeHostProtocol.SNAPSHOT,
        RuntimeHostProtocol.envelope().apply { putSerializable("snapshot", snapshot) })
    private fun sendDns(client: Messenger, distro: LinuxTerminalRuntime, state: LinuxDnsState?) =
        send(client, RuntimeHostProtocol.DNS_STATE, RuntimeHostProtocol.envelope().apply {
            putString("distro", distro.name); putSerializable("state", state)
        })

    private fun dnsRequest(reply: Messenger, data: Bundle) {
        val operation = data.getString("operation")
        if (operation == "observe-termux") {
            val binder = reply.binder
            require(binder in clients) { "Runtime client is not registered" }
            scope.launch(dnsDispatcher) {
                val result = runCatching { LinuxGuestDns.observeTermux(this@RuntimeHostService) }
                main.post {
                    if (!destroyed && binder in clients) respond(reply, data) {
                        result.exceptionOrNull()?.let { putString("error", it.message.orEmpty().take(512)) }
                    }
                }
            }
            return
        }
        if (operation == "prepare-termux-launch") {
            val binder = reply.binder
            require(binder in clients) { "Runtime client is not registered" }
            scope.launch(Dispatchers.IO) {
                val result = runCatching { LinuxGuestDns.prepareTermuxLaunchProxy(this@RuntimeHostService) }
                main.post {
                    if (!destroyed && binder in clients) respond(reply, data) {
                        result.fold({ putString("https_proxy", it) },
                            { putString("error", "Android HTTPS transport unavailable: " + it.javaClass.simpleName) })
                    }
                }
            }
            return
        }
        val distro = LinuxTerminalRuntime.valueOf(checkNotNull(data.getString("distro")))
        val servers = data.getStringArrayList("servers")
        require(servers == null || servers.size <= 3 && servers.all { it.length <= 128 })
        val binder = reply.binder
        require(binder in clients) { "Runtime client is not registered" }
        if (operation == "unregister") {
            clientEnvironments[binder]?.remove(distro)
            reconcileDns()
            respond(reply, data) {}
            return
        }
        if (clientEnvironments[binder]?.add(distro) == true) reconcileDns()
        if (operation == "inspect") require(inspections.values.sumOf { it.size } < 4) { "Too many inspections" }
        val work = scope.launch(if (operation == "inspect") Dispatchers.IO else dnsDispatcher,
            start = CoroutineStart.LAZY) {
            val result = runCatching {
                Bundle().apply {
                    if (operation == "inspect") {
                        putSerializable("report", LinuxNetworkDiagnostics.inspect(this@RuntimeHostService, distro,
                            LinuxExecPolicy.valueOf(checkNotNull(data.getString("policy")))))
                    } else if (operation == "prepare-launch") {
                        putString("https_proxy", LinuxGuestDns.prepareLaunchProxy(this@RuntimeHostService, distro))
                    } else {
                        val state = when (operation) {
                            "prepare" -> LinuxGuestDns.prepare(this@RuntimeHostService, distro)
                            "configure" -> LinuxGuestDns.configure(this@RuntimeHostService, distro, servers)
                            "guest" -> LinuxGuestDns.guest(this@RuntimeHostService, distro)
                            "android" -> LinuxGuestDns.guest(this@RuntimeHostService, distro, androidTransport = true)
                            "takeover" -> LinuxGuestDns.takeover(this@RuntimeHostService, distro, servers)
                            "restore" -> LinuxGuestDns.restore(this@RuntimeHostService, distro)
                            else -> error("Unknown DNS operation")
                        }
                        putSerializable("state", state)
                    }
                }
            }
            main.post {
                if (!destroyed && binder in clients) respond(reply, data) {
                    result.fold({ putAll(it) }, { putString("error", it.message.orEmpty().take(512)) })
                }
                reconcileDns()
            }
        }
        if (operation == "inspect") {
            inspections.getOrPut(binder) { mutableSetOf() }.add(work)
            work.invokeOnCompletion { main.post { inspections[binder]?.remove(work) } }
        }
        work.start()
    }

    private fun promote() {
        val manager = checkNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            getString(ai.antigem.core.runtime.R.string.runtime_host_notification_channel), NotificationManager.IMPORTANCE_LOW))
        if (!foreground) {
            val count = jobs.values.count { it.active }
            startForeground(NOTIFICATION, notification(count))
            foreground = true
            notifiedActiveCount = count
        }
    }

    private fun notification(activeCount: Int): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, RuntimeHostService::class.java).apply {
            action = RuntimeHostProtocol.NOTIFICATION_STOP
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(ai.antigem.core.runtime.R.string.runtime_host_notification_title))
            .setContentText(getString(ai.antigem.core.runtime.R.string.runtime_host_notification_count, activeCount))
            .setOngoing(true).addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,
                getString(ai.antigem.core.runtime.R.string.runtime_host_notification_stop), stop).build()).build()
    }

    private fun syncWake() {
        val needed = foreground && jobs.values.any { it.active }
        runCatching {
            if (needed) {
                if (wake == null) wake = checkNotNull(getSystemService(PowerManager::class.java))
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Agclio:runtime").apply { setReferenceCounted(false) }
                if (wake?.isHeld != true) wake?.acquire()
            } else if (wake?.isHeld == true) wake?.release()
        }
    }

    private fun publish() {
        if (destroyed) return
        syncWake()
        if (foreground) {
            val count = jobs.values.count { it.active }
            if (notifiedActiveCount != count) runCatching {
                getSystemService(NotificationManager::class.java)?.let { manager ->
                    manager.notify(NOTIFICATION, notification(count))
                    notifiedActiveCount = count
                }
            }
        }
        if (clients.isNotEmpty()) {
            val snapshot = current()
            if (snapshot != lastPublishedSnapshot) {
                lastPublishedSnapshot = snapshot
                clients.values.toList().forEach { sendSnapshot(it.first, snapshot) }
            }
        } else {
            lastPublishedSnapshot = null
        }
    }

    private fun idleIfNeeded() {
        if (jobs.values.any { it.active }) return
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            notifiedActiveCount = null
        }
        syncWake()
        publish()
        if (startedId != 0) { stopSelfResult(startedId); startedId = 0 }
    }

    override fun onTaskRemoved(rootIntent: Intent?) { super.onTaskRemoved(rootIntent) }

    override fun onDestroy() {
        destroyed = true
        val interrupted = jobs.values.any { it.active } || inspections.values.any { it.isNotEmpty() }
        jobs.values.forEach { it.stop = true; runCatching { it.execution?.terminateTree() } }
        scope.cancel()
        LinuxGuestDns.stop()
        clients.keys.toList().forEach(::removeClient)
        runCatching { if (wake?.isHeld == true) wake?.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
        // A destroyed service with work cannot leave a live parent PID behind.
        // Only this private process exits; the existing Rust parent guard
        // remains the final cleanup path. Idle bound-only instances need not exit.
        if (interrupted) android.os.Process.killProcess(android.os.Process.myPid())
    }

    companion object {
        private const val CHANNEL = "agclio-runtime"
        private const val NOTIFICATION = 8807
        fun isRuntimeProcess(context: Context): Boolean =
            Application.getProcessName() == context.packageName + ":runtime"
    }
}
