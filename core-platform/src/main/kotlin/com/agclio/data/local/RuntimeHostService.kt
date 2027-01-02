package com.agclio.data.local

import com.agclio.data.notification.AppNotificationChannels
import android.app.Application
import android.app.Notification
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
import android.os.SystemClock
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first

/** Private :runtime process. Owns explicit commands and PTYs, and the Android/Guest DNS writer. Rust remains the reaper. */
class RuntimeHostService : Service() {
    internal val generation = UUID.randomUUID().toString()
    internal val main = Handler(Looper.getMainLooper())
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val claims = RuntimeHostRequests()
    internal val clients = LinkedHashMap<IBinder, Pair<Messenger, IBinder.DeathRecipient>>()
    internal val jobs = LinkedHashMap<String, Entry>()
    internal val journal by lazy { RuntimeHostJournal(this) }
    internal val dnsDispatcher = Dispatchers.IO.limitedParallelism(1)
    internal var foreground = false
    private var notifiedActiveCount: Int? = null
    private var lastPublishedSnapshot: RuntimeHostSnapshot? = null
    private var startedId = 0
    // Main-Handler state; the Rust process handle lives only in this Service.
    private var bridgeOwnerRequest: String? = null
    private var bridgePhase = RuntimeSharedBridgePhase.IDLE
    private var bridgeSession: RustLocalBridge.Session? = null
    private var bridgeError: String? = null
    private var bridgeController: IBinder? = null
    private var bridgeControllerExecutorRevision: Long? = null
    private var bridgeExecutorEpoch = 0L
    private var bridgeIdleConfirmed = false
    private var bridgeIdleSinceMs: Long? = null
    private var bridgeIdleRetireRequested = false
    private val exitAdmission = RuntimeExitAdmission()
    private var stoppingLocalWork: Deferred<String?>? = null
    private data class BridgePublication(val request: String?, val phase: RuntimeSharedBridgePhase,
        val nativeGeneration: String?, val detail: String?)
    private var bridgePublication: BridgePublication? = null

    private fun bridgeActive() = bridgePhase == RuntimeSharedBridgePhase.STARTING ||
        bridgePhase == RuntimeSharedBridgePhase.RUNNING || bridgePhase == RuntimeSharedBridgePhase.STOPPING
    private fun activeCount() = jobs.values.count { it.active } + if (bridgeActive()) 1 else 0
    @Volatile internal var destroyed = false
        private set
    internal val clientEnvironments = mutableMapOf<IBinder, MutableSet<LinuxTerminalRuntime>>()
    internal val inspections = mutableMapOf<IBinder, MutableSet<Job>>()
    internal val desiredDns = java.util.concurrent.atomic.AtomicReference<Set<LinuxTerminalRuntime>>(emptySet())
    private val wakeCoordinator by lazy { RuntimeHostWakeCoordinator(AndroidRuntimeHostWakeLocks(this)) }
    private var dnsJob: Job? = null
    private var lastDns = emptyMap<LinuxTerminalRuntime, LinuxDnsState>()

