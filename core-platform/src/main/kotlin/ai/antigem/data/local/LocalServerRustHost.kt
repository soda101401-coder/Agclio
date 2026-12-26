package ai.antigem.data.local

import ai.antigem.data.local.LocalServerManager.AgyHubPreviewPhase
import ai.antigem.data.local.LocalServerManager.RetiredLocalServices
import ai.antigem.data.local.LocalServerManager.RustHostConnection
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.AppRuntimeStrategyPreferences
import ai.antigem.data.agent.BackgroundChatTurn
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.automation.LocalAutomationScheduler
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import android.os.SystemClock
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun LocalServerManager.rustHostConnectionImpl(): RustHostConnection {
    val session = rustHost
    val status = _rustHostStatus.value
    return if (session == null || !ownsRustHostProcess(session))
        RustHostConnection(null, if (status is LocalServerStatus.Running) LocalServerStatus.Idle else status, emptyList())
    else RustHostConnection(session.generation, status, session.capabilities.toList(), session.baseUrl)
}

internal suspend fun LocalServerManager.rustHostVersionImpl(expectedGeneration: String?): String? =
    withContext(Dispatchers.IO) {
        val session = rustHost?.takeIf { it.generation == expectedGeneration && isCurrentRustHost(it) }
            ?: return@withContext null
        val version = runCatching { session.healthyVersion() }.getOrNull()
        version?.takeIf { isCurrentRustHost(session) }
    }

internal suspend fun LocalServerManager.nativeServiceInventoryImpl(): NativeServiceInventory = withContext(Dispatchers.IO) {
    val host = activeRustHost()
        ?: return@withContext NativeServiceInventory(null, emptyList())
    val rows = try {
        NativeServiceInventoryReader.aggregated(host.serviceInventory())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        listOf(
            NativeServiceEntry(RuntimeExecutionAgent.CODEX, NativeServicePhase.UNKNOWN),
            NativeServiceEntry(RuntimeExecutionAgent.CLAUDE, NativeServicePhase.UNKNOWN),
            NativeServiceEntry(RuntimeExecutionAgent.AGY, NativeServicePhase.UNKNOWN),
            NativeServiceEntry(RuntimeExecutionAgent.OPENCODE, NativeServicePhase.UNKNOWN),
        )
    }
    if (isCurrentRustHost(host)) NativeServiceInventory(host.generation, rows)
    else NativeServiceInventory(null, emptyList())
}

internal fun LocalServerManager.initializeRustHostImpl(context: Context) {
    RustClaudeRuntime.initialize(context)
    if (!rustHostAvailable(context)) return
    val app = context.applicationContext
    scheduleLocalOperation(automaticStart = true) {
        try {
            ensureRustHost(app)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.e(TAG, "Rust host startup failed", failure)
        }
    }
}

internal suspend fun LocalServerManager.ensureRustHostImpl(
    context: Context, userInitiated: Boolean = false,
): RustLocalBridge.Session = withContext(Dispatchers.IO) {
    // Coalesce concurrent callers while a restart is in progress instead of failing with rustHostPaused.
    rustHostRestartDeferred?.let { pending ->
        runCatching { kotlinx.coroutines.withTimeout(10_000L) { pending.await() } }
    }
    rustHostLock.withLock {
        check(!appExitInProgress) { "Application exit is in progress" }
        if (userInitiated) rustHostPaused = false
        check(!rustHostPaused || rustHostRestarting) { "Rust host was stopped. Start it from the connection settings." }
        startRustHostLocked(context)
    }
}

internal fun LocalServerManager.startRustHostImpl(context: Context, restart: Boolean = false) {
    val app = context.applicationContext
    if (!rustHostAvailable(app)) return
    scheduleLocalOperation {
        val previousHost = rustHost
        val recovering = previousHost != null && (restart || (!previousHost.isAlive && !rustHostPaused))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        rustHostRestartDeferred = gate
        rustHostRestarting = true
        try {
            val retired = if (recovering || previousHost?.let { !it.isAlive && !it.processExited } == true) {
                shutdownSharedHost(captureRecoveryTargets = recovering, forRestart = true)
            } else RetiredLocalServices()
            // The explicit public-host control is not an Agent startup command.
            // On restart, recover only the native services that belonged to the retired host.
            rustHostLock.withLock {
                rustHostPaused = false
                startRustHostLocked(app)
            }
            // Unblock waiting callers as soon as the replacement host is running;
            // secondary service recovery can proceed without stalling new requests.
            rustHostRestarting = false
            rustHostRestartDeferred = null
            gate.complete(Unit)
            restoreLocalServices(app, retired)
        } finally {
            rustHostRestarting = false
            rustHostRestartDeferred = null
            gate.complete(Unit)
        }
    }
}

internal fun LocalServerManager.stopRustHostImpl() {
    scheduleLocalOperation { shutdownSharedHost() }
}

/** Only used when the native owner can no longer supply its recovery set. */
private fun LocalServerManager.projectedRecoveryTargets(host: RustLocalBridge.Session): RetiredLocalServices =
    RetiredLocalServices(
        hubInstances.values.filter {
            it.pending?.session === host ||
                (it.binding?.session === host && it.status.phase in setOf(
                    AgyHubPreviewPhase.STARTING, AgyHubPreviewPhase.READY, AgyHubPreviewPhase.UNREACHABLE))
        }.mapTo(mutableSetOf()) { it.runtimeId },
        RustCodexRuntime.recoveryRuntimeIds(host),
        RustOpenCodeRuntime.recoveryRuntimeIds(host),
        DshLocalRuntime.recoveryRuntimeIds(host)
    )

