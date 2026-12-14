package ai.antigem.data.local

import ai.antigem.data.local.LocalServerManager.AgyHubPreviewPhase
import ai.antigem.data.local.LocalServerManager.RetiredLocalServices
import ai.antigem.data.local.LocalServerManager.RustHostConnection
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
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
    managerScope.launch {
        try {
            ensureRustHost(app)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.e(TAG, "Rust host startup failed", failure)
        }
    }
}

internal suspend fun LocalServerManager.ensureRustHostImpl(context: Context): RustLocalBridge.Session = withContext(Dispatchers.IO) {
    rustHostLock.withLock {
        check(!rustHostPaused) { "Rust host was stopped. Start it from the connection settings." }
        startRustHostLocked(context)
    }
}

internal fun LocalServerManager.startRustHostImpl(context: Context, restart: Boolean = false) {
    val app = context.applicationContext
    if (!rustHostAvailable(app)) return
    scheduleLocalOperation {
        val previousHost = rustHost
        val recovering = previousHost != null && (restart || (!previousHost.isAlive && !rustHostPaused))
        val retired = if (recovering || previousHost?.let { !it.isAlive && !it.processExited } == true) {
            shutdownSharedHost(captureRecoveryTargets = recovering)
        } else RetiredLocalServices()
        // The explicit public-host control is not an Agent startup command.
        // On restart, recover only the native services that belonged to the retired host.
        rustHostLock.withLock {
            rustHostPaused = false
            startRustHostLocked(app)
        }
        restoreLocalServices(app, retired)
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

private suspend fun LocalServerManager.shutdownSharedHost(captureRecoveryTargets: Boolean = false): RetiredLocalServices = withContext(NonCancellable) {
    // Block new launches before asking the native owners to stop.
    val (stoppedHost, recovery) = rustHostLock.withLock {
        rustHostPaused = true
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

private fun LocalServerManager.startRustHostLocked(context: Context, skipRecoveryRuntimeId: String? = null): RustLocalBridge.Session {
    check(rustHostAvailable(context)) { "Rust host is unavailable for this connection" }
    check(rustHost?.let { !it.isAlive && !it.processExited } != true) { "Previous Rust host has not exited; explicitly retry stop" }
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
        val session = RustLocalBridge.start(context.applicationContext)
        rustHost = session
        teamHost.value = session.takeIf { "mcp-team" in it.capabilities }
        publishRustHostStatus(LocalServerStatus.Running())
        managerScope.launch {
            session.awaitExit()
            rustHostLock.withLock {
                if (rustHost === session && session.processExited) {
                    teamHost.value = null
                    publishRustHostStatus(LocalServerStatus.Error("Rust host exited unexpectedly"))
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
        if (rustHost?.processExited != false) rustHost = retired
        teamHost.value = null
        publishRustHostStatus(LocalServerStatus.Error(failure.message ?: "Rust host startup failed"))
        throw failure
    }
}

private fun LocalServerManager.scheduleLocalOperation(operation: suspend () -> Unit): Unit = synchronized(this) {
    val previous = activeJob
    previous?.cancel()
    activeJob = managerScope.launch {
        previous?.join()
        operationLock.withLock {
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

internal fun LocalServerManager.forceKillAllImpl() {
    if (AuthPreferences.currentRemoteMode) {
        // Leaving the app must not stop the server: only drop the SSH connection and its forwards
        RuntimeBridgeHooks.remoteDisconnect()
        return
    }
    activeJob?.cancel()
    activeJob = null
    _status.value = LocalServerStatus.Stopped(exitCode = 0)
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
    // Recover a failed/exited host on the next visible activity entry,
    // without restarting a deliberately stopped host or duplicating startup.
    val alreadyAutoStarted = hasInitialAutoStarted.get()
    if (alreadyAutoStarted) {
        if (rustHostPaused || activeJob?.isActive == true) return
        if (activeRustHost() != null) {
            reconcileDeadLocalDaemons(context.applicationContext)
            return
        }
    }
    if (!RuntimeEnvironments.current(context).isInstalled) {
        Log.d(TAG, "[ServerManager] Bootstrap not installed yet, deferring auto-start until installation completes")
        return
    }
    if (!rustHostAvailable(context)) {
        Log.d(TAG, "[ServerManager] No packaged Rust host available")
        return
    }
    if (!ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) {
        // the server starts with the agent flags: wait for the first-launch agent choice
        Log.d(TAG, "[ServerManager] Agents not chosen yet, deferring auto-start until the choice is made")
        return
    }
    if (!alreadyAutoStarted && !hasInitialAutoStarted.compareAndSet(false, true)) return
    startServer(context, forceRestart = false)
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
        if (!RuntimeEnvironments.current(app).isInstalled ||
            !rustHostAvailable(app) ||
            !ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)
        ) return@launch
        if (activeJob?.isActive == true) return@launch
        val host = activeRustHost()
        if (host == null) {
            hasInitialAutoStarted.set(true)
            startServer(app, forceRestart = false)
            return@launch
        }
        val healthy = runCatching { host.healthyVersion() != null }.getOrDefault(false)
        if (!healthy) {
            Log.w(TAG, "[ServerManager] Rust host unresponsive on foreground resume; restarting")
            startRustHost(app, restart = true)
            return@launch
        }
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
    // Wait for the first Agent choice before starting the selected local services.
    if (rustHostAvailable(context) &&
        ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)) {
        startServer(context, forceRestart = false)
    }
}

internal fun LocalServerManager.startServerImpl(context: Context, forceRestart: Boolean = false) {
    if (AuthPreferences.currentRemoteMode) {
        hasInitialAutoStarted.set(true)
        RuntimeBridgeHooks.remoteStart(context, forceRestart)
        return
    }
    if (rustHostAvailable(context)) {
        hasInitialAutoStarted.set(true)
    }
    scheduleLocalOperation {
        startLocalServices(context, forceRestart)
    }
}

private suspend fun LocalServerManager.startLocalServices(context: Context, forceRestart: Boolean) {
    check(rustHostAvailable(context)) { "Rust local bridge is unavailable in this APK" }
    val runtime = RuntimeEnvironments.current(context)
    startHostAndEnabledLocalServices(context.applicationContext, runtime, forceRestart)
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
 * Restarts currently active local model daemons (AGY, Codex, OpenCode, DSH) when the
 * Android host switches network/proxy/VPN environments so child processes pick up fresh
 * proxy and DNS settings instead of hanging on stale launch-time environment variables.
 */
private fun LocalServerManager.refreshLocalServicesForNetworkChange(app: Context) {
    if (AuthPreferences.isRemoteEndpoint() || rustHostPaused || activeJob?.isActive == true) return
    val host = activeRustHost() ?: return
    val targets = projectedRecoveryTargets(host)
    val dshRuntimes = targets.dsh.toMutableSet()
    val selectedRuntime = RuntimeEnvironments.current(app)
    if (selectedRuntime.isInstalled && selectedRuntime.supportsStdio &&
        (selectedRuntime is RuntimeEnvironment.Termux || selectedRuntime is RuntimeEnvironment.IndependentLinux) &&
        DshLocalRuntime.isAgentEnabled(app) && !DshLocalRuntime.usesRemoteEndpoint(app) &&
        !DshLocalRuntime.wasExplicitlyStopped()
    ) {
        val phase = DshLocalRuntime.status.value.phase
        if (phase == DshLocalRuntime.Phase.ERROR || phase == DshLocalRuntime.Phase.STOPPED) {
            dshRuntimes.add(selectedRuntime.id)
        }
    }
    val runtimeIds = targets.hubs + targets.codex + targets.openCode + dshRuntimes
    if (runtimeIds.isEmpty()) return
    for (id in runtimeIds) {
        val runtime = RuntimeEnvironments.byId(app, id) ?: continue
        val services = buildSet {
            if (id in targets.hubs) add(RuntimeExecutionAgent.AGY)
            if (id in targets.codex) add(RuntimeExecutionAgent.CODEX)
            if (id in targets.openCode) add(RuntimeExecutionAgent.OPENCODE)
            if (id in dshRuntimes) add(RuntimeExecutionAgent.DSH)
        }
        if (services.isEmpty()) continue
        Log.i(TAG, "[ServerManager] Network environment changed; restarting active local services in $id: $services")
        startEnabledLocalServices(app, runtime, restart = true, services = services, selectedOnly = false)
    }
}

/** Start the shared host and prepare enabled CLI launches concurrently.
 * Native admission still waits for the same authenticated host generation. */
private suspend fun LocalServerManager.startHostAndEnabledLocalServices(
    app: Context, runtime: RuntimeEnvironment, restart: Boolean = false
) {
    ensureNetworkObserver(app)
    // Host startup runs on managerScope so a subsequent scheduleLocalOperation()
    // cancellation does not abort in-flight concurrent Agent warmups awaiting it.
    val host = managerScope.async(Dispatchers.IO) {
        rustHostLock.withLock {
            rustHostPaused = false
            startRustHostLocked(app, runtime.id)
        }
    }
    startEnabledLocalServices(app, runtime, restart, pendingHost = host)
    host.await()
}

/**
 * Re-warms enabled local daemons (currently DSH) that exited unexpectedly while the
 * shared Rust host remained alive (e.g. Android LMK or background process sweeps).
 */
private fun LocalServerManager.reconcileDeadLocalDaemons(app: Context) {
    if (AuthPreferences.isRemoteEndpoint() || !ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) return
    val runtime = RuntimeEnvironments.current(app)
    if (!runtime.isInstalled || !runtime.supportsStdio) return
    if (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux) {
        val focusedAgent = ai.antigem.data.agent.AgentPreferences.lastFocusedAgentSync(app)
        if (focusedAgent == ai.antigem.domain.model.AgentKind.CODEX &&
            RustCodexRuntime.managesLocal(app) &&
            RustCodexRuntime.isAgentEnabled(app) &&
            RustCodexRuntime.existingBinding(app, runtime.id) == null
        ) {
            managerScope.launch {
                try {
                    RustCodexRuntime.bind(app, restart = false, runtimeId = runtime.id, preparedRuntime = runtime)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (missing: RustCodexRuntime.CliNotInstalled) {
                    Log.d(TAG, "Codex is not installed in ${runtime.id}")
                } catch (failure: Exception) {
                    Log.w(TAG, "Codex foreground recovery failed in ${runtime.id}", failure)
                }
            }
        }
        if (focusedAgent == ai.antigem.domain.model.AgentKind.OPENCODE &&
            RustOpenCodeRuntime.isAgentEnabled(app) &&
            RustOpenCodeRuntime.activeConnections(app).none { it.runtimeId == runtime.id }
        ) {
            managerScope.launch {
                try {
                    RustOpenCodeRuntime.bind(app, restart = false, runtimeId = runtime.id, preparedRuntime = runtime)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "OpenCode foreground recovery failed in ${runtime.id}", failure)
                }
            }
        }
        if (DshLocalRuntime.isAgentEnabled(app) &&
            !DshLocalRuntime.usesRemoteEndpoint(app) &&
            !DshLocalRuntime.wasExplicitlyStopped()
        ) {
            val phase = DshLocalRuntime.status.value.phase
            if (DshLocalRuntime.currentSession() == null &&
                phase != DshLocalRuntime.Phase.STARTING &&
                phase != DshLocalRuntime.Phase.INSTALLING &&
                phase != DshLocalRuntime.Phase.RUNNING
            ) {
                managerScope.launch {
                    try {
                        DshLocalRuntime.prewarmIfInstalled(app, restart = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "DSH background recovery failed in ${runtime.id}", failure)
                    }
                }
            }
        }
    }
}

/** Restore only persistent services previously bound in each runtime. */
private fun LocalServerManager.restoreLocalServices(app: Context, targets: RetiredLocalServices, skipRuntimeId: String? = null) {
    for (id in targets.hubs + targets.codex + targets.openCode + targets.dsh) {
        if (id == skipRuntimeId) continue
        val runtime = RuntimeEnvironments.byId(app, id) ?: continue
        val services = buildSet {
            if (id in targets.hubs) add(RuntimeExecutionAgent.AGY)
            if (id in targets.codex) add(RuntimeExecutionAgent.CODEX)
            if (id in targets.openCode) add(RuntimeExecutionAgent.OPENCODE)
            if (id in targets.dsh) add(RuntimeExecutionAgent.DSH)
        }
        startEnabledLocalServices(app, runtime, services = services, selectedOnly = false)
    }
}

/** Warm the selected environment's persistent services independently. Each
 * native runtime keeps its existing per-environment startup gate and binding.
 * Session-scoped CLIs (e.g. Claude) remain on demand. No downloads here. */
private fun LocalServerManager.startEnabledLocalServices(app: Context, runtime: RuntimeEnvironment, restart: Boolean = false,
    services: Set<RuntimeExecutionAgent> = setOf(RuntimeExecutionAgent.AGY, RuntimeExecutionAgent.CODEX, RuntimeExecutionAgent.OPENCODE, RuntimeExecutionAgent.DSH),
    selectedOnly: Boolean = true, pendingHost: Deferred<RustLocalBridge.Session>? = null) {
    if (!runtime.isInstalled || AuthPreferences.isRemoteEndpoint() ||
        !ai.antigem.data.agent.AgentPreferences.hasChosenSync(app)) return
    val existingHost = activeRustHost()
    if (pendingHost == null && existingHost == null) return
    // Await the shared host only when admitting a prepared CLI launch.
    val warmupHost: suspend () -> RustLocalBridge.Session = {
        val host = pendingHost?.await() ?: checkNotNull(existingHost)
        if (rustHostPaused || !isCurrentRustHost(host) ||
            (selectedOnly && RuntimeEnvironments.current(app).id != runtime.id)) {
            throw CancellationException("CLI warmup scope changed")
        }
        host
    }
    val startingAgyHub = RuntimeExecutionAgent.AGY in services && supportsAgyHub(app, runtime)
    val supportsStdio = runtime.supportsStdio
    val startingCodex = supportsStdio && RuntimeExecutionAgent.CODEX in services &&
        RustCodexRuntime.managesLocal(app) && RustCodexRuntime.isAgentEnabled(app)
    val startingOpenCode = supportsStdio && RuntimeExecutionAgent.OPENCODE in services &&
        (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux) &&
        RustOpenCodeRuntime.isAgentEnabled(app)
    val startingDsh = supportsStdio && RuntimeExecutionAgent.DSH in services &&
        (runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux) &&
        DshLocalRuntime.isAgentEnabled(app) &&
        !DshLocalRuntime.usesRemoteEndpoint(app)

    val focusedExec = when (ai.antigem.data.agent.AgentPreferences.lastFocusedAgentSync(app)) {
        ai.antigem.domain.model.AgentKind.AGY -> RuntimeExecutionAgent.AGY
        ai.antigem.domain.model.AgentKind.CODEX -> RuntimeExecutionAgent.CODEX
        ai.antigem.domain.model.AgentKind.OPENCODE -> RuntimeExecutionAgent.OPENCODE
        ai.antigem.domain.model.AgentKind.DSH -> RuntimeExecutionAgent.DSH
        else -> null
    }
    val defaultOrder = buildList {
        if (startingAgyHub) add(RuntimeExecutionAgent.AGY)
        if (startingDsh) add(RuntimeExecutionAgent.DSH)
        if (startingCodex) add(RuntimeExecutionAgent.CODEX)
        if (startingOpenCode) add(RuntimeExecutionAgent.OPENCODE)
    }
    // Start the last focused Agent immediately (0ms) so it gets clean CPU/IO on launch,
    // and stagger remaining enabled daemons by 1.5s each so switching Agents stays warm without reconnects.
    val ordered = if (focusedExec != null && focusedExec in defaultOrder) {
        listOf(focusedExec) + defaultOrder.filterNot { it == focusedExec }
    } else {
        defaultOrder
    }
    ordered.forEachIndexed { index, agent ->
        val delayMs = index * 1_500L
        when (agent) {
            RuntimeExecutionAgent.AGY -> {
                if (delayMs == 0L) {
                    launchAgyHubStart(app, runtime.id, restart, warmupHost, runtime)
                } else {
                    managerScope.launch {
                        delay(delayMs)
                        launchAgyHubStart(app, runtime.id, restart, warmupHost, runtime)
                    }
                }
            }
            RuntimeExecutionAgent.CODEX -> {
                managerScope.launch {
                    try {
                        if (delayMs > 0L) delay(delayMs)
                        RustCodexRuntime.bind(app, restart, runtime.id, warmupHost, runtime)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (missing: RustCodexRuntime.CliNotInstalled) {
                        Log.d(TAG, "Codex is not installed in ${runtime.id}")
                    } catch (failure: Exception) {
                        Log.w(TAG, "Codex startup failed in ${runtime.id}", failure)
                    }
                }
            }
            RuntimeExecutionAgent.OPENCODE -> {
                managerScope.launch {
                    try {
                        if (delayMs > 0L) delay(delayMs)
                        RustOpenCodeRuntime.bind(app, restart, runtime.id, warmupHost, runtime)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "OpenCode startup failed in ${runtime.id}", failure)
                    }
                }
            }
            RuntimeExecutionAgent.DSH -> {
                managerScope.launch {
                    try {
                        if (delayMs > 0L) delay(delayMs)
                        DshLocalRuntime.prewarmIfInstalled(app, restart = restart, hostProvider = warmupHost)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "DSH prewarm failed in ${runtime.id}", failure)
                    }
                }
            }
            else -> Unit
        }
    }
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
    val previousRuntimeId = runCatching { RuntimeEnvironments.current(app).id }.getOrNull()
    apply()
    val runtime = RuntimeEnvironments.current(app)
    if (previousRuntimeId != null && previousRuntimeId != runtime.id) {
        releaseEnvironment(previousRuntimeId)
    }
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