    internal class Entry(@Volatile var session: RuntimeHostSession, val distro: LinuxTerminalRuntime? = null) {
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
                        sendBridgeState(reply)
                        lastDns.forEach { (distro, state) -> sendDns(reply, distro, state) }
                        val restored = data.getStringArrayList("dnsSubscriptions").orEmpty()
                            .mapNotNull { name -> LinuxTerminalRuntime.entries.firstOrNull { it.name == name } }
                            .toSet()
                        clientEnvironments[reply.binder]?.addAll(restored)
                        val restoreTermux = data.getBoolean("observeTermux")
                        if (restored.isNotEmpty() || restoreTermux) {
                            reconcileDns()
                            scope.launch(dnsDispatcher) {
                                if (restoreTermux) runCatching { LinuxGuestDns.observeTermux(this@RuntimeHostService) }
                                    .onFailure { android.util.Log.w("RuntimeHostService", "Termux DNS subscription restoration unavailable", it) }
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
                    RuntimeHostProtocol.BRIDGE_QUERY -> {
                        require(reply.binder in clients) { "Bridge client is not registered" }
                        respond(reply, data) { putBridgeOwner() }
                    }
                    RuntimeHostProtocol.BRIDGE_ACTIVITY -> {
                        require(reply.binder in clients && data.getString("generation") == generation &&
                            data.getString("ownerRequest") == bridgeOwnerRequest &&
                            bridgePhase == RuntimeSharedBridgePhase.RUNNING) { "Bridge selection owner changed" }
                        check(bridgeController == null || bridgeController == reply.binder) { "Another Android client owns the activity channel" }
                        val previous = checkNotNull(RuntimeSharedBridgeScope.selected.value)
                        val selection = RuntimeSharedBridgeScope.receive(data, previous)
                        val oldSource = bridgeControllerExecutorRevision
                        selection.confirm(this@RuntimeHostService)
                        if (previous.runtimeId != selection.runtimeId || previous.executor != selection.executor ||
                            previous.installIdentity != selection.installIdentity || oldSource != null && oldSource != selection.executorRevision) {
                            bridgeExecutorEpoch++
                        }
                        bridgeController = reply.binder
                        bridgeControllerExecutorRevision = selection.executorRevision
                        val updated = selection.copy(executorRevision = bridgeExecutorEpoch)
                        RuntimeSharedBridgeScope.selected.value = updated
                        if (updated != previous) {
                            bridgeIdleConfirmed = false
                            bridgeIdleSinceMs = null
                        }
                        // Re-promote FGS cleanly when returning to foreground after tombstone idle release.
                        if (updated.foreground && !foreground && bridgeActive()) {
                            runCatching { promote() }
                        }
                        syncWake()
                        respond(reply, data) { putBridgeOwner() }
                    }
                    RuntimeHostProtocol.BRIDGE_RELEASE_ACTIVITY -> {
                        require(reply.binder in clients && data.getString("generation") == generation &&
                            data.getString("ownerRequest") == bridgeOwnerRequest)
                        if (bridgeController == reply.binder) {
                            bridgeController = null
                            bridgeControllerExecutorRevision = null
                            RuntimeSharedBridgeScope.background()
                        }
                        respond(reply, data) { putBridgeOwner() }
                    }
                    RuntimeHostProtocol.BRIDGE_HOST_CALL -> callBridgeHost(reply, data)
                    RuntimeHostProtocol.BRIDGE_STOP -> {
                        require(reply.binder in clients && data.getString("generation") == generation) {
                            "Bridge service generation changed"
                        }
                        require(data.getString("ownerRequest") != null &&
                            bridgeOwnerRequest == data.getString("ownerRequest")) { "Bridge owner changed" }
                        stopBridge()
                        respond(reply, data) { putBridgeOwner() }
                    }
                    RuntimeHostProtocol.EXIT_STOP -> {
                        require(reply.binder in clients && data.getString("generation") == generation) {
                            "Runtime service generation changed"
                        }
                        require(jobs.values.none { it.active && it.session.packageAction != null }) {
                            "A system package transaction is still active; wait for it to finish"
                        }
                        val exit = stopLocalWork()
                        scope.launch(Dispatchers.Main.immediate) {
                            val error = exit.await()
                            if (!destroyed && reply.binder in clients) respond(reply, data) {
                                if (error != null) putString("error", error)
                                else {
                                    putBoolean("exitConfirmed", true)
                                    putString("runtimeGeneration", generation)
                                }
                            }
                            idleIfNeeded()
                        }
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
        // The private execution process has separate Kotlin singletons. Its
        // broker must initialize native capabilities before accepting requests.
        RustClaudeRuntime.initialize(applicationContext)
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
            val exit = stopLocalWork()
            scope.launch(Dispatchers.Main.immediate) {
                exit.await()?.let { android.util.Log.w("RuntimeHostService", it) }
                idleIfNeeded()
            }
            return START_NOT_STICKY
        }
        if (intent?.action == RuntimeHostProtocol.BRIDGE_START) {
            startBridge(intent)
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
            require(intent.getStringExtra("generation") == generation &&
                exitAdmission.permitsStart(intent.getLongExtra(RuntimeHostProtocol.ADMISSION_TIME, -1L))) {
                "Old or stopped runtime admission; command not replayed"
            }
            val id = checkNotNull(intent.getStringExtra("requestId"))
            require(RuntimeHostProtocol.validId(id))
            if (claims.contains(id)) { publish(); idleIfNeeded(); return START_NOT_STICKY }
            val interactive = intent.getBooleanExtra("pty", false)
            val termuxPty = intent.getBooleanExtra("termuxPty", false)
            val packageAction = intent.getStringExtra("packageAction")?.let(LinuxSystemManagement.Action::valueOf)
            val packageName = intent.getStringExtra("packageName").orEmpty()
            val packageTargetIdentity = intent.getStringExtra("packageTargetIdentity")
            val command = intent.getStringExtra("command")
            val runOwned = intent.getBooleanExtra("runOwned", false)
            val runProfile = intent.getStringExtra("runProfile")
            require(!runOwned || interactive && packageAction == null && runProfile != null &&
                runProfile == AgentPersistentStorage.normalizeProfile(runProfile))
            if (!interactive || runOwned) require(!command.isNullOrBlank() && '\u0000' !in command &&
                (runOwned || command.toByteArray().size <= RuntimeHostProtocol.MAX_COMMAND))
            else require(command == null)
            val distro = intent.getStringExtra("distro")?.let(LinuxTerminalRuntime::valueOf)
            require(!termuxPty || (interactive && distro == null && packageAction == null))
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
            val entry = Entry(RuntimeHostSession(id, generation, if (termuxPty) "termux" else distro?.container ?: "android",
                if (termuxPty) "Termux" else if (distro == null) "Android" else when (policy) {
                    LinuxExecPolicy.AGCLIO_RT -> "Agclio-RT"
                    LinuxExecPolicy.BURROW -> "Burrow"
                    LinuxExecPolicy.ROOT -> "Root"
                    LinuxExecPolicy.DEFAULT -> "Crest"
                },
                android.os.Process.myPid(), RuntimeHostPhase.STARTING,
                kind = if (!interactive) RuntimeHostKind.COMMAND else
                    if (termuxPty) RuntimeHostKind.TERMUX_PTY else if (distro == null) RuntimeHostKind.ANDROID_PTY else RuntimeHostKind.LINUX_PTY,
                rows = rows, cols = cols, packageAction = packageAction?.name,
                packageName = packageName.takeIf { packageAction != null }, runOwned = runOwned, runProfile = runProfile.takeIf { runOwned }), distro)
            if (interactive) entry.pty = RuntimeHostPty()
            jobs[id] = entry
            reconcileDns()
            publish()
            scope.launch {
                if (interactive) executePty(entry, checkNotNull(entry.pty), distro, policy, cwd, rows, cols, command, runProfile.takeIf { runOwned })
                else execute(entry, checkNotNull(command), distro, policy, packageTargetIdentity)
            }
        } catch (failure: Exception) {
            val id = intent?.getStringExtra("requestId")
            if (id != null && RuntimeHostProtocol.validId(id) && !claims.contains(id) &&
                intent?.getStringExtra("generation") == generation && claims.claim(id)) {
                jobs[id] = Entry(RuntimeHostSession(id, generation, "unknown", "unknown",
                    android.os.Process.myPid(), RuntimeHostPhase.FAILED, runOwned = intent?.getBooleanExtra("runOwned", false) == true, runProfile = intent?.getStringExtra("runProfile"), finishedAt = System.currentTimeMillis(), detail =
                        (if (promoted) failure.message.orEmpty() else
                            "Runtime foreground promotion failed (${failure.javaClass.simpleName}): " + failure.message.orEmpty()).take(512)))
                    .apply { active = false }
                jobs[id]?.session?.takeIf { it.runOwned }?.let { record ->
                    scope.launch { runCatching { journal.write(record) } }
                }
            }
            publish()
            idleIfNeeded()
        }
        return START_NOT_STICKY
    }

    private fun Bundle.putBridgeOwner() {
        putString("generation", generation)
        putString("ownerRequest", bridgeOwnerRequest)
        putString("bridgePhase", bridgePhase.name)
        putString("errorDetail", bridgeError)
        bridgeSession?.takeIf { bridgePhase == RuntimeSharedBridgePhase.RUNNING && it.isAlive }?.let { owner ->
            putString("baseUrl", owner.baseUrl)
            putString("authHeaderName", owner.authHeaderName)
            putString("bridgeGeneration", owner.generation)
            putStringArrayList("capabilities", ArrayList(owner.capabilities))
            owner.unixSocketPath?.let { putString("unixSocketPath", it) }
        }
    }

    private fun sendBridgeState(client: Messenger) = send(client, RuntimeHostProtocol.BRIDGE_STATE,
        RuntimeHostProtocol.envelope().apply { putBridgeOwner() })

    private fun callBridgeHost(reply: Messenger, data: Bundle) {
        val owner = checkNotNull(bridgeSession)
        val selected = checkNotNull(RuntimeSharedBridgeScope.selected.value)
        require(reply.binder in clients && data.getString("generation") == generation &&
            data.getString("ownerRequest") == bridgeOwnerRequest &&
            data.getString("bridgeGeneration") == owner.generation &&
            data.getString("profile") == selected.profile &&
            bridgePhase == RuntimeSharedBridgePhase.RUNNING) { "Android host control scope changed" }
        val payload = checkNotNull(data.getString("payload"))
        require(payload.toByteArray(Charsets.UTF_8).size <= RuntimeHostProtocol.BRIDGE_PAYLOAD_BYTES)
        val kind = checkNotNull(data.getString("kind"))
        val profile = selected.profile
        scope.launch {
            val result = runCatching {
                // Browser ticket authorizes this host/profile only. A model's runtime
                // and native turn are bound later by Rust, not the selected Linux UI.
                if (kind != "browserTicket") {
                    selected.confirm(this@RuntimeHostService)
                    check(RuntimeSharedBridgeScope.selected.value?.let {
                        it.profile == profile && it.runtimeId == selected.runtimeId &&
                        it.executorRevision == selected.executorRevision && it.installIdentity == selected.installIdentity
                    } == true) { "Android host control scope changed" }
                } else {
                    check(RuntimeSharedBridgeScope.selected.value?.profile == profile) { "Android browser profile changed" }
                }
                val body = org.json.JSONObject(payload)
                when (kind) {
                    "voiceEndpoint" -> owner.bindVoiceEndpoint(profile, body.getString("slot"),
                        body.getString("leaseId"), body.optJSONObject("endpoint"))
                    "phoneTicket" -> owner.phoneTicket(profile)
                    "browserTicket" -> owner.browserTicket(profile)
                    "voiceDevice" -> owner.publishVoiceDevice(profile, body)
                    "voiceWorkerPrepare", "voiceWorkerSend", "voiceWorkerSource" -> owner.voiceWorker(profile,
                        VoiceWorkerCommand.entries.single { it.hostName == kind }, body.also {
                            require(it.getString("profile") == profile && it.getString("runtimeId") == selected.runtimeId) })
                    "scheduleExecute" -> owner.executeScheduledTurn(profile, body)
                    "scheduleCancel" -> owner.cancelScheduledTurn(profile, body.getString("runId"))
                    "deviceTokenUsage" -> owner.deviceTokenUsage(profile, body)
                    "externalMcp" -> {
                        require(body.getString("profile") == profile && body.getString("runtimeId") == selected.runtimeId &&
                            body.getLong("executorRevision") == selected.executorRevision &&
                            body.getString("installIdentity") == selected.installIdentity) {
                            "Local MCP owner changed"
                        }
                        owner.externalMcp(profile, body)
                    }
                    else -> error("Unsupported Android host control action")
                }.toString().also {
                    check(it.toByteArray(Charsets.UTF_8).size <= RuntimeHostProtocol.BRIDGE_PAYLOAD_BYTES) {
                        "Native host control receipt is too large"
                    }
                }
            }
            withContext(Dispatchers.Main.immediate) {
                if (!destroyed && reply.binder in clients) respond(reply, data) {
                    if (bridgeSession !== owner || bridgePhase != RuntimeSharedBridgePhase.RUNNING ||
                        (kind == "browserTicket" && RuntimeSharedBridgeScope.selected.value?.profile != profile))
                        putString("error", "Android host owner changed before receipt")
                    else result.fold({ putString("payload", it) }, { putString("error", it.message.orEmpty().take(512)) })
                }
            }
        }
    }

    /** Started only by an explicit Android foreground admission. Reattachment
     * never installs, replays a request, or starts another Bridge. */
    private fun startBridge(intent: Intent) {
        val requested = intent.getStringExtra("requestId")
        val relevant = intent.getIntExtra("version", 0) == RuntimeHostProtocol.VERSION &&
            intent.getStringExtra("generation") == generation && RuntimeHostProtocol.validId(requested)
        try {
            promote()
            if (!relevant || bridgeActive() ||
                !exitAdmission.permitsStart(intent.getLongExtra(RuntimeHostProtocol.ADMISSION_TIME, -1L))) {
                idleIfNeeded()
                return
            }
            val id = checkNotNull(requested)
            if (!claims.claim(id)) { idleIfNeeded(); return }
            val selection = RuntimeSharedBridgeScope.receive(intent.extras ?: Bundle.EMPTY)
            selection.confirm(this)
            bridgeOwnerRequest = id
            bridgeController = null
            bridgeControllerExecutorRevision = null
            bridgeExecutorEpoch = 0L
            RuntimeSharedBridgeScope.selected.value = selection.copy(executorRevision = bridgeExecutorEpoch)
            bridgePhase = RuntimeSharedBridgePhase.STARTING
            bridgeIdleConfirmed = false
            bridgeIdleRetireRequested = false
            bridgeError = null
            publish()
            scope.launch {
                var launched: RustLocalBridge.Session? = null
                try {
                    val owner = RustLocalBridge.start(this@RuntimeHostService)
                    launched = owner
                    // Configure only the process-local connection, never write
                    // Android's saved endpoint or copy private Host auth to UI.
                    com.agclio.data.preferences.AuthPreferences.getInstance(this@RuntimeHostService)
                    com.agclio.data.preferences.AuthPreferences.currentRemoteMode = false
                    com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl = owner.baseUrl
                    com.agclio.data.preferences.AuthPreferences.currentHubUrl = com.agclio.data.preferences.AuthPreferences.DEFAULT_HUB_URL
                    if ("device-token-usage-v1" in owner.capabilities) {
                        // Seed the real previously chosen privacy setting once, before the
                        // host accepts foreground or background native work. Do not read or
                        // send the old checkpoints, and never substitute a default opt-in.
                        try {
                            val oldStats = getSharedPreferences("token_usage_stats", MODE_PRIVATE)
                            val started = oldStats.getLong("collection_start_ms", 0L)
                                .takeIf { it > 0 && !oldStats.getString("checkpoint_salt", null).isNullOrBlank() }
                            owner.deviceTokenUsage(selection.profile, org.json.JSONObject()
                                .put("operation", "seed").put("collectionStartedAtMs", started ?: org.json.JSONObject.NULL))
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A private-ledger issue must never prevent opening or logging
                            // into the native CLI. A missing seed defaults to collection off.
                            android.util.Log.w("RuntimeHostService", "Local token statistics were not initialized")
                        }
                    }
                    loadStartupProviderSelection(this@RuntimeHostService, owner)
                    val accepted = withContext(Dispatchers.Main.immediate) {
                        if (destroyed || bridgeOwnerRequest != id ||
                            bridgePhase != RuntimeSharedBridgePhase.STARTING) false else {
                            check(LocalServerManager.rustHost == null) { "App to service Bridge handoff is not isolated" }
                            bridgeSession = owner
                            LocalServerManager.rustHost = owner
                            LocalServerManager.teamHost.value = owner.takeIf { "mcp-team" in owner.capabilities }
                            LocalServerManager.publishRustHostStatus(LocalServerStatus.Running())
                            bridgePhase = RuntimeSharedBridgePhase.RUNNING
                            publish()
                            true
                        }
                    }
                    if (accepted) coroutineScope {
                        val operations = launch {
                            LocalServerManager.serveSessionHostRequests(applicationContext, owner)
                        }
                        val idle = launch {
                            while (owner.isAlive) {
                                val currentScope = RuntimeSharedBridgeScope.selected.value
                                // Zero timer wakeups while in foreground or already yielded to Android's cgroup freezer.
                                if (currentScope == null || currentScope.foreground) {
                                    RuntimeSharedBridgeScope.selected.first { it != null && !it.foreground }
                                    continue
                                }
                                val parkedInTombstone = withContext(Dispatchers.Main.immediate) {
                                    bridgeIdleConfirmed && !foreground && jobs.values.none { it.active }
                                }
                                if (parkedInTombstone) {
                                    RuntimeSharedBridgeScope.selected.first { it == null || it.foreground || it != currentScope }
                                    continue
                                }
                                delay(5_000)
                                val before = RuntimeSharedBridgeScope.selected.value ?: continue
                                if (before.foreground) continue
                                val idle = readBackgroundIdleReceipt(before.foreground) {
                                    try { owner.call("/api/v2/runtime/lifecycle").optJSONObject("hostIdle") }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { null }
                                }
                                val hostIdleConfirmed = !before.foreground && !platformHostHasActiveWork() &&
                                    idle?.optBoolean("freshHostObservation") == true &&
                                    idle.optString("profile") == before.profile && idle.optBoolean("canRelease")
                                val mayRetire = idle?.optBoolean("canRetire") == true
                                val retire = withContext(Dispatchers.Main.immediate) {
                                    if (destroyed || bridgeOwnerRequest != id || bridgeSession !== owner ||
                                        bridgePhase != RuntimeSharedBridgePhase.RUNNING ||
                                        RuntimeSharedBridgeScope.selected.value != before) false
                                    else {
                                        // Active background turns, commands, team work, or PTY jobs ALWAYS keep FGS + WakeLock.
                                        val fullyIdle = hostIdleConfirmed && jobs.values.none { it.active }
                                        bridgeIdleConfirmed = fullyIdle
                                        val now = SystemClock.elapsedRealtime()
                                        if (!fullyIdle) {
                                            bridgeIdleSinceMs = null
                                            bridgeIdleRetireRequested = false
                                            publish()
                                            false
                                        } else {
                                            val idleSince = bridgeIdleSinceMs ?: now.also { bridgeIdleSinceMs = it }
                                            val idleLongEnough = now - idleSince >= 15_000L
                                            val readyToRetire = idleLongEnough && mayRetire
                                            bridgeIdleRetireRequested = readyToRetire
                                            if (!readyToRetire && idleLongEnough && foreground) {
                                                // Drop FGS without killing the Bridge or focused CLI so Android's
                                                // cgroup v2 freezer (tombstone) can freeze the idle tree at 0% CPU.
                                                stopForeground(STOP_FOREGROUND_REMOVE)
                                                foreground = false
                                                notifiedActiveCount = null
                                            }
                                            if (!readyToRetire) publish()
                                            readyToRetire
                                        }
                                    }
                                }
                                if (retire) {
                                    // Recheck at the Rust owner and close its admission atomically.
                                    // Never turn a stale idle snapshot into an explicit forced stop.
                                    val accepted = try { owner.retireIfIdle(before.profile) }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (_: Exception) { false }
                                    withContext(Dispatchers.Main.immediate) {
                                        if (!destroyed && bridgeOwnerRequest == id && bridgeSession === owner) {
                                            bridgeIdleRetireRequested = accepted
                                            if (accepted) bridgePhase = RuntimeSharedBridgePhase.STOPPING
                                            else {
                                                bridgeIdleConfirmed = false
                                                bridgeIdleSinceMs = null
                                            }
                                            publish()
                                        }
                                    }
                                }
                            }
                        }
                        try { owner.awaitExit() } finally { operations.cancel(); idle.cancel() }
                    } else owner.shutdown()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    android.util.Log.e("RuntimeHostService", "Native Bridge startup failed (request=$id)", failure)
                    val detail = failure.message?.trim()?.takeIf { it.isNotEmpty() }?.take(512)
                        ?: "Native Bridge startup or cleanup was not confirmed (${failure.javaClass.simpleName})"
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        if (!destroyed && bridgeOwnerRequest == id) bridgeError = detail
                    }
                } finally {
                    // A service destruction/cancel cannot leave an unclaimed
                    // process running; the native installation lock is final.
                    if (launched?.processExited == false) withContext(NonCancellable) {
                        runCatching { checkNotNull(launched).shutdown() }
                    }
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        if (!destroyed && bridgeOwnerRequest == id && launched?.processExited != false) {
                            val requested = bridgePhase == RuntimeSharedBridgePhase.STOPPING || bridgeIdleRetireRequested
                            bridgeIdleRetireRequested = false
                            bridgeSession = null
                            bridgeController = null
                            bridgeControllerExecutorRevision = null
                            RuntimeSharedBridgeScope.selected.value = null
                            if (LocalServerManager.rustHost === launched) {
                                LocalServerManager.rustHost = null
                                LocalServerManager.teamHost.value = null
                                LocalServerManager.publishRustHostStatus(LocalServerStatus.Idle)
                            }
                            if (requested && launched?.confirmedCleanExit == true) {
                                bridgePhase = RuntimeSharedBridgePhase.IDLE
                                bridgeError = null
                            } else {
                                bridgePhase = RuntimeSharedBridgePhase.FAILED
                                bridgeError = bridgeError ?: "Native Bridge exited"
                            }
                            publish()
                            idleIfNeeded()
                        }
                    }
                }
            }
        } catch (failure: Exception) {
            android.util.Log.e("RuntimeHostService", "Native Bridge admission failed (request=$requested)", failure)
            if (relevant && !bridgeActive()) {
                bridgeOwnerRequest = requested
                bridgePhase = RuntimeSharedBridgePhase.FAILED
                bridgeError = failure.message?.trim()?.takeIf { it.isNotEmpty() }?.take(512)
                    ?: "Android did not admit the native Bridge foreground service (${failure.javaClass.simpleName})"
            }
            publish()
            idleIfNeeded()
        }
    }