private suspend fun LocalServerManager.shutdownSharedHost(
    captureRecoveryTargets: Boolean = false,
    forRestart: Boolean = false,
): RetiredLocalServices = withContext(NonCancellable) {
    // Block new launches before asking the native owners to stop (unless restarting).
    val (stoppedHost, recovery) = rustHostLock.withLock {
        if (!forRestart) rustHostPaused = true
        val session = rustHost
        val recovery = if (captureRecoveryTargets && session != null) {
            val inventory = if (session.isAlive) runCatching {
                session.serviceInventory().optJSONObject("recovery")
            }.onFailure { Log.w(TAG, "Native recovery inventory unavailable", it) }.getOrNull() else null
            // Read Android projections only when native recovery data is missing.
            val fallback by lazy(LazyThreadSafetyMode.NONE) { projectedRecoveryTargets(session) }
            if (inventory == null) fallback else RetiredLocalServices(
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "agy") ?: fallback.hubs,
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "codex") ?: fallback.codex,
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "opencode") ?: fallback.openCode,
                NativeServiceInventoryReader.recoveryRuntimeIds(inventory, "dsh") ?: fallback.dsh
            )
        } else RetiredLocalServices()
        stopRustHostLocked()
        session to recovery
    }
    // These are Android projections, not additional native stop requests.
    // Do not hold the Host lock while acquiring an instance operation lock.
    val clean = _rustHostStatus.value is LocalServerStatus.Stopped
    coroutineScope {
        val codex = async { RustCodexRuntime.retireHostBindings(stoppedHost) }
        val openCode = async { RustOpenCodeRuntime.retireHostBindings(stoppedHost) }
        val dsh = async { DshLocalRuntime.retireHostBindings(stoppedHost) }
        hubInstances.values.toList().map { instance ->
            async {
                instance.operation.withLock {
                    val binding = instance.binding
                    if (binding != null && binding.session !== stoppedHost && binding.session.isAlive) return@withLock
                    val wasBound = instance.port != null || binding != null || instance.pending != null
                    clearHubProjection(instance, releasePort = true,
                        phase = if (clean || !wasBound) AgyHubPreviewPhase.STOPPED else AgyHubPreviewPhase.FAILED,
                        error = if (!clean && wasBound) "Rust Host 退出时未确认清理结果" else null)
                }
            }
        }.awaitAll()
        codex.await()
        openCode.await()
        dsh.await()
        recovery
    }
}

