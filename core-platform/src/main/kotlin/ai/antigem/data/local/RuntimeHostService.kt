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
import android.os.SystemClock
import java.util.UUID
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
    // Main-Handler state; the Rust process handle lives only in this Service.
    private var bridgeOwnerRequest: String? = null
    private var bridgePhase = RuntimeSharedBridgePhase.IDLE
    private var bridgeSession: RustLocalBridge.Session? = null
    private var bridgeError: String? = null
    private var bridgeController: IBinder? = null
    private var bridgeControllerExecutorRevision: Long? = null
    private var bridgeExecutorEpoch = 0L
    private var bridgeIdleConfirmed = false
    private var bridgeIdleRetireRequested = false
    private val exitAdmission = RuntimeExitAdmission()
    private var stoppingLocalWork: Deferred<String?>? = null
    private data class BridgePublication(val request: String?, val phase: RuntimeSharedBridgePhase,
        val nativeGeneration: String?, val detail: String?)
    private var bridgePublication: BridgePublication? = null

    private fun bridgeActive() = bridgePhase == RuntimeSharedBridgePhase.STARTING ||
        bridgePhase == RuntimeSharedBridgePhase.RUNNING || bridgePhase == RuntimeSharedBridgePhase.STOPPING
    private fun activeCount() = jobs.values.count { it.active } + if (bridgeActive()) 1 else 0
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
                        check(oldSource == null || selection.executorRevision >= oldSource) { "Old Android executor observation" }
                        selection.confirm(this@RuntimeHostService)
                        if (previous.runtimeId != selection.runtimeId || previous.executor != selection.executor ||
                            previous.installIdentity != selection.installIdentity || oldSource != null && oldSource != selection.executorRevision) {
                            bridgeExecutorEpoch++
                        }
                        bridgeController = reply.binder
                        bridgeControllerExecutorRevision = selection.executorRevision
                        val updated = selection.copy(executorRevision = bridgeExecutorEpoch)
                        RuntimeSharedBridgeScope.selected.value = updated
                        if (updated != previous) bridgeIdleConfirmed = false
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
            if (!interactive) require(!command.isNullOrBlank() && command.toByteArray().size <= RuntimeHostProtocol.MAX_COMMAND && '\u0000' !in command)
            val distro = intent.getStringExtra("distro")?.let(LinuxTerminalRuntime::valueOf)
            require(!termuxPty || (interactive && command == null && distro == null && packageAction == null))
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
                    LinuxExecPolicy.BURROW -> "Burrow"
                    LinuxExecPolicy.ROOT -> "Root"
                    LinuxExecPolicy.DEFAULT -> "Crest"
                },
                android.os.Process.myPid(), RuntimeHostPhase.STARTING,
                kind = if (!interactive) RuntimeHostKind.COMMAND else
                    if (termuxPty) RuntimeHostKind.TERMUX_PTY else if (distro == null) RuntimeHostKind.ANDROID_PTY else RuntimeHostKind.LINUX_PTY,
                rows = rows, cols = cols, packageAction = packageAction?.name,
                packageName = packageName.takeIf { packageAction != null }), distro)
            if (interactive) entry.pty = RuntimeHostPty()
            jobs[id] = entry
            reconcileDns()
            publish()
            scope.launch {
                if (interactive) executePty(entry, checkNotNull(entry.pty), distro, policy, cwd, rows, cols)
                else execute(entry, checkNotNull(command), distro, policy, packageTargetIdentity)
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
                selected.confirm(this@RuntimeHostService)
                check(RuntimeSharedBridgeScope.selected.value?.let {
                    it.profile == profile && it.runtimeId == selected.runtimeId &&
                    it.executorRevision == selected.executorRevision && it.installIdentity == selected.installIdentity
                } == true) { "Android host control scope changed" }
                val body = org.json.JSONObject(payload)
                when (kind) {
                    "voiceEndpoint" -> owner.bindVoiceEndpoint(profile, body.getString("slot"),
                        body.getString("leaseId"), body.optJSONObject("endpoint"))
                    "voiceDevice" -> owner.publishVoiceDevice(profile, body)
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
                    if (bridgeSession !== owner || bridgePhase != RuntimeSharedBridgePhase.RUNNING)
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
                    // Open the selected Linux environment in the APP owner
                    // before bringing up the Rust protocol/status bridge.
                    val target = checkNotNull(RuntimeSharedBridgeScope.selected.value)
                    val preparedEnvironment = if (target.installed) {
                        val scope = PreparedLocalEnvironment(target)
                        prepareLocalEnvironment(target.runtime(this@RuntimeHostService), target.profile) {
                            RuntimeSharedBridgeScope.selected.value?.let { current ->
                                scope.matches(current) && runCatching { current.confirm(this@RuntimeHostService); true }.getOrDefault(false)
                            } == true
                        }
                        scope
                    } else null
                    val owner = RustLocalBridge.start(this@RuntimeHostService)
                    launched = owner
                    check("android-bridge-single-owner-v1" in owner.capabilities && "session-host-requests-v1" in owner.capabilities) {
                        "Native Bridge owner lease or platform broker not confirmed"
                    }
                    // Configure only the process-local connection, never write
                    // Android's saved endpoint or copy private Host auth to UI.
                    ai.antigem.data.preferences.AuthPreferences.getInstance(this@RuntimeHostService)
                    ai.antigem.data.preferences.AuthPreferences.currentRemoteMode = false
                    ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl = owner.baseUrl
                    ai.antigem.data.preferences.AuthPreferences.currentHubUrl = ai.antigem.data.preferences.AuthPreferences.DEFAULT_HUB_URL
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
                    val providerSelection = owner.call("/api/v2/providers/selection").getJSONObject("selection").getJSONArray("enabled")
                    if (providerSelection.length() > 0) applyProviderSelectionProjection(this@RuntimeHostService, providerSelection)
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
                            LocalServerManager.serveSessionHostRequests(applicationContext, owner, preparedEnvironment)
                        }
                        val idle = launch {
                            while (owner.isAlive) {
                                delay(5_000)
                                val before = RuntimeSharedBridgeScope.selected.value ?: continue
                                val idle = try { owner.call("/api/v2/runtime/lifecycle").optJSONObject("hostIdle") }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { null }
                                val idleConfirmed = !before.foreground && !platformHostHasActiveWork() &&
                                    idle?.optBoolean("freshHostObservation") == true &&
                                    idle.optString("profile") == before.profile && idle.optBoolean("canRelease")
                                // A resident CLI is not a running turn. Keep
                                // the service/daemon, but release an idle CPU wake lock.
                                val mayRetire = idle?.optBoolean("canRetire") == true
                                val retire = withContext(Dispatchers.Main.immediate) {
                                    if (destroyed || bridgeOwnerRequest != id || bridgeSession !== owner ||
                                        bridgePhase != RuntimeSharedBridgePhase.RUNNING ||
                                        RuntimeSharedBridgeScope.selected.value != before) false
                                    else {
                                        bridgeIdleConfirmed = idleConfirmed
                                        val ready = idleConfirmed && mayRetire &&
                                            SystemClock.elapsedRealtime() - (before.backgroundSince ?: 0L) >= 15_000L
                                        bridgeIdleRetireRequested = ready
                                        if (!ready) publish()
                                        ready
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
                                            else bridgeIdleConfirmed = false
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

    private fun observeRunning(entry: Entry, execution: RuntimeExecutionHandle, stdio: Boolean): Job? {
        val id = execution.persistedId ?: return null
        return scope.launch {
            RustTerminalRuntime.withReceiptChanges(this@RuntimeHostService, id, stdio) { awaitChange ->
                while (execution.process.isAlive && !entry.stop && !destroyed) {
                    val receipt = runCatching {
                        if (stdio) RustTerminalRuntime.inspectStdio(this@RuntimeHostService, id)
                        else RustTerminalRuntime.inspect(this@RuntimeHostService, id)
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

    private suspend fun execute(entry: Entry, command: String, distro: LinuxTerminalRuntime?, policy: LinuxExecPolicy,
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

    private fun reconcileDns() {
        desiredDns.set(clientEnvironments.values.flatten().toSet() +
            jobs.values.filter { it.active }.mapNotNull { it.distro })
        if (!destroyed) scope.launch { LinuxGuestDns.retainOnly { desiredDns.get() } }
    }
    private fun send(client: Messenger, what: Int, data: Bundle) {
        try { client.send(Message.obtain(null, what).apply { this.data = data }) }
        catch (_: Exception) { removeClient(client.binder) }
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
            active.size + if (bridgeActive()) 1 else 0, (active.take(8) + recent.toList().asReversed()).map { it.session })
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
            getString(ai.antigem.core.platform.R.string.runtime_host_notification_channel), NotificationManager.IMPORTANCE_LOW))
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
            .setContentTitle(getString(ai.antigem.core.platform.R.string.runtime_host_notification_title))
            .setContentText(getString(ai.antigem.core.platform.R.string.runtime_host_notification_count, activeCount))
            .setOngoing(true).addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel,
                getString(ai.antigem.core.platform.R.string.runtime_host_notification_stop), stop).build()).build()
    }

    @Volatile
    private var lastWakeRefreshMs = 0L

    private fun noteActiveIo() {
        if (!foreground) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastWakeRefreshMs < WAKE_REFRESH_THROTTLE_MS) return
        lastWakeRefreshMs = now
        runCatching {
            val lock = wake ?: checkNotNull(getSystemService(PowerManager::class.java))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Agclio:runtime")
                .apply { setReferenceCounted(false) }
                .also { wake = it }
            lock.acquire(ACTIVE_PTY_WAKE_TIMEOUT_MS)
        }
    }

    private fun syncWake() {
        val activeJobs = jobs.values.filter { it.active }
        val bridgeWake = runtimeBridgeNeedsWake(bridgePhase,
            RuntimeSharedBridgeScope.selected.value?.foreground == true, bridgeIdleConfirmed)
        val hasNonInteractiveJob = bridgeWake || activeJobs.any { it.pty == null }
        val needed = foreground && (bridgeWake || activeJobs.isNotEmpty())
        runCatching {
            if (needed) {
                if (wake == null) wake = checkNotNull(getSystemService(PowerManager::class.java))
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Agclio:runtime").apply { setReferenceCounted(false) }
                val timeoutMs = if (hasNonInteractiveJob) ACTIVE_BUILD_WAKE_TIMEOUT_MS else ACTIVE_PTY_WAKE_TIMEOUT_MS
                val now = android.os.SystemClock.elapsedRealtime()
                if (wake?.isHeld != true || (hasNonInteractiveJob && now - lastWakeRefreshMs >= WAKE_REFRESH_THROTTLE_MS)) {
                    lastWakeRefreshMs = now
                    wake?.acquire(timeoutMs)
                }
            } else if (wake?.isHeld == true) {
                wake?.release()
            }
        }
    }

    private fun publish() {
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

    private fun idleIfNeeded() {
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
        private const val ACTIVE_PTY_WAKE_TIMEOUT_MS = 2L * 60L * 1000L
        private const val ACTIVE_BUILD_WAKE_TIMEOUT_MS = 10L * 60L * 1000L
        private const val WAKE_REFRESH_THROTTLE_MS = 30L * 1000L
        fun isRuntimeProcess(context: Context): Boolean =
            Application.getProcessName() == context.packageName + ":runtime"
    }
}