    /** One stop transaction for both notifications and the application Exit.
     * No package transaction is interrupted; no stale foreground Intent can
     * resurrect a stopped generation. */
    private fun stopLocalWork(): Deferred<String?> {
        stoppingLocalWork?.takeIf { it.isActive }?.let { return it }
        exitAdmission.begin(SystemClock.elapsedRealtime())
        val wasActive = bridgeActive()
        val owner = bridgeOwnerRequest
        val targets = jobs.values.filter { it.active && it.session.packageAction == null }
        targets.forEach(::stopEntry)
        stopBridge()
        return scope.async(Dispatchers.Main.immediate) {
            try {
                val confirmed = withTimeoutOrNull(45_000L) {
                    while (bridgeActive() || targets.any { it.active }) delay(100)
                    runtimeExitBridgeConfirmed(wasActive, owner, bridgeOwnerRequest, bridgePhase) &&
                        targets.none { it.session.phase in setOf(RuntimeHostPhase.LOST, RuntimeHostPhase.UNKNOWN) ||
                            it.execution?.process?.isAlive == true }
                } == true
                if (confirmed) null else "Local runtime exit or native cleanup was not confirmed"
            } finally {
                exitAdmission.finish()
            }
        }.also { stoppingLocalWork = it }
    }

    private fun stopBridge() {
        if (!bridgeActive() || bridgePhase == RuntimeSharedBridgePhase.STOPPING) return
        bridgePhase = RuntimeSharedBridgePhase.STOPPING
        val owner = bridgeSession
        val id = bridgeOwnerRequest
        if (owner != null) scope.launch {
            val stopped = runCatching { owner.shutdown() }.getOrDefault(false)
            if (!stopped) withContext(Dispatchers.Main.immediate) {
                if (!destroyed && bridgeOwnerRequest == id && bridgeSession === owner) {
                    bridgeError = "Native Bridge exit or cleanup was not confirmed"
                    publish()
                }
            }
        }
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
        if (bridgeController == binder || bridgeController == null && clients.isEmpty()) {
            bridgeController = null
            bridgeControllerExecutorRevision = null
            RuntimeSharedBridgeScope.background()
            bridgeIdleConfirmed = false
            if (!destroyed) syncWake()
        }
        clientEnvironments.remove(binder)
        inspections.remove(binder)?.forEach { it.cancel() }
        reconcileDns()
        // Client death is not cancellation of its foreground jobs.
    }