private fun LocalServerManager.stopRustHostLocked() {
    val session = rustHost
    if (session == null) {
        publishRustHostStatus(LocalServerStatus.Stopped())
        return
    }
    publishRustHostStatus(LocalServerStatus.Stopping)
    try {
        val clean = session.shutdown()
        check(session.processExited) { "Rust host process exit is not confirmed" }
        rustHost = null
        teamHost.value = null
        if (clean) {
            runCatching { RustClaudeRuntime.recordHostRetirement(session) }
                .onFailure { Log.w(TAG, "Claude cleanup receipt unavailable", it) }
            publishRustHostStatus(LocalServerStatus.Stopped())
        } else {
            publishRustHostStatus(LocalServerStatus.Error("Rust host exited without a successful native cleanup result"))
        }
    } catch (failure: Exception) {
        // Retain the exact session so a retry cannot launch another owner.
        publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host shutdown failed"))
        throw failure
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun LocalServerManager.startRustHostLocked(context: Context, skipRecoveryRuntimeId: String? = null): RustLocalBridge.Session {
    check(!appExitInProgress) { "Application exit is in progress" }
    check(rustHostAvailable(context)) { "Rust host is unavailable for this connection" }
    // The private service owns the native process. A missing Binder receipt
    // is not a new launch permit for the UI process.
    if (RuntimeHostService.isRuntimeProcess(context)) {
        return checkNotNull(activeRustHost()) { "Native Bridge has not reached READY in its owner process" }
    }
    rustHost?.takeIf { it.isAlive }?.let {
        publishRustHostStatus(_rustHostStatus.value as? LocalServerStatus.Running ?: LocalServerStatus.Running())
        return it
    }
    // Keep the dead Host identity until its replacement exists. Recovery
    // also runs when an ordinary CLI request recreates the shared Host.
    val retired = rustHost?.takeIf { it.processExited }
    val recovery = retired?.let { projectedRecoveryTargets(it) } ?: RetiredLocalServices()
    publishRustHostStatus(LocalServerStatus.Starting)
    try {
        retired?.close()
        val observed = RuntimeHostClient.sharedBridgeOwner(context)
        val confirmed = when (observed.phase) {
            RuntimeSharedBridgePhase.RUNNING -> if (observed.baseUrl != null) observed else RuntimeHostClient.awaitSharedBridge(context, observed)
            RuntimeSharedBridgePhase.STARTING -> RuntimeHostClient.awaitSharedBridge(context, observed)
            RuntimeSharedBridgePhase.STOPPING -> {
                val settled = RuntimeHostClient.awaitSharedBridge(context, observed, allowStopping = true)
                when (settled.phase) {
                    RuntimeSharedBridgePhase.RUNNING -> if (settled.baseUrl != null) settled else RuntimeHostClient.awaitSharedBridge(context, settled)
                    RuntimeSharedBridgePhase.STARTING -> RuntimeHostClient.awaitSharedBridge(context, settled)
                    RuntimeSharedBridgePhase.IDLE, RuntimeSharedBridgePhase.FAILED -> {
                        val ticket = RuntimeHostClient.startSharedBridgeOwner(context, settled.serviceGeneration)
                        RuntimeHostClient.awaitSharedBridge(context, settled, ticket)
                    }
                    RuntimeSharedBridgePhase.STOPPING -> error("Android Bridge is still stopping; wait for its native cleanup receipt")
                }
            }
            RuntimeSharedBridgePhase.IDLE, RuntimeSharedBridgePhase.FAILED -> {
                val ticket = RuntimeHostClient.startSharedBridgeOwner(context, observed.serviceGeneration)
                RuntimeHostClient.awaitSharedBridge(context, observed, ticket)
            }
        }
        val session = RustLocalBridge.attach(context, confirmed)
        RuntimeHostClient.updateSharedBridgeActivity(context, confirmed)
        rustHost = session
        teamHost.value = session.takeIf { "mcp-team" in it.capabilities }
        publishRustHostStatus(LocalServerStatus.Running())
        if (localAgyEnabled(context)) managerScope.launch(Dispatchers.IO) {
            val app = context.applicationContext
            val runtime = RuntimeEnvironments.current(app)
            if (supportsAgyHub(app, runtime)) {
                val instance = hubInstance(runtime.id)
                instance.operation.withLock {
                    if (instance.binding == null && isCurrentRustHost(session)) {
                        runCatching { attachRunningAgyHubLocked(app, runtime, session) }
                    }
                }
            }
        }
        managerScope.launch(Dispatchers.IO) {
            if ("runtime-residency-v1" in session.capabilities) {
                // One-time legacy import. The Rust policy receipt is the sole authority afterwards.
                runCatching {
                    val policy=session.call("/api/v2/runtime/lifecycle").getJSONObject("lifecycle")
                    if (!policy.has("strategy") || policy.isNull("strategy")) {
                        val legacy=AppRuntimeStrategyPreferences.strategy(context).value.name.lowercase(java.util.Locale.ROOT)
                        session.call("/api/v2/runtime/lifecycle",JSONObject().put("importLegacyStrategy",legacy))
                    }
                }
            }
            if (!session.serviceOwned) serveSessionHostRequests(context.applicationContext, session)
            else {
                val selected = context.applicationContext
                val changes = listOf(LocalAgentLifecycleSignal.window.map { Unit },
                    LinuxEnvironmentManager.executorChanges.map { Unit },
                    LinuxEnvironmentManager.states.map { Unit },
                    AuthPreferences.getInstance(selected).observeEnvironmentType().map { Unit },
                    AuthPreferences.getInstance(selected).observeRemoteMode().map { Unit },
                    AuthPreferences.getInstance(selected).observeBridgeEndpoints().map { Unit },
                    AgentPersistentStorage.observeActiveProfile(selected).map { Unit },
                    LocalAgentLifecycleSignal.uiOperations.map { Unit },
                    LocalCliJobs.busy.map { Unit }, ComponentTasks.busy.map { Unit },
                    LocalTerminalManager.sessions.flatMapLatest { sessions ->
                        val local = sessions.filterNot { it.serviceOwned }
                        if (local.isEmpty()) flowOf(Unit) else combine(local.map { it.isExited }) { Unit }
                    },
                    LocalAutomationScheduler.runningTaskId.map { Unit }, BackgroundChatTurn.receipt.map { Unit },
                    RuntimeBridgeHooks.nativeMemoryChanges)
                val heartbeat = flow {
                    while (rustHost === session && !session.processExited) { emit(Unit); delay(15_000) }
                }
                (changes + heartbeat).merge().conflate().collect {
                    if (rustHost === session && !session.processExited) runCatching {
                        if (AuthPreferences.isRemoteEndpoint()) RuntimeHostClient.releaseSharedBridgeActivity(selected, confirmed)
                        else RuntimeHostClient.updateSharedBridgeActivity(selected, confirmed)
                    }
                }
            }
        }
        managerScope.launch(Dispatchers.IO) {
            session.awaitExit()
            val exitedUnexpectedly = rustHostLock.withLock {
                if (rustHost === session && session.processExited) {
                    teamHost.value = null
                    publishRustHostStatus(LocalServerStatus.Error("Rust host exited unexpectedly"))
                    true
                } else false
            }
            if (exitedUnexpectedly && LocalAgentLifecycleSignal.window.value.foreground &&
                !AuthPreferences.currentRemoteMode && !rustHostPaused && !rustHostRestarting && !appExitInProgress) {
                val backoffMs = RustHostCrashRecovery.nextBackoffMs()
                if (backoffMs != null) {
                    Log.w(TAG, "[ServerManager] Rust host exited in foreground; auto-rebuilding in ${backoffMs}ms")
                    delay(backoffMs)
                    if (LocalAgentLifecycleSignal.window.value.foreground && !AuthPreferences.currentRemoteMode &&
                        !rustHostPaused && !rustHostRestarting && !appExitInProgress && activeJob?.isActive != true) {
                        startServerImpl(context.applicationContext, automaticStart = true)
                    }
                } else {
                    Log.e(TAG, "[ServerManager] Rust host crash-loop breaker tripped (3 exits within 60s); halting auto-restart")
                }
            }
        }
        if (retired != null) {
            restoreLocalServices(context.applicationContext, recovery, skipRecoveryRuntimeId)
        }
        return session
    } catch (failure: Exception) {
        runCatching { rustHost?.close() }
            .onFailure { failure.addSuppressed(it) }
        // retired was already closed before attachment; never restore a closed dead handle.
        if (rustHost?.processExited != false) rustHost = null
        teamHost.value = null
        publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host startup failed"))
        throw failure
    }
}

internal fun LocalServerManager.scheduleLocalOperation(
    automaticStart: Boolean = false,
    operation: suspend () -> Unit,
): Unit = synchronized(this) {
    if (appExitInProgress) return@synchronized
    val previous = activeJob
    // Startup can be requested by both Application and Activity before either sees activeJob.
    // Only explicit controls may replace work; an automatic start never overtakes shutdown.
    if (automaticStart && (rustHostPaused || previous?.isCompleted == false)) return@synchronized
    previous?.cancel()
    activeJob = managerScope.launch {
        previous?.join()
        operationLock.withLock {
            if (automaticStart && rustHostPaused) return@withLock
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.e(TAG, "Local server operation failed", failure)
                val error = LocalServerStatus.Error(failure.message ?: "本地服务操作失败")
                if (_rustHostStatus.value !is LocalServerStatus.Running) publishRustHostStatus(error)
                else if (!AuthPreferences.isRemoteEndpoint()) _status.value = error
            }
        }
    }
}

internal suspend fun LocalServerManager.stopForAppExitImpl(context: Context) = withContext(Dispatchers.IO) {
    // ComponentTasks owns actual ACP/DSH/tool/package execution. Check and
    // close admission under its existing lock, not a potentially empty UI projection.
    val preceding = synchronized(ComponentTasks.lock) {
        check(!ComponentTasks.busy.value && !LocalCliJobs.hasActiveOperations() &&
            LinuxEnvironmentManager.states.value.values.none { it.phase.busy }) {
            "An environment or component operation is still active"
        }
        synchronized(this@stopForAppExitImpl) {
            check(!appExitInProgress) { "Application exit is already in progress" }
            appExitInProgress = true
            rustHostPaused = true
            activeJob.also { activeJob = null; it?.cancel() }
        }
    }
    try {
        preceding?.join()
        operationLock.withLock {
            rustHostLock.withLock {
                rustHostPaused = true
                // Even after the UI has detached, the local service's actual
                // generation/cleanup is authoritative. This never launches a Bridge.
                RuntimeHostClient.stopForAppExit(context)
                rustHost?.close()
                rustHost = null
                teamHost.value = null
                publishRustHostStatus(LocalServerStatus.Stopped(exitCode = 0))
            }
        }
        // Disconnect the remote transport only; never stop the remote server.
        if (AuthPreferences.currentRemoteMode) RuntimeBridgeHooks.remoteDisconnect()
    } catch (failure: Throwable) {
        appExitInProgress = false
        throw failure
    }
}

internal fun LocalServerManager.autoStartOnAppLaunchImpl(context: Context) {
    if (AuthPreferences.currentRemoteMode) {
        // The server is another machine managed over SSH: no local bootstrap needed
        if (hasInitialAutoStarted.get()) return
        if (!ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) return
        if (!hasInitialAutoStarted.compareAndSet(false, true)) return
        RuntimeBridgeHooks.remoteAutoStart(context)
        return
    }
    // Application and Activity may both request cold startup. One actual
    // attempt per app opening; failure never authorizes another launch.
    if (hasInitialAutoStarted.get()) return
    if (!RuntimeEnvironments.current(context).isInstalled) {
        Log.d(TAG, "[ServerManager] Bootstrap not installed yet, deferring auto-start until installation completes")
        return
    }
    if (!rustHostAvailable(context)) {
        Log.d(TAG, "[ServerManager] No packaged Rust host available")
        return
    }
    // The installed Linux environment opens with the app. An unchosen
    // provider list means no native CLI starts, not a closed environment.
    if (!hasInitialAutoStarted.compareAndSet(false, true)) return
    startServerImpl(context, automaticStart = true)
}

/**
 * Verifies live host/daemon connectivity when the user returns to the app from background.
 * Evicts stale keep-alive sockets, checks remote SSH/bridge health in remote mode, and in
 * local mode validates Rust host responsiveness, missed network switches, and dead daemons.
 */
internal fun LocalServerManager.onAppForegroundedImpl(context: Context) {
    val app = context.applicationContext
    if (AuthPreferences.currentRemoteMode) {
        if (ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) {
            hasInitialAutoStarted.set(true)
            RuntimeBridgeHooks.onAppForegroundedRemote(app)
        }
        return
    }
    managerScope.launch {
        RustLocalBridge.evictIdleConnections()
        RuntimeBridgeHooks.evictHttpConnections()
        if (rustHostPaused) return@launch
        if (!RuntimeEnvironments.current(app).isInstalled || !rustHostAvailable(app)) return@launch
        if (activeJob?.isActive == true) return@launch
        val host = activeRustHost()
        if (host == null) {
            startServerImpl(app, automaticStart = true)
            return@launch
        }
        if (!host.isAlive || host.processExited) {
            if (rustHost === host && !rustHostPaused && !rustHostRestarting && !appExitInProgress && activeJob?.isActive != true) {
                Log.w(TAG, "[ServerManager] Local Rust host exited while backgrounded; auto-rebuilding on foreground return")
                startServerImpl(app, automaticStart = true)
            }
            return@launch
        }
        var probeOk = withContext(Dispatchers.IO) {
            runCatching { host.healthyVersion() != null }.getOrDefault(false)
        }
        if (!probeOk && isCurrentRustHost(host)) {
            delay(600L)
            probeOk = withContext(Dispatchers.IO) {
                runCatching { host.healthyVersion() != null }.getOrDefault(false)
            }
        }
        if (!probeOk) {
            Log.w(TAG, "[ServerManager] Rust host foreground health probe failed twice; tearing down and rebuilding host")
            if (isCurrentRustHost(host) && !rustHostPaused && !rustHostRestarting && !appExitInProgress && activeJob?.isActive != true) {
                scheduleLocalOperation(automaticStart = true) {
                    if (isCurrentRustHost(host)) {
                        shutdownSharedHost(captureRecoveryTargets = true, forRestart = true)
                        startLocalServices(app, forceRestart = false)
                    }
                }
            }
            return@launch
        }
        if (!isCurrentRustHost(host)) return@launch
        val currentNet = LocalNetworkSignature.capture(app)
        val netChanged = synchronized(networkObserverLock) {
            val prev = lastNetworkSignature
            if (currentNet != null && prev != null && LocalNetworkSignature.requiresDaemonRefresh(prev, currentNet)) {
                lastNetworkSignature = currentNet
                true
            } else {
                if (prev == null && currentNet != null) lastNetworkSignature = currentNet
                false
            }
        }
        if (netChanged) {
            refreshLocalServicesForNetworkChange(app)
            return@launch
        }
        reconcileDeadLocalDaemons(app)
    }
}

internal fun LocalServerManager.onLocalEnvironmentReadyImpl(context: Context) {
    if (AuthPreferences.currentRemoteMode) return
    // Environment readiness precedes Agent selection/enable.
    if (rustHostAvailable(context) && RuntimeEnvironments.current(context).isInstalled) {
        startServer(context, forceRestart = false)
    }
}

internal fun LocalServerManager.startServerImpl(
    context: Context,
    forceRestart: Boolean = false,
    automaticStart: Boolean = false,
) {
    if (AuthPreferences.currentRemoteMode) {
        hasInitialAutoStarted.set(true)
        RuntimeBridgeHooks.remoteStart(context, forceRestart)
        return
    }
    if (rustHostAvailable(context)) {
        hasInitialAutoStarted.set(true)
    }
    scheduleLocalOperation(automaticStart = automaticStart) {
        startLocalServices(context, forceRestart)
    }
}

private suspend fun LocalServerManager.startLocalServices(context: Context, forceRestart: Boolean) {
    check(rustHostAvailable(context)) { "Rust local bridge is unavailable in this APK" }
    val runtime = RuntimeEnvironments.current(context)
    startHostForRuntime(context.applicationContext, runtime)
    // Explicit restart is not a preload. Restart only an already running provider in this runtime.
    if (forceRestart) {
        val app = context.applicationContext
        if (currentAgyHubRpcBinding(runtime.id) != null) launchAgyHubStart(app, runtime.id, true)
        if (RustCodexRuntime.existingBinding(app, runtime.id) != null) {
            managerScope.launch { runCatching { RustCodexRuntime.bind(app, true, runtime.id) } }
        }
        if (RustOpenCodeRuntime.activeConnections(app).any { it.runtimeId == runtime.id }) {
            managerScope.launch { runCatching { RustOpenCodeRuntime.bind(app, true, runtime.id) } }
        }
        if (DshLocalRuntime.selectedSession(app) != null && !DshLocalRuntime.wasExplicitlyStopped()) {
            managerScope.launch { runCatching { DshLocalRuntime.prewarmIfInstalled(app, restart = true) } }
        }
    }
    if (!localAgyEnabled(context)) managerScope.launch {
        // A disabled Agent must not delay another Agent's startup.
        stopAllAgyHubs { !localAgyEnabled(context) }
    }
}

private fun LocalServerManager.ensureNetworkObserver(context: Context) {
    val app = context.applicationContext
    synchronized(networkObserverLock) {
        if (networkObserverCallback != null) return
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        lastNetworkSignature = LocalNetworkSignature.capture(app)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkRefresh(app)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleNetworkRefresh(app)
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleNetworkRefresh(app)
            override fun onLost(network: Network) = scheduleNetworkRefresh(app)
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkObserverManager = cm
            networkObserverCallback = callback
        } catch (failure: Exception) {
            Log.w(TAG, "[ServerManager] Default network observation unavailable", failure)
        }
    }
}

