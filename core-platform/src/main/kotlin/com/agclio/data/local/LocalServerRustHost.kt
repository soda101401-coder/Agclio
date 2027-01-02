package com.agclio.data.local

import com.agclio.data.agent.BackgroundChatTurn
import com.agclio.data.automation.LocalAutomationScheduler
import com.agclio.data.local.LocalServerManager.RetiredLocalServices
import com.agclio.data.local.LocalServerManager.RustHostConnection
import com.agclio.data.preferences.AppRuntimeStrategyPreferences
import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

internal fun LocalServerManager.rustHostConnectionImpl(): RustHostConnection {
    val session = rustHost
    val status = _rustHostStatus.value
    return if (session == null || !ownsRustHostProcess(session)) {
        RustHostConnection(null, if (status is LocalServerStatus.Running) LocalServerStatus.Idle else status, emptyList())
    } else {
        RustHostConnection(session.generation, status, session.capabilities.toList(), session.baseUrl)
    }
}

internal suspend fun LocalServerManager.rustHostVersionImpl(expectedGeneration: String?): String? =
    withContext(Dispatchers.IO) {
        val session = rustHost?.takeIf { it.generation == expectedGeneration && isCurrentRustHost(it) }
            ?: return@withContext null
        val version = runCatching { session.healthyVersion() }.getOrNull()
        version?.takeIf { isCurrentRustHost(session) }
    }

internal suspend fun LocalServerManager.nativeServiceInventoryImpl(): NativeServiceInventory =
    withContext(Dispatchers.IO) {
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
                NativeServiceEntry(RuntimeExecutionAgent.DSH, NativeServicePhase.UNKNOWN),
            )
        }
        if (isCurrentRustHost(host)) NativeServiceInventory(host.generation, rows)
        else NativeServiceInventory(null, emptyList())
    }

internal fun LocalServerManager.initializeRustHostImpl(context: Context) {
    ManagedCliLifecycleRegistry.initializeAll(context)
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
    context: Context,
    userInitiated: Boolean = false,
): RustLocalBridge.Session = withContext(Dispatchers.IO) {
    // Coalesce concurrent callers while a restart is in progress instead of failing with rustHostPaused.
    rustHostRestartDeferred?.let { pending ->
        runCatching { withTimeout(10_000L) { pending.await() } }
    }
    rustHostLock.withLock {
        check(!appExitInProgress) { "Application exit is in progress" }
        if (userInitiated) rustHostPaused = false
        check(!rustHostPaused || rustHostRestarting) {
            "Rust host was stopped. Start it from the connection settings."
        }
        startRustHostLocked(context)
    }
}

