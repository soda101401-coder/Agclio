package com.agclio.data.local

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Main-process connection. A lost response is unknown, never an implicit retry.
 * Connection callbacks run off the main thread because legacy launch planning
 * has synchronous DNS callers. The service performs disk/process work off main. */
object RuntimeHostClient {
    private val lock = Any()
    private val callbacks = Executors.newSingleThreadExecutor()
    private val thread = HandlerThread("runtime-client").apply { start() }
    private val pending = ConcurrentHashMap<String, CompletableFuture<Bundle>>()
    private val _snapshot = MutableStateFlow<RuntimeHostSnapshot?>(null)
    val snapshot = _snapshot.asStateFlow()
    private val bridgeState = MutableStateFlow<RuntimeSharedBridgeConnection?>(null)
    internal val bridgeOwner = bridgeState.asStateFlow()
    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()
    private val _dns = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxDnsState>>(emptyMap())
    val dns = _dns.asStateFlow()
    private var connection: Connection? = null
    private val dnsSubscriptions = mutableSetOf<LinuxTerminalRuntime>()
    private var observeTermux = false
    private val reconnectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class Connection(val context: Context) : ServiceConnection {
        val ready = CompletableFuture<Messenger>()
        var remote: Messenger? = null
        val reply = Messenger(object : Handler(thread.looper) {
            override fun handleMessage(msg: Message) {
                synchronized(lock) {
                    if (connection !== this@Connection || msg.sendingUid != android.os.Process.myUid()) return
                    val data = msg.data.apply { classLoader = RuntimeHostSnapshot::class.java.classLoader }
                    if (data.getInt("version") != RuntimeHostProtocol.VERSION) return
                    when (msg.what) {
                        RuntimeHostProtocol.REPLY -> data.getString("token")?.let { token ->
                            val wanted = pending.remove(token)
                            if (wanted != null) {
                                if (data.containsKey("bridgePhase")) {
                                    runCatching { data.readBridgeOwner() }.onSuccess { bridgeState.value = it }
                                }
                                wanted.complete(data)
                            }
                        }
                        RuntimeHostProtocol.SNAPSHOT -> {
                            _snapshot.value = data.getSerializable("snapshot", RuntimeHostSnapshot::class.java)
                        }
                        RuntimeHostProtocol.BRIDGE_STATE -> {
                            bridgeState.value = runCatching { data.readBridgeOwner() }.getOrNull()
                        }
                        RuntimeHostProtocol.DNS_STATE -> {
                            val distro = LinuxTerminalRuntime.entries.firstOrNull { it.name == data.getString("distro") } ?: return
                            val state = data.getSerializable("state", LinuxDnsState::class.java)
                            _dns.value = if (state == null) _dns.value - distro else _dns.value + (distro to state)
                        }
                    }
                }
            }
        })
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            synchronized(lock) {
                if (connection !== this) return
                try {
                    val endpoint = Messenger(binder)
                    binder.linkToDeath({ disconnected(this, "Runtime service died") }, 0)
                    remote = endpoint
                    endpoint.send(Message.obtain(null, RuntimeHostProtocol.REGISTER).apply {
                        replyTo = reply
                        data = RuntimeHostProtocol.envelope().apply {
                            putStringArrayList("dnsSubscriptions", ArrayList(dnsSubscriptions.map { it.name }))
                            putBoolean("observeTermux", observeTermux)
                        }
                    })
                    _connected.value = true
                    ready.complete(endpoint)
                } catch (failure: Exception) {
                    disconnected(this, failure.message ?: "Runtime service connection failed")
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = disconnected(this, "Runtime service disconnected")
        override fun onBindingDied(name: ComponentName) = disconnected(this, "Runtime service binding died")
        override fun onNullBinding(name: ComponentName) = disconnected(this, "Runtime service refused binding")
    }

    private fun disconnected(value: Connection, detail: String) {
        synchronized(lock) {
            if (connection !== value) return
            val restore = value.remote != null && (dnsSubscriptions.isNotEmpty() || observeTermux)
            connection = null
            _connected.value = false
            bridgeState.value = null
            value.ready.completeExceptionally(IOException(detail))
            pending.values.forEach { it.completeExceptionally(IOException(detail)) }
            pending.clear()
            _snapshot.value = _snapshot.value?.let { old ->
                old.copy(foreground = false, wakeHeld = false, activeCount = 0,
                    sessions = old.sessions.map { if (it.phase.active) it.copy(phase = RuntimeHostPhase.UNKNOWN,
                        detail = detail) else it })
            }
            _dns.value = emptyMap()
            value.remote = null
            runCatching { value.context.unbindService(value) }
            if (restore) reconnectScope.launch {
                // Restore subscriptions once after a live service dies. A failed
                // bind is not recursively retried; the next real use can reconnect.
                if (synchronized(lock) { dnsSubscriptions.isNotEmpty() || observeTermux })
                    runCatching { endpoint(value.context) }
            }
        }
    }

    private fun endpoint(context: Context): Connection {
        val selected = synchronized(lock) {
            connection ?: Connection(context.applicationContext).also {
                connection = it
                try {
                    check(it.context.bindService(Intent(it.context, RuntimeHostService::class.java),
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT, callbacks, it)) { "Runtime service unavailable" }
                } catch (failure: Exception) {
                    disconnected(it, failure.message ?: "Could not bind runtime service")
                }
            }
        }
        try { selected.ready.get(8, TimeUnit.SECONDS) }
        catch (failure: Exception) {
            disconnected(selected, "Runtime service connection not confirmed")
            throw IOException("Runtime service connection not confirmed", failure)
        }
        return selected
    }

    internal fun call(context: Context, what: Int, data: Bundle = RuntimeHostProtocol.envelope(),
        seconds: Long = 20): Bundle {
        val c = endpoint(context)
        val token = checkNotNull(data.getString("token"))
        val answer = CompletableFuture<Bundle>()
        synchronized(lock) {
            check(connection === c) { "Runtime service disconnected" }
            pending[token] = answer
            try {
                checkNotNull(c.remote).send(Message.obtain(null, what).apply {
                    replyTo = c.reply
                    this.data = data
                })
            } catch (failure: Exception) {
                pending.remove(token)
                throw IOException("Runtime request delivery unknown; not retried", failure)
            }
        }
        try {
            val result = answer.get(seconds, TimeUnit.SECONDS)
            result.getString("error")?.let { throw IOException(it) }
            return result
        } catch (failure: java.util.concurrent.TimeoutException) {
            throw IOException("Runtime request result unknown; not retried", failure)
        } finally { pending.remove(token) }
    }

    fun connect(context: Context): RuntimeHostSnapshot =
        checkNotNull(call(context, RuntimeHostProtocol.QUERY).getSerializable("snapshot", RuntimeHostSnapshot::class.java))
            .also { observed -> synchronized(lock) {
                check(connection?.remote != null) { "Runtime service disconnected" }
                // REGISTER precedes QUERY on the same Messenger. The
                // subscription is authoritative and must belong to this generation.
                check(_snapshot.value?.generation == observed.generation) { "Runtime generation not confirmed" }
            } }

    fun inspect(context: Context, requestId: String): RuntimeHostSession? =
        call(context, RuntimeHostProtocol.QUERY, RuntimeHostProtocol.envelope().apply {
            putString("requestId", requestId)
        }).getSerializable("session", RuntimeHostSession::class.java)

    internal fun unregisterDns(distro: LinuxTerminalRuntime) {
        val app = synchronized(lock) {
            dnsSubscriptions.remove(distro)
            connection?.context
        } ?: return
        dnsCall(app, distro, "unregister")
    }

    /** Querying an unowned/starting service does not launch a Bridge. */
    fun sharedBridgeOwner(context: Context): RuntimeSharedBridgeConnection =
        call(context, RuntimeHostProtocol.BRIDGE_QUERY).readBridgeOwner()

    /** Explicit foreground intent. Pass the observed service generation and
     * never retry after missing Binder/Android admission evidence. */
    fun startSharedBridgeOwner(context: Context, generation: String): String {
        val observed = sharedBridgeOwner(context)
        check(observed.serviceGeneration == generation) { "Bridge service generation changed" }
        check(observed.phase == RuntimeSharedBridgePhase.IDLE || observed.phase == RuntimeSharedBridgePhase.FAILED) {
            "This Android service already owns or is changing the local Bridge"
        }
        val id = UUID.randomUUID().toString()
        requestForegroundStart(context, Intent(context, RuntimeHostService::class.java).apply {
            action = RuntimeHostProtocol.BRIDGE_START
            putExtra("version", RuntimeHostProtocol.VERSION)
            putExtra("generation", generation)
            putExtra("requestId", id)
            putExtra(RuntimeHostProtocol.ADMISSION_TIME, android.os.SystemClock.elapsedRealtime())
            putExtras(RuntimeSharedBridgeScope.capture(context))
        })
        return id
    }

    /** Explicit owner-scoped selection refresh, with no restart. */
    fun updateSharedBridgeActivity(context: Context, observed: RuntimeSharedBridgeConnection) {
        call(context, RuntimeHostProtocol.BRIDGE_ACTIVITY, RuntimeHostProtocol.envelope().apply {
            putString("generation", observed.serviceGeneration)
            putString("ownerRequest", checkNotNull(observed.ownerRequest))
            putAll(RuntimeSharedBridgeScope.capture(context))
        })
    }

    internal fun releaseSharedBridgeActivity(context: Context, observed: RuntimeSharedBridgeConnection) {
        call(context, RuntimeHostProtocol.BRIDGE_RELEASE_ACTIVITY, RuntimeHostProtocol.envelope().apply {
            putString("generation", observed.serviceGeneration)
            putString("ownerRequest", checkNotNull(observed.ownerRequest))
        })
    }

    fun stopSharedBridgeOwner(context: Context, observed: RuntimeSharedBridgeConnection) {
        call(context, RuntimeHostProtocol.BRIDGE_STOP, RuntimeHostProtocol.envelope().apply {
            putString("generation", observed.serviceGeneration)
            putString("ownerRequest", checkNotNull(observed.ownerRequest))
        })
    }

    internal fun sharedBridgeOperation(context: Context, owner: RuntimeSharedBridgeConnection,
        kind: String, profile: String, parameters: org.json.JSONObject, seconds: Long): org.json.JSONObject {
        val payload = parameters.toString()
        require(payload.toByteArray(Charsets.UTF_8).size <= RuntimeHostProtocol.BRIDGE_PAYLOAD_BYTES)
        val result = call(context, RuntimeHostProtocol.BRIDGE_HOST_CALL, RuntimeHostProtocol.envelope().apply {
            putString("generation", owner.serviceGeneration)
            putString("ownerRequest", checkNotNull(owner.ownerRequest))
            putString("bridgeGeneration", checkNotNull(owner.bridgeGeneration))
            putString("kind", kind)
            putString("profile", profile)
            putString("payload", payload)
        }, seconds)
        return org.json.JSONObject(checkNotNull(result.getString("payload")))
    }

    internal fun awaitSharedBridge(
        context: Context, observed: RuntimeSharedBridgeConnection,
        requestId: String? = observed.ownerRequest, allowStopping: Boolean = false,
    ): RuntimeSharedBridgeConnection {
        fun terminal(newest: RuntimeSharedBridgeConnection): Boolean {
            check(newest.serviceGeneration == observed.serviceGeneration) { "Android Bridge service changed; startup not replayed" }
            if (allowStopping) {
                return newest.ownerRequest != requestId ||
                    newest.phase == RuntimeSharedBridgePhase.IDLE ||
                    newest.phase == RuntimeSharedBridgePhase.FAILED
            }
            if (newest.ownerRequest == requestId || requestId == null) {
                if (newest.phase == RuntimeSharedBridgePhase.RUNNING && newest.baseUrl != null) return true
                if (newest.phase == RuntimeSharedBridgePhase.FAILED) error(newest.error ?: "Native Bridge failed")
                return false
            }
            return newest.phase == RuntimeSharedBridgePhase.RUNNING && newest.baseUrl != null
        }
        val initial = sharedBridgeOwner(context)
        if (terminal(initial)) return initial
        return runBlocking {
            withTimeoutOrNull(34_000L) {
                bridgeOwner.filterNotNull().first { terminal(it) }
            }
        } ?: sharedBridgeOwner(context).takeIf(::terminal)
            ?: error("Android shared Bridge owner receipt was not confirmed")
    }

    private fun Bundle.readBridgeOwner(): RuntimeSharedBridgeConnection {
        val observed = RuntimeSharedBridgeConnection(checkNotNull(getString("generation")),
            getString("ownerRequest"), RuntimeSharedBridgePhase.valueOf(checkNotNull(getString("bridgePhase"))),
            getString("baseUrl"), getString("authHeaderName"), getString("bridgeGeneration"), getString("errorDetail"),
            getStringArrayList("capabilities").orEmpty(),
            unixSocketPath = getString("unixSocketPath"))
        if (observed.baseUrl != null) {
            val url = java.net.URI(observed.baseUrl)
            require(url.scheme == "http" && url.host == "127.0.0.1" && url.port in 1..65535 &&
                url.userInfo == null && url.path.isEmpty() && url.query == null && url.fragment == null)
            require(observed.authHeaderName?.matches(Regex("[A-Za-z0-9_\\-]+")) == true)
            require(observed.bridgeGeneration?.matches(Regex("[0-9a-f]{32}")) == true)
        }
        return observed
    }

    /** Report platform refusal before returning a request ID. No retry or fallback. */
    private fun requestForegroundStart(context: Context, intent: Intent) {
        check(!LocalServerManager.appExitInProgress) { "Application exit is in progress" }
        val component = try {
            context.startForegroundService(intent)
        } catch (failure: RuntimeException) {
            throw IOException("Runtime foreground start rejected (${failure.javaClass.simpleName}): " +
                failure.message.orEmpty().take(512), failure)
        }
        if (component == null) throw IOException("Runtime foreground service unavailable")
    }

    private fun startForegroundRequest(context: Context, generation: String, id: String = UUID.randomUUID().toString(), fields: Intent.() -> Unit): String {
        require(RuntimeHostProtocol.validId(id))
        requestForegroundStart(context, Intent(context, RuntimeHostService::class.java).apply {
            action = RuntimeHostProtocol.START
            putExtra("version", RuntimeHostProtocol.VERSION)
            putExtra("generation", generation)
            putExtra("requestId", id)
            putExtra(RuntimeHostProtocol.ADMISSION_TIME, android.os.SystemClock.elapsedRealtime())
            fields()
        })
        return id
    }

    /** Invoke only from a visible user action, after connect. No automatic replay. */
    fun start(context: Context, command: String, distro: LinuxTerminalRuntime? = null,
        policy: LinuxExecPolicy = LinuxExecPolicy.AGCLIO_RT): String =
        startCommand(context, command, distro, policy, null, "", null)

    internal fun startPackage(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        action: LinuxSystemManagement.Action, value: String, targetIdentity: String): String =
        startCommand(context, LinuxSystemManagement.packageCommand(distro, action, value), distro, policy, action, value, targetIdentity)

    private fun startCommand(context: Context, command: String, distro: LinuxTerminalRuntime?,
        policy: LinuxExecPolicy, packageAction: LinuxSystemManagement.Action?, packageName: String, targetIdentity: String?): String {
        require(command.isNotBlank() && command.toByteArray().size <= RuntimeHostProtocol.MAX_COMMAND && '\u0000' !in command)
        val current = checkNotNull(snapshot.value) { "Connect to runtime service first" }
        check(synchronized(lock) { connection?.remote != null }) { "Runtime service disconnected" }
        return startForegroundRequest(context, current.generation) {
            putExtra("command", command)
            putExtra("packageAction", packageAction?.name)
            putExtra("packageName", packageName)
            putExtra("packageTargetIdentity", targetIdentity)
            putExtra("distro", distro?.name)
            putExtra("policy", policy.name)
        }
    }

    /** New foreground PTY only after explicit user action; no retries after an uncertain start. */
    internal fun startPty(context: Context, distro: LinuxTerminalRuntime?, policy: LinuxExecPolicy,
        cwd: String?, rows: Int, cols: Int, termux: Boolean = false): Pair<String, String> {
        require(!termux || distro == null)
        val current = connect(context)
        return current.generation to startForegroundRequest(context, current.generation) {
            putExtra("pty", true)
            putExtra("termuxPty", termux)
            putExtra("distro", distro?.name)
            putExtra("policy", policy.name)
            putExtra("cwd", cwd)
            putExtra("rows", rows)
            putExtra("cols", cols)
        }
    }

    /** The request ID is persisted by the Run owner before foreground admission. */
    internal fun startRunPty(context: Context, generation: String, requestId: String,
        distro: LinuxTerminalRuntime?, policy: LinuxExecPolicy, cwd: String?, rows: Int, cols: Int,
        termux: Boolean, command: String, profile: String) {
        require(command.isNotBlank() && '\u0000' !in command)
        startForegroundRequest(context, generation, requestId) {
            putExtra("pty", true)
            putExtra("runOwned", true)
            putExtra("runProfile", profile)
            putExtra("termuxPty", termux)
            putExtra("distro", distro?.name)
            putExtra("policy", policy.name)
            putExtra("cwd", cwd)
            putExtra("rows", rows)
            putExtra("cols", cols)
            putExtra("command", command)
        }
    }

    internal suspend fun awaitPtySession(context: Context, generation: String, requestId: String,
        timeoutMs: Long, accepts: (RuntimeHostSession) -> Boolean): RuntimeHostSession? =
        awaitTerminalHostReceipt(snapshot, generation, requestId, timeoutMs,
            inspect = { kotlinx.coroutines.runInterruptible(Dispatchers.IO) { inspect(context, requestId) } },
            accepts = accepts)

    private fun ptyCall(context: Context, session: RuntimeHostSession, operation: Int,
        fields: Bundle.() -> Unit): Bundle =
        call(context, operation, RuntimeHostProtocol.envelope().apply {
            putString("generation", session.generation)
            putString("requestId", session.requestId)
            fields()
        })

    internal fun readPty(context: Context, session: RuntimeHostSession, offset: Long) =
        ptyCall(context, session, RuntimeHostProtocol.PTY_READ) { putLong("offset", offset) }

    internal fun writePty(context: Context, session: RuntimeHostSession, bytes: ByteArray) =
        ptyCall(context, session, RuntimeHostProtocol.PTY_WRITE) { putByteArray("bytes", bytes) }

    internal fun resizePty(context: Context, session: RuntimeHostSession, rows: Int, cols: Int) =
        ptyCall(context, session, RuntimeHostProtocol.PTY_RESIZE) {
            putInt("rows", rows); putInt("cols", cols)
        }

    internal fun stopPty(context: Context, session: RuntimeHostSession) =
        ptyCall(context, session, RuntimeHostProtocol.STOP) {}

    fun stop(context: Context, requestId: String, generation: String = checkNotNull(snapshot.value).generation) {
        call(context, RuntimeHostProtocol.STOP, RuntimeHostProtocol.envelope().apply {
            putString("generation", generation)
            putString("requestId", requestId)
        })
    }

    /** Stop only the generation explicitly selected by the caller. A normal UI exit just disconnects. */
    fun stopAll(context: Context, generation: String = checkNotNull(snapshot.value).generation) {
        call(context, RuntimeHostProtocol.STOP_ALL, RuntimeHostProtocol.envelope().apply {
            putString("generation", generation)
        })
    }

    /** Explicit application Exit. Bind/query never starts a native process.
     * The service, not this UI projection, confirms all targeted local cleanup. */
    fun stopForAppExit(context: Context) {
        val owner = sharedBridgeOwner(context)
        val receipt = call(context, RuntimeHostProtocol.EXIT_STOP, RuntimeHostProtocol.envelope().apply {
            putString("generation", owner.serviceGeneration)
        }, seconds = 55)
        check(receipt.getBoolean("exitConfirmed") &&
            receipt.getString("runtimeGeneration") == owner.serviceGeneration) {
            "Local runtime shutdown is not confirmed"
        }
    }

    fun disconnect() {
        synchronized(lock) {
            dnsSubscriptions.clear()
            observeTermux = false
            val old = connection ?: return
            runCatching {
                old.remote?.send(Message.obtain(null, RuntimeHostProtocol.UNREGISTER).apply {
                    replyTo = old.reply
                    data = RuntimeHostProtocol.envelope()
                })
            }
            disconnected(old, "UI disconnected; service execution status unknown")
        }
    }

    internal fun dnsCall(context: Context, distro: LinuxTerminalRuntime, operation: String,
        servers: List<String>? = null, policy: LinuxExecPolicy? = null): Bundle {
        // A DNS subscription is independent of the success of an individual
        // request. Preserve it across Binder death; never replay mutations.
        synchronized(lock) {
            if (operation == "unregister") dnsSubscriptions.remove(distro)
            else dnsSubscriptions.add(distro)
        }
        return call(context, RuntimeHostProtocol.DNS, RuntimeHostProtocol.envelope().apply {
            putString("distro", distro.name)
            putString("operation", operation)
            putStringArrayList("servers", servers?.let { ArrayList(it) })
            putString("policy", policy?.name)
        }, if (operation == "inspect") 120 else 20)
    }
}