private fun LocalServerManager.stopNetworkObserver() {
    synchronized(networkObserverLock) {
        networkRefreshJob?.cancel()
        networkRefreshJob = null
        val callback = networkObserverCallback
        networkObserverCallback = null
        if (callback != null) {
            runCatching { networkObserverManager?.unregisterNetworkCallback(callback) }
        }
        networkObserverManager = null
        lastNetworkSignature = null
    }
}

private fun LocalServerManager.scheduleNetworkRefresh(app: Context) {
    synchronized(networkObserverLock) {
        networkRefreshJob?.cancel()
        networkRefreshJob = managerScope.launch {
            delay(NETWORK_REFRESH_DEBOUNCE_MS)
            val current = LocalNetworkSignature.capture(app) ?: return@launch
            val previous = lastNetworkSignature
            if (previous == null) {
                lastNetworkSignature = current
                return@launch
            }
            if (!LocalNetworkSignature.requiresDaemonRefresh(previous, current)) return@launch
            lastNetworkSignature = current
            refreshLocalServicesForNetworkChange(app)
        }
    }
}

/**
 * Evicts stale sockets and reconciles dead local services when the Android host switches
 * network/proxy/VPN environments, without killing live loopback daemons mid-turn.
 */
private fun LocalServerManager.refreshLocalServicesForNetworkChange(app: Context) {
    if (AuthPreferences.isRemoteEndpoint() || rustHostPaused || activeJob?.isActive == true) return
    RustLocalBridge.evictIdleConnections()
    RuntimeBridgeHooks.evictHttpConnections()
    val host = activeRustHost()
    if (host == null || host.processExited) {
        Log.i(TAG, "[ServerManager] Network environment changed; ensuring the local host")
        startServerImpl(app, automaticStart = true)
        return
    }
    if (!isCurrentRustHost(host)) return
    reconcileDeadLocalDaemons(app)
}