internal fun LocalServerManager.startRustHostImpl(context: Context, restart: Boolean = false) {
    val app = context.applicationContext
    if (!rustHostAvailable(app)) return
    scheduleLocalOperation {
        val previousHost = rustHost
        val recovering = previousHost != null && (restart || (!previousHost.isAlive && !rustHostPaused))
        val gate = CompletableDeferred<Unit>()
        rustHostRestartDeferred = gate
        rustHostRestarting = true
        try {
            val retired = if (recovering || previousHost?.let { !it.isAlive && !it.processExited } == true) {
                shutdownSharedHost(captureRecoveryTargets = recovering, forRestart = true)
            } else {
                RetiredLocalServices()
            }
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
            ManagedCliLifecycleRegistry.recoveryTargetsFromInventory(inventory) {
                ManagedCliLifecycleRegistry.projectedRecoveryTargets(session)
            }
        } else {
            RetiredLocalServices()
        }
        stopRustHostLocked()
        session to recovery
    }
    // These are Android projections, not additional native stop requests.
    // Do not hold the Host lock while acquiring an instance operation lock.
    val clean = _rustHostStatus.value is LocalServerStatus.Stopped
    ManagedCliLifecycleRegistry.retireAllHostBindings(stoppedHost, cleanExit = clean)
    recovery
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
            ManagedCliLifecycleRegistry.recordCleanHostShutdown(session)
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

@OptIn(ExperimentalCoroutinesApi::class)
private fun LocalServerManager.startRustHostLocked(
    context: Context,
    skipRecoveryRuntimeId: String? = null,
): RustLocalBridge.Session {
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
    val recovery = retired?.let { ManagedCliLifecycleRegistry.projectedRecoveryTargets(it) } ?: RetiredLocalServices()
    publishRustHostStatus(LocalServerStatus.Starting)
    try {
        retired?.close()
        val observed = RuntimeHostClient.sharedBridgeOwner(context)
        val confirmed = when (observed.phase) {
            RuntimeSharedBridgePhase.RUNNING ->
                if (observed.baseUrl != null) observed else RuntimeHostClient.awaitSharedBridge(context, observed)
            RuntimeSharedBridgePhase.STARTING -> RuntimeHostClient.awaitSharedBridge(context, observed)
            RuntimeSharedBridgePhase.STOPPING -> {
                val settled = RuntimeHostClient.awaitSharedBridge(context, observed, allowStopping = true)
                when (settled.phase) {
                    RuntimeSharedBridgePhase.RUNNING ->
                        if (settled.baseUrl != null) settled else RuntimeHostClient.awaitSharedBridge(context, settled)
                    RuntimeSharedBridgePhase.STARTING -> RuntimeHostClient.awaitSharedBridge(context, settled)
                    RuntimeSharedBridgePhase.IDLE, RuntimeSharedBridgePhase.FAILED -> {
                        val ticket = RuntimeHostClient.startSharedBridgeOwner(context, settled.serviceGeneration)
                        RuntimeHostClient.awaitSharedBridge(context, settled, ticket)
                    }
                    RuntimeSharedBridgePhase.STOPPING ->
                        error("Android Bridge is still stopping; wait for its native cleanup receipt")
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
        ManagedCliLifecycleRegistry.onHostAttached(context, session, managerScope)
        managerScope.launch(Dispatchers.IO) {
            if ("runtime-residency-v1" in session.capabilities) {
                // One-time legacy import. The Rust policy receipt is the sole authority afterwards.
                runCatching {
                    val policy = session.call("/api/v2/runtime/lifecycle").getJSONObject("lifecycle")
                    if (!policy.has("strategy") || policy.isNull("strategy")) {
                        val legacy = AppRuntimeStrategyPreferences.strategy(context).value.name.lowercase(Locale.ROOT)
                        session.call("/api/v2/runtime/lifecycle", JSONObject().put("importLegacyStrategy", legacy))
                    }
                }
            }
            if (!session.serviceOwned) {
                serveSessionHostRequests(context.applicationContext, session)
            } else {
                publishServiceOwnedActivityLoop(context.applicationContext, session, confirmed)
            }
        }
        managerScope.launch(Dispatchers.IO) {
            val phone = managerScope.launch(Dispatchers.IO) {
                maintainPhoneSocket(context.applicationContext, session)
            }
            val browser = managerScope.launch(Dispatchers.IO) {
                maintainBrowserSocket(context.applicationContext, session)
            }
            try {
                monitorRustHostExit(context.applicationContext, session)
            } finally {
                browser.cancel()
                phone.cancel()
            }
        }
        if (retired != null) {
            restoreLocalServices(context.applicationContext, recovery, skipRecoveryRuntimeId)
        }
        return session
    } catch (failure: Exception) {
        runCatching { rustHost?.close() }.onFailure { failure.addSuppressed(it) }
        // retired was already closed before attachment; never restore a closed dead handle.
        if (rustHost?.processExited != false) rustHost = null
        teamHost.value = null
        publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host startup failed"))
        throw failure
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun LocalServerManager.publishServiceOwnedActivityLoop(
    selected: Context,
    session: RustLocalBridge.Session,
    confirmed: RuntimeSharedBridgeConnection,
) {
    val changes = listOf(
        LocalAgentLifecycleSignal.window.map { Unit },
        LocalAgentLifecycleSignal.focus.map { Unit },
        ProviderFocusLeaseStore.activeLeases.map { Unit },
        LinuxEnvironmentManager.executorChanges.map { Unit },
        LinuxEnvironmentManager.states.map { Unit },
        AuthPreferences.getInstance(selected).observeEnvironmentType().map { Unit },
        AuthPreferences.getInstance(selected).observeRemoteMode().map { Unit },
        AuthPreferences.getInstance(selected).observeBridgeEndpoints().map { Unit },
        AgentPersistentStorage.observeActiveProfile(selected).map { Unit },
        LocalAgentLifecycleSignal.uiOperations.map { Unit },
        LocalCliJobs.busy.map { Unit },
        ComponentTasks.busy.map { Unit },
        LocalTerminalManager.sessions.flatMapLatest { sessions ->
            val local = sessions.filterNot { it.serviceOwned }
            if (local.isEmpty()) flowOf(Unit) else combine(local.map { it.isExited }) { Unit }
        },
        LocalAutomationScheduler.runningTaskId.map { Unit },
        BackgroundChatTurn.receipt.map { Unit },
        RuntimeBridgeHooks.nativeMemoryChanges,
    )
    // Only emit a low-frequency fallback refresh while the UI is in the foreground.
    // In the background, real state transitions are pushed immediately by `changes`
    // without waking a frozen/tombstoned `:runtime` process every 15 seconds.
    val heartbeat = LocalAgentLifecycleSignal.window
        .map { it.foreground }
        .distinctUntilChanged()
        .flatMapLatest { foreground ->
            if (!foreground) {
                emptyFlow()
            } else {
                flow {
                    while (rustHost === session && !session.processExited) {
                        delay(60_000)
                        emit(Unit)
                    }
                }
            }
        }
    (changes + heartbeat).merge().conflate().collect {
        if (rustHost === session && !session.processExited) {
            runCatching {
                if (AuthPreferences.isRemoteEndpoint()) {
                    RuntimeHostClient.releaseSharedBridgeActivity(selected, confirmed)
                } else {
                    RuntimeHostClient.updateSharedBridgeActivity(selected, confirmed)
                }
            }
        }
    }
}

private suspend fun LocalServerManager.monitorRustHostExit(
    app: Context,
    session: RustLocalBridge.Session,
) {
    session.awaitExit()
    // A detached UI handle or a transient browser socket failure is not Rust
    // owner retirement. Destroy only renderers of the confirmed dead Bridge.
    if (session.processExited) RuntimeBridgeHooks.retireBrowserHost?.let { retire ->
        managerScope.launch(Dispatchers.IO) {
            try {
                retire(session.generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Native browser host retirement failed", failure)
            }
        }
    }
    val exitedUnexpectedly = rustHostLock.withLock {
        if (rustHost === session && session.processExited) {
            teamHost.value = null
            publishRustHostStatus(LocalServerStatus.Error("Rust host exited unexpectedly"))
            true
        } else {
            false
        }
    }
    if (exitedUnexpectedly && LocalAgentLifecycleSignal.window.value.foreground &&
        !AuthPreferences.currentRemoteMode && !rustHostPaused && !rustHostRestarting && !appExitInProgress
    ) {
        val backoffMs = RustHostCrashRecovery.nextBackoffMs()
        if (backoffMs != null) {
            Log.w(TAG, "[ServerManager] Rust host exited in foreground; auto-rebuilding in ${backoffMs}ms")
            delay(backoffMs)
            if (LocalAgentLifecycleSignal.window.value.foreground && !AuthPreferences.currentRemoteMode &&
                !rustHostPaused && !rustHostRestarting && !appExitInProgress && activeJob?.isActive != true
            ) {
                startServerImpl(app, automaticStart = true)
            }
        } else {
            Log.e(TAG, "[ServerManager] Rust host crash-loop breaker tripped (3 exits within 60s); halting auto-restart")
        }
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
        check(
            !ComponentTasks.busy.value && !LocalCliJobs.hasActiveOperations() &&
                LinuxEnvironmentManager.states.value.values.none { it.phase.busy }
        ) {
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
        if (!com.agclio.data.agent.AgentPreferences.hasChosenSync(context)) return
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
        if (com.agclio.data.agent.AgentPreferences.hasChosenSync(app)) {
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
        reconcileForegroundOwner(
            owner = activeRustHost(),
            processExited = { it.processExited },
            onMissingOrExited = { host ->
                if (host == null) {
                    // Reattachment resolves the actual Android service owner.
                    startServerImpl(app, automaticStart = true)
                } else if (rustHost === host && !rustHostPaused && !rustHostRestarting &&
                    !appExitInProgress && activeJob?.isActive != true) {
                    Log.w(TAG, "[ServerManager] Local Rust host exited while backgrounded; auto-rebuilding on foreground return")
                    startServerImpl(app, automaticStart = true)
                }
                return@launch
            },
            onOwned = { host ->
                if (!isCurrentRustHost(host)) return@launch
            },
        )
        // A registered, living owner is not a failed startup just because an
        // HTTP status call is slow. Normal native requests/WS reattach and
        // monitorRustHostExit already own recovery; explicit restart is unchanged.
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
    val app = context.applicationContext
    startHostForRuntime(app, runtime)
    // Explicit restart is not a preload. Restart only an already running provider in this runtime.
    if (forceRestart) {
        ManagedCliLifecycleRegistry.restartRunningInRuntime(app, runtime.id, managerScope)
    }
    ManagedCliLifecycleRegistry.stopDisabledDuringStart(app, managerScope)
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
        Log.d(TAG, "[ServerManager] Network environment changed; ensuring the local host")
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
    if (!AuthPreferences.isRemoteEndpoint() && com.agclio.data.agent.AgentPreferences.hasChosenSync(app)) {
        LocalAgentLifecycleSignal.requestAdmission()
    }
}

/** A recovered bridge is not authority to reboot all previously attached environments. */
private fun LocalServerManager.restoreLocalServices(
    app: Context,
    targets: RetiredLocalServices,
    skipRuntimeId: String? = null,
) {
    val id = RuntimeEnvironments.current(app).id
    if (id != skipRuntimeId && targets.containsRuntime(id)) reconcileDeadLocalDaemons(app)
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
    ManagedCliLifecycleRegistry.onRuntimeSelected(app, runtime.id)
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
        LocalTerminalManager.sessions.value.any { !it.isExited.value }
    ) return
    // Remote mode releases the former local Agent bindings asynchronously.
    ManagedCliLifecycleRegistry.notifyLeaveLocalRuntime(previousRuntime, managerScope)
}

internal suspend fun LocalServerManager.releaseEnvironmentImpl(runtimeId: String) {
    if (localHostForCleanup() == null) return
    ManagedCliLifecycleRegistry.releaseEnvironment(runtimeId)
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