    internal fun reconcileDns() {
        desiredDns.set(clientEnvironments.values.flatten().toSet() +
            jobs.values.filter { it.active }.mapNotNull { it.distro })
        if (!destroyed) scope.launch { LinuxGuestDns.retainOnly { desiredDns.get() } }
    }
    internal fun send(client: Messenger, what: Int, data: Bundle) {
        try { client.send(Message.obtain(null, what).apply { this.data = data }) }
        catch (_: Exception) { removeClient(client.binder) }
    }
    internal fun respond(client: Messenger, request: Bundle, fill: Bundle.() -> Unit) =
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
        return RuntimeHostSnapshot(generation, android.os.Process.myPid(), foreground, wakeCoordinator.isCpuHeld,
            active.size + if (bridgeActive()) 1 else 0, (active.take(8) + recent.toList().asReversed()).map { it.session })
    }
    private fun sendSnapshot(client: Messenger, snapshot: RuntimeHostSnapshot = current()) = send(client, RuntimeHostProtocol.SNAPSHOT,
        RuntimeHostProtocol.envelope().apply { putSerializable("snapshot", snapshot) })
    private fun promote() {
        checkNotNull(AppNotificationChannels.ensureChannel(
            this,
            CHANNEL,
            getString(com.agclio.core.platform.R.string.runtime_host_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ))
        if (!foreground) {
            val count = activeCount()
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
            .setContentTitle(getString(com.agclio.core.platform.R.string.runtime_host_notification_title))
            .setContentText(getString(com.agclio.core.platform.R.string.runtime_host_notification_count, activeCount))
            .setOngoing(true).addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,
                getString(com.agclio.core.platform.R.string.runtime_host_notification_stop), stop).build()).build()
    }

    internal fun noteActiveIo() {
        wakeCoordinator.noteActiveIo(foreground)
    }

    private fun syncWake() {
        val activeJobs = jobs.values.filter { it.active }
        val bridgeWake = runtimeBridgeNeedsWake(bridgePhase,
            RuntimeSharedBridgeScope.selected.value?.foreground == true, bridgeIdleConfirmed)
        val hasNonInteractiveJob = bridgeWake || activeJobs.any { it.pty == null || it.session.runOwned }
        val needed = foreground && (bridgeWake || activeJobs.isNotEmpty())
        wakeCoordinator.sync(needed = needed, hasNonInteractiveJob = hasNonInteractiveJob)
    }

    internal fun publish() {
        if (destroyed) return
        syncWake()
        if (foreground) {
            val count = activeCount()
            if (notifiedActiveCount != count) runCatching {
                getSystemService(NotificationManager::class.java)?.let { manager ->
                    manager.notify(NOTIFICATION, notification(count))
                    notifiedActiveCount = count
                }
            }
        }
        if (clients.isNotEmpty()) {
            val publication = BridgePublication(bridgeOwnerRequest, bridgePhase,
                bridgeSession?.takeIf { it.isAlive }?.generation, bridgeError)
            if (bridgePublication != publication) {
                bridgePublication = publication
                clients.values.toList().forEach { sendBridgeState(it.first) }
            }
            val snapshot = current()
            if (snapshot != lastPublishedSnapshot) {
                lastPublishedSnapshot = snapshot
                clients.values.toList().forEach { sendSnapshot(it.first, snapshot) }
            }
        } else {
            lastPublishedSnapshot = null
            bridgePublication = null
        }
    }

    internal fun idleIfNeeded() {
        if (bridgeActive() || jobs.values.any { it.active } || stoppingLocalWork?.isActive == true) return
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
        val interrupted = bridgeActive() || jobs.values.any { it.active } || inspections.values.any { it.isNotEmpty() }
        jobs.values.forEach { it.stop = true; runCatching { it.execution?.terminateTree() } }
        scope.cancel()
        LinuxGuestDns.stop()
        LinuxHttpsProxy.closeProcessEndpoint()
        clients.keys.toList().forEach(::removeClient)
        wakeCoordinator.releaseAll()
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