/** The APP opens the selected environment; its private owner launches only
 * the explicitly enabled, installed CLIs in that environment. */
private suspend fun LocalServerManager.startHostForRuntime(app: Context, runtime: RuntimeEnvironment) {
    ensureNetworkObserver(app)
    rustHostLock.withLock {
        rustHostPaused = false
        startRustHostLocked(app, runtime.id)
    }
    LocalAgentLifecycleSignal.requestAdmission()
}

private fun LocalServerManager.reconcileDeadLocalDaemons(app: Context) {
    if (!AuthPreferences.isRemoteEndpoint() && ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) {
        LocalAgentLifecycleSignal.requestAdmission()
    }
}

/** A recovered bridge is not authority to reboot all previously attached environments. */
private fun LocalServerManager.restoreLocalServices(
    app: Context, targets: RetiredLocalServices, skipRuntimeId: String? = null
) {
    val id = RuntimeEnvironments.current(app).id
    if (id != skipRuntimeId && (id in targets.hubs || id in targets.codex ||
            id in targets.openCode || id in targets.dsh)) reconcileDeadLocalDaemons(app)
}

internal fun LocalServerManager.stopServerImpl() {
    if (AuthPreferences.currentRemoteMode) {
        RuntimeBridgeHooks.remoteStop()
        return
    }
    scheduleLocalOperation { shutdownSharedHost() }
}

internal suspend fun LocalServerManager.applyLocalRuntimeSelectionImpl(context: Context, apply: suspend () -> Unit) {
    check(!AuthPreferences.currentRemoteMode)
    val app = context.applicationContext
    apply()
    val runtime = RuntimeEnvironments.current(app)
    // Choosing a new default is not consent to terminate existing work in the old environment.
    // Generation-bound idle retirement handles eligible owners; explicit executor replacement
    // still uses its separate, confirmed releaseEnvironment flow.
    LocalAgentLifecycleSignal.changed()
    selectHub(app, runtime.id)
    if (runtime.isInstalled && rustHostAvailable(app)) startServer(app)
}

internal suspend fun LocalServerManager.leaveLocalRuntimeImpl(context: Context, apply: suspend () -> Unit) {
    check(!AuthPreferences.currentRemoteMode)
    activeJob?.cancelAndJoin()
    val app = context.applicationContext
    val previousRuntime = RuntimeEnvironments.current(app).identity
    operationLock.withLock {
        check(!AuthPreferences.currentRemoteMode)
        hasInitialAutoStarted.set(true)
        apply()
    }
    // An endpoint change cannot prove that another local session/PTY is finished.
    if (RuntimeBindingInventory.isEvictionProtected() || LocalCliJobs.hasActiveOperations() ||
        LocalTerminalManager.sessions.value.any { !it.isExited.value }) return
    // Remote mode releases the former local Agent bindings asynchronously.
    managerScope.launch {
        if (AuthPreferences.currentRemoteMode) {
            runCatching { stopAllAgyHubs { AuthPreferences.currentRemoteMode } }
                .onFailure { Log.w(TAG, "AGY Hub cleanup for previous runtime failed", it) }
        }
    }
    managerScope.launch { RustCodexRuntime.onRuntimeChanged(previousRuntime) }
    managerScope.launch { RustOpenCodeRuntime.onRuntimeChanged(previousRuntime) }
    managerScope.launch { RustClaudeRuntime.onRuntimeChanged(previousRuntime) }
}

internal suspend fun LocalServerManager.releaseEnvironmentImpl(runtimeId: String) = supervisorScope {
    if (localHostForCleanup() == null) return@supervisorScope
    listOf<suspend () -> Unit>(
        { RustOpenCodeRuntime.stopForRuntime(runtimeId) },
        { RustCodexRuntime.stopForRuntime(runtimeId) },
        { RustClaudeRuntime.stopForRuntime(runtimeId) },
        { stopSelectedAgyHub(runtimeId) },
        { DshLocalRuntime.stop(runtimeId) },
        { RustPaseoRuntime.stopForRuntime(runtimeId) },
    ).forEach { release ->
        launch {
            try { release() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { Log.w(TAG, "Environment daemon release failed: $runtimeId", failure) }
        }
    }
}

internal suspend fun LocalServerManager.stopServerCompletelyImpl() {
    if (AuthPreferences.currentRemoteMode) {
        hasInitialAutoStarted.set(true)
        RuntimeBridgeHooks.remoteStopCompletely()
        return
    }
    hasInitialAutoStarted.set(true)
    stopNetworkObserver()
    activeJob?.cancelAndJoin()
    operationLock.withLock {
        shutdownSharedHost()
    }
}

internal fun LocalServerManager.restartServerImpl(context: Context) {
    if (AuthPreferences.currentRemoteMode) {
        hasInitialAutoStarted.set(true)
        RuntimeBridgeHooks.remoteRestart(context)
        return
    }
    hasInitialAutoStarted.set(true)
    scheduleLocalOperation {
        startLocalServices(context, forceRestart = true)
    }
}


/** The existing platform host executes only claimed Rust capability requests. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun LocalServerManager.serveSessionHostRequests(context: Context, session: RustLocalBridge.Session) = supervisorScope {
    val runtimeBinding = AndroidRuntimeBinding(context, session.generation)
    // Launch directly in the one Android runtime owner. Never wait for a
    // Rust reaper/prewarm loop, UI focus, or first chat submission.
    launch { startEnabledLocalClis(context, session, runtimeBinding) }
    if ("cli-stop-idle-v1" in session.capabilities) launch {
        runAndroidCliSleepScheduler(context, session)
    }
    if ("runtime-residency-v1" in session.capabilities) launch {
        val signal=LocalAgentLifecycleSignal
        val terminalChanges=LocalTerminalManager.sessions.flatMapLatest{list->
            if(list.isEmpty()) flowOf(false) else combine(list.map{it.isExited}){it.any{exited->!exited}}
        }
        val heartbeat=flow{while(session.isAlive&&rustHost===session){emit(Unit);delay(15_000)}}
        val events=listOf<Flow<*>>(signal.window,signal.focus,ProviderFocusLeaseStore.activeLeases,signal.startupWindowUntilMs,signal.uiOperations,
            RuntimeBindingInventory.activeAgentWork,RuntimeBindingInventory.pendingApprovalsActive,LocalCliJobs.busy,ComponentTasks.busy,
            LinuxEnvironmentManager.states,LinuxEnvironmentManager.executorChanges,
            AuthPreferences.getInstance(context).observeEnvironmentType(),AgentPersistentStorage.observeActiveProfile(context),
            terminalChanges,LocalAutomationScheduler.runningTaskId,BackgroundChatTurn.receipt,RuntimeSharedBridgeScope.selected)
        (events.map{f->f.map{Unit}}+heartbeat).merge().conflate().collect {
            if(!session.isAlive||rustHost!==session||!isCurrentRustHost(session))return@collect
            val profile=AgentPersistentStorage.configuredProfile(context)
            val headless=RuntimeSharedBridgeScope.selected.value
            val window=headless?.let { LocalAgentLifecycleSignal.Window(it.foreground,it.backgroundSince,it.pressure) } ?: signal.window.value
            val now=SystemClock.elapsedRealtime()
            val activeRuntimeId=RuntimeEnvironments.current(context).id
            val focus=signal.focus.value?.takeIf{headless==null&&it.profile==profile&&!it.remote}?.let{f->JSONObject().put("provider",f.agent?.name?.lowercase(java.util.Locale.ROOT)?:JSONObject.NULL).put("runtimeId",f.runtimeId).put("profile",f.profile)}
            val protectedProviders=if(headless==null) ProviderFocusLeaseStore.protectedProviders(activeRuntimeId) else emptyList()
            val external=platformHostHasActiveWork()
            val body=JSONObject().put("profile",profile).put("foreground",window.foreground).put("pressure",window.pressure)
                .put("backgroundAgeMs",window.backgroundSince?.let{(now-it).coerceAtLeast(0L)}?:JSONObject.NULL)
                .put("startupRemainingMs",signal.startupWindowUntilMs.value?.let{(it-now).coerceAtLeast(0L)}?:JSONObject.NULL)
                .put("focus",focus?:JSONObject.NULL)
                .put("protectedProviders",org.json.JSONArray(protectedProviders))
                .put("externalWork",external)
            try {
                val binding = runtimeBinding.observe()
                if (binding.getString("profile") == profile && isCurrentRustHost(session) &&
                    AgentPersistentStorage.configuredProfile(context) == profile) {
                    session.publishHostActivity(body.put("runtimeBinding", binding))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Missing observation cannot authorize either launch or idle retirement. */ }
        }
    }
    val permits = kotlinx.coroutines.sync.Semaphore(4)
    while (session.isAlive && rustHost === session) {
        if (!isCurrentRustHost(session)) { delay(250); continue }
        permits.acquire()
        val item = try { session.nextSessionHostRequest() }
        catch (cancelled: CancellationException) { permits.release(); throw cancelled }
        catch (_: Exception) { permits.release(); delay(250); continue }
        if (item == null) { permits.release(); continue }
        launch {
            try {
                val id = item.getLong("requestId")
                val request = item.getJSONObject("request")
                val profile = request.getString("profile")
                val remaining = item.optLong("remainingMs", 0L)
                val stamp = item.optJSONObject("runtimeBinding")
                fun current() = isCurrentRustHost(session) && AgentPersistentStorage.configuredProfile(context) == profile &&
                    !AuthPreferences.isRemoteEndpoint() &&
                    runCatching { RuntimeSharedBridgeScope.selected.value?.confirm(context); stamp == null || runtimeBinding.matches(stamp) }.getOrDefault(false)
                fun originalHostAlive() = session.isAlive && rustHost === session
                var prepared: RuntimeBridgeHooks.SessionHostReceipt? = null
                var receiptAttempted = false
                suspend fun releaseKnown() {
                    val value=prepared ?: return
                    prepared=null
                    withContext(NonCancellable){runCatching{value.releaseIfUnclaimed()}}
                }
                try {
                    check(current() && remaining>0){"Platform host request expired or changed scope"}
                    val reqKind = request.optString("kind")
                    val reqProvider = request.optString("provider")
                    if (reqKind == "prepare" && reqProvider.isNotBlank() && CliLaunchCircuitBreaker.isTripped(reqProvider)) {
                        throw IllegalStateException("Provider $reqProvider failed repeatedly; retry explicitly after checking login or environment")
                    }
                    kotlinx.coroutines.withTimeout(remaining) {
                        prepared = try {
                            RuntimeBridgeHooks.executeSessionHostCapability(context, request)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (firstFailure: Exception) {
                            val retryDelay = if (reqKind == "prepare" && reqProvider.isNotBlank()) {
                                CliLaunchCircuitBreaker.recordFailure(reqProvider)
                            } else {
                                null
                            }
                            if (retryDelay != null && current()) {
                                delay(retryDelay)
                                check(current()) { "Platform host scope changed before retry" }
                                try {
                                    RuntimeBridgeHooks.executeSessionHostCapability(context, request)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (secondFailure: Exception) {
                                    CliLaunchCircuitBreaker.recordFailure(reqProvider)
                                    throw secondFailure
                                }
                            } else {
                                throw firstFailure
                            }
                        }
                    }
                    if (reqKind == "prepare" && reqProvider.isNotBlank()) {
                        CliLaunchCircuitBreaker.recordSuccess(reqProvider)
                    }
                    val receipt=checkNotNull(prepared)
                    if(!current()){
                        releaseKnown()
                        if(originalHostAlive()) runCatching{session.completeSessionHostRequest(id,false,null,"Platform host scope changed")}
                        return@launch
                    }
                    receiptAttempted=true
                    val accepted=try{session.completeSessionHostRequest(id,true,receipt.result,null)}
                        catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){null}
                    if(accepted==false)releaseKnown()
                } catch(timeout:kotlinx.coroutines.TimeoutCancellationException){
                    if(!receiptAttempted && originalHostAlive())runCatching{session.completeSessionHostRequest(id,false,null,"Platform host request timed out")}
                } catch(cancelled:CancellationException){throw cancelled}
                catch(failure:Exception){
                    android.util.Log.w(
                        "LocalServerRustHost",
                        "Session host capability failed (id=$id, kind=${request.optString("kind")}, provider=${request.optString("provider")}): ${failure.message}",
                        failure,
                    )
                    val detail = failure.message?.trim()?.takeIf { it.isNotEmpty() }?.take(300)
                        ?: "Platform host could not prepare the requested capability"
                    if(!receiptAttempted && originalHostAlive())runCatching{session.completeSessionHostRequest(id,false,null,detail)}
                } finally { if(!receiptAttempted)releaseKnown() }
            } catch(cancelled:CancellationException){throw cancelled} catch(_:Exception){
                // Malformed response: drop this private envelope, never run or retry it.
            } finally { permits.release() }
        }
    }
}

/** Restore saved enablement when available, independently of native Bridge readiness. */
internal fun loadStartupProviderSelection(context: Context, session: RustLocalBridge.Session) {
    try {
        val selected = session.call("/api/v2/providers/selection", timeoutSeconds = 3)
            .getJSONObject("selection").getJSONArray("enabled")
        if (selected.length() > 0) applyProviderSelectionProjection(context, selected)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Keep the last Android-confirmed selection. A failed read never rewrites it.
        Log.w("LocalServerRustHost", "Saved provider selection could not be restored", failure)
    }
}

internal fun applyProviderSelectionProjection(context:Context,enabled:org.json.JSONArray):Set<ai.antigem.domain.model.AgentKind>{
    val values=(0 until enabled.length()).map{enabled.getString(it)}.toSet()
    val agents=ai.antigem.domain.model.AgentKind.entries.filter{it.name.lowercase(java.util.Locale.ROOT) in values}.toSet()
    ai.antigem.data.agent.AgentPreferences.publishRustSelection(context,agents);return agents
}
private suspend fun LocalServerManager.stopDisabledDshForSelection(context: Context, host: RustLocalBridge.Session) {
    fun current() = activeRustHost() === host &&
        ai.antigem.domain.model.AgentKind.DSH !in ai.antigem.data.agent.AgentPreferences.enabledSync(context)
    check(current()) { "DSH provider selection owner changed" }
    val targets = NativeServiceInventoryReader.dshStopTargets(host.serviceInventory())
    check(current()) { "DSH provider selection owner changed" }
    for ((runtimeId, executionId) in targets) {
        DshLocalRuntime.stop(runtimeId, expectedHost = host, nativeExecutionId = executionId, stillRequested = ::current)
    }
    check(current()) { "DSH provider selection owner changed" }
}

internal suspend fun LocalServerManager.applyProviderSelectionReceipt(context:Context,enabled:org.json.JSONArray){
    val previous=if(ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) ai.antigem.data.agent.AgentPreferences.enabledSync(context) else emptySet()
    val agents=applyProviderSelectionProjection(context,enabled)
    val host=checkNotNull(activeRustHost())
    val runtime=RuntimeEnvironments.current(context)
    for(agent in agents-previous){
        LocalAgentLifecycleSignal.reenable(context,agent,runtime.id)
    }
    RustCodexRuntime.stopIfDisabled(context);RustOpenCodeRuntime.stopIfDisabled(context)
    if(ai.antigem.domain.model.AgentKind.CLAUDE !in agents)RustClaudeRuntime.stopForRuntime(null){ai.antigem.domain.model.AgentKind.CLAUDE !in ai.antigem.data.agent.AgentPreferences.enabledSync(context)}
    if(ai.antigem.domain.model.AgentKind.AGY !in agents)stopAllAgyHubs{!localAgyEnabled(context)}
    if (ai.antigem.domain.model.AgentKind.DSH !in agents) stopDisabledDshForSelection(context, host)
    LocalAgentLifecycleSignal.changed();LocalAgentLifecycleSignal.requestAdmission()
}

private object RustHostCrashRecovery {
    private const val WINDOW_MS = 60_000L
    private val BACKOFFS_MS = longArrayOf(500L, 2_000L, 5_000L)
    private val recentExits = ArrayDeque<Long>()

    @Synchronized
    fun nextBackoffMs(nowMs: Long = SystemClock.elapsedRealtime()): Long? {
        while (recentExits.isNotEmpty() && nowMs - recentExits.first() > WINDOW_MS) {
            recentExits.removeFirst()
        }
        if (recentExits.size >= BACKOFFS_MS.size) return null
        val delayMs = BACKOFFS_MS[recentExits.size]
        recentExits.addLast(nowMs)
        return delayMs
    }
}
