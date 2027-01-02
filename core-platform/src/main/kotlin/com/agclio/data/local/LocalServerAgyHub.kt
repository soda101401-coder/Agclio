package com.agclio.data.local

import com.agclio.data.local.LocalServerManager.AgyHubPreviewPhase
import com.agclio.data.local.LocalServerManager.AgyHubPreviewStatus
import com.agclio.data.local.LocalServerManager.AgyHubRpcBinding
import com.agclio.data.local.LocalServerManager.AgyHubStartupMetrics
import com.agclio.data.local.LocalServerManager.HubInstance
import com.agclio.data.local.LocalServerManager.PendingHubBind
import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun LocalServerManager.publishAgyHubPreview(
    phase: AgyHubPreviewPhase,
    binding: RustAgyHubRuntime.Binding? = null,
    rpc: AgyHubRpcBinding? = null,
    error: String? = null,
    instance: HubInstance = foregroundHub,
    observation: JSONObject? = null,
) {
    val previous = instance.status
    val previousRpc = instance.rpc
    val effectiveRpc = if (rpc != null && rpc.loggedIn == null &&
        previousRpc != null && previousRpc.loggedIn != null &&
        previousRpc.hostGeneration == rpc.hostGeneration &&
        previousRpc.generation == rpc.generation &&
        previousRpc.csrf == rpc.csrf) {
        AgyHubRpcBinding(
            hostGeneration = rpc.hostGeneration,
            generation = rpc.generation,
            port = rpc.port,
            framedHeader = rpc.framedHeader,
            csrf = rpc.csrf,
            loggedIn = previousRpc.loggedIn,
            accountIdentity = rpc.accountIdentity ?: previousRpc.accountIdentity,
            runtimeId = rpc.runtimeId,
            grantedScopes = rpc.grantedScopes.ifEmpty { previousRpc.grantedScopes },
        )
    } else rpc
    instance.rpc = effectiveRpc
    // Unknown auth (loggedIn == null) is not evidence of an account switch.
    val identity = when (effectiveRpc?.loggedIn) {
        true -> effectiveRpc.accountIdentity
        false -> "signed-out"
        null -> null
    }
    val accountChanged = identity != null && instance.observedAccount != identity
    if (accountChanged) instance.observedAccount = identity
    if (instance.port == null) instance.observedAccount = null
    val preservedError = when (phase) {
        AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STOPPED -> null
        AgyHubPreviewPhase.STARTING -> error?.takeIf { it.isNotBlank() }
        else -> error?.takeIf { it.isNotBlank() } ?: previous.error
    }
    val activeBinding = binding ?: instance.binding
    val plan = activeBinding?.plan
    val retainTiming = (activeBinding != null && previous.generation == activeBinding.generation) || phase == AgyHubPreviewPhase.STOPPED
    val status = AgyHubPreviewStatus(
        phase = phase,
        generation = activeBinding?.generation,
        loggedIn = effectiveRpc?.loggedIn,
        selected = instance.port != null || instance.pending != null || phase == AgyHubPreviewPhase.STARTING,
        port = instance.port,
        hostGeneration = activeBinding?.session?.generation,
        accountRevision = previous.accountRevision + if (accountChanged) 1L else 0L,
        componentVersion = plan?.componentVersion,
        lsVersion = activeBinding?.lsVersion.takeIf { effectiveRpc != null },
        error = preservedError,
        runtimeId = instance.runtimeId,
        runtimeLabel = plan?.runtimeLabel,
        executor = plan?.executor?.takeIf { it.isNotBlank() },
        cliPath = plan?.cliPath?.takeIf { it.isNotBlank() },
        startupMetrics = instance.startupMetrics,
        startedAtMs = observation?.optLong("startedAtMs")?.takeIf { it > 0 }
            ?: previous.startedAtMs.takeIf { retainTiming },
        exitedAtMs = observation?.optLong("exitedAtMs")?.takeIf { it > 0 }
            ?: previous.exitedAtMs.takeIf { retainTiming },
        exitCode = observation?.takeUnless { it.isNull("exitCode") }?.optInt("exitCode")
            ?: previous.exitCode.takeIf { retainTiming },
    )
    synchronized(hubProjectionLock) {
        if (_agyHubStatuses.value[instance.runtimeId] != status)
            _agyHubStatuses.value = _agyHubStatuses.value + (instance.runtimeId to status)
        if (foregroundHub === instance) _agyHubPreviewStatus.value = status
    }
}

internal fun LocalServerManager.ensureAgyHubStartedImpl(
    context: Context,
    runtimeId: String,
    restart: Boolean,
): Job? = launchAgyHubStart(context, runtimeId, restart)

internal fun LocalServerManager.launchAgyHubStart(
    context: Context,
    runtimeId: String,
    restart: Boolean,
    warmupHost: (suspend () -> RustLocalBridge.Session)? = null,
    preparedRuntime: RuntimeEnvironment? = null,
): Job? {
    if (!localAgyEnabled(context) || !rustHostAvailable(context)) return null
    val app = context.applicationContext
    return managerScope.launch {
        try {
            val instance = hubInstance(runtimeId)
            instance.operation.withLock {
                if (activeRustHost() != null) warmupHost?.invoke()
                if (!localAgyEnabled(app) ||
                    LocalAgentLifecycleSignal.isStopped(app, com.agclio.domain.model.AgentKind.AGY, runtimeId)) return@withLock
                val runtime = preparedRuntime ?: RuntimeEnvironments.byId(app, runtimeId) ?: return@withLock
                selectHub(app, runtimeId)
                val freshCliView = preparedRuntime == null && !restart &&
                    instance.binding == null && instance.pending == null &&
                    instance.status.phase == AgyHubPreviewPhase.STOPPED && instance.status.generation == null
                if (!restart && recoverPendingHub(instance)) {
                    warmupHost?.invoke()
                    return@withLock
                }
                val current = instance.binding
                if (!restart && current?.session?.isAlive == true) {
                    if (instance.observer?.isActive == true && instance.status.phase in setOf(
                            AgyHubPreviewPhase.READY, AgyHubPreviewPhase.STARTING
                        )) {
                        warmupHost?.invoke()
                        return@withLock
                    }
                    // UNREACHABLE with no live RPC binding must recover instead of silently deadlocking.
                    if (instance.status.phase == AgyHubPreviewPhase.UNREACHABLE && instance.rpc == null) {
                        if (supportsAgyHub(app, runtime)) {
                            restartStandaloneHubLocked(app, runtime, restart = true, warmupHost = warmupHost)
                        }
                        return@withLock
                    }
                    // An ended observer does not imply that the CLI exited.
                    // Reattach only to the original generation; an explicit
                    // restart is still required if its state cannot be read.
                    val native = current.status()
                    if (native.optString("phase") == "starting") {
                        warmupHost?.invoke()
                        publishAgyHubPreview(AgyHubPreviewPhase.STARTING, current, instance = instance,
                            observation = native)
                        observeAgyHubPreview(current)
                        return@withLock
                    }
                }
                if (!restart) {
                    val liveHost = activeRustHost() ?: warmupHost?.invoke()
                    if (liveHost != null && attachRunningAgyHubLocked(app, runtime, liveHost)) {
                        return@withLock
                    }
                }
                if (supportsAgyHub(app, runtime)) {
                    restartStandaloneHubLocked(app, runtime, restart, warmupHost, freshCliView)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "[ServerManager] On-demand AGY Hub startup failed", failure)
        }
    }
}

internal fun LocalServerManager.attachRunningAgyHubLocked(
    context: Context,
    runtime: RuntimeEnvironment,
    host: RustLocalBridge.Session,
): Boolean {
    val app = context.applicationContext
    val instance = hubInstance(runtime.id)
    val attached = RustAgyHubRuntime.attach(app, runtime, host) ?: return false
    agyHubContext = app
    selectHub(app, runtime.id)
    instance.pending = null
    instance.binding = attached
    instance.port = attached.port
    val rpc = runCatching { attached.verifyRpc(includeAccountIdentity = true) }.getOrNull()
    if (rpc != null) {
        publishAgyHubPreview(AgyHubPreviewPhase.READY, attached, rpc, instance = instance)
    } else {
        publishAgyHubPreview(AgyHubPreviewPhase.STARTING, attached, instance = instance)
    }
    observeAgyHubPreview(attached)
    Log.d(TAG, "[AgyHub] Attached to live Rust Hub runtime=${runtime.id} gen=${attached.generation} port=${attached.port} rpcReady=${rpc != null}")
    return true
}

internal fun LocalServerManager.supportsAgyHub(context: Context, runtime: RuntimeEnvironment): Boolean =
    localAgyEnabled(context) && rustHostAvailable(context) && runtime.isInstalled &&
        (runtime is RuntimeEnvironment.Termux ||
            runtime is RuntimeEnvironment.IndependentLinux && runtime.supportsStdio && runtime.distro.libc == RuntimeLibc.GLIBC)

internal suspend fun LocalServerManager.stopSelectedAgyHubImpl(runtimeId: String? = null) = withContext(Dispatchers.IO) {
    val instance = if (runtimeId == null) foregroundHub else hubInstance(runtimeId)
    instance.operation.withLock { stopLocalAgyHubLocked(instance) }
}

/** Reattach a lost bind response without submitting a new execution. */
private fun LocalServerManager.recoverPendingHub(instance: HubInstance): Boolean {
    val pending = instance.pending ?: return false
    if (pending.session.isAlive) {
        val status = pending.session.agyHubBinding(pending.plan)
        if (status.optBoolean("bound")) {
            val native = pending.session.agyHubBindResult(status)
            val binding = RustAgyHubRuntime.Binding(pending.session, native.generation, pending.plan, native)
            instance.binding?.plan?.takeIf { it !== binding.plan }?.let { previous ->
                runCatching { previous.finishFromRecord() }
                    .onFailure { Log.w(TAG, "Previous Hub receipt unavailable", it) }
            }
            instance.pending = null
            instance.binding = binding
            instance.port = binding.port
            publishAgyHubPreview(AgyHubPreviewPhase.STARTING, binding, instance = instance)
            observeAgyHubPreview(binding)
            return true
        }
        // A failed restart may have left the previous generation intact.
        // Let the ordinary binding path reuse it instead of blocking on
        // an unused pending execution record.
        val previous = instance.binding
        check(status.optString("phase") != "starting" ||
            (previous?.session === pending.session && previous.generation == status.optLong("generation"))) {
            "AGY Hub 已有其他运行实例，请显式重启"
        }
    } else if (!pending.session.processExited) {
        error("AGY Hub 所属 Rust Host 正在退出")
    }
    runCatching { pending.plan.finishFromRecord() }
        .onFailure { Log.w(TAG, "Pending Hub receipt unavailable", it) }
    instance.pending = null
    return false
}

private suspend fun LocalServerManager.restartStandaloneHubLocked(
    context: Context,
    runtime: RuntimeEnvironment,
    restart: Boolean = true,
    warmupHost: (suspend () -> RustLocalBridge.Session)? = null,
    freshCliView: Boolean = false,
) {
    val instance = hubInstance(runtime.id)
    selectHub(context, runtime.id)
    try {
        withContext(NonCancellable) {
            check(localAgyEnabled(context)) { "Local AGY is not enabled" }
            val previousPlans = listOfNotNull(instance.binding?.plan, instance.pending?.plan).distinct()
            val uri = java.net.URI(AuthPreferences.currentHubUrl)
            check(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") && uri.port in 1..65535)
            val launchStart = android.os.SystemClock.elapsedRealtime()
            agyHubContext = context.applicationContext
            fun projectStarting() {
                instance.launchElapsedMs = launchStart
                instance.boundElapsedMs = 0L
                instance.startupMetrics = null
                publishAgyHubPreview(AgyHubPreviewPhase.STARTING, instance = instance)
            }
            if (warmupHost == null) projectStarting()
            // Public host startup is independent of resolving the target
            // CLI and preparing its environment (including the DNS service).
            // Overlap the two cold paths without admitting a CLI before both finish.
            val pendingHost = if (warmupHost != null) null else async(Dispatchers.IO) {
                runCatching { ensureRustHost(context) }
            }
            val cliName = RustAgyHubRuntime.cliName(context, runtime)
            val plan = RustAgyHubRuntime.plan(context, runtime, cliName, uri.port, freshCliView)
            val hostWaitStart = android.os.SystemClock.elapsedRealtime()
            val prepareMs = hostWaitStart - launchStart
            val host = try {
                warmupHost?.invoke() ?: checkNotNull(pendingHost).await().getOrThrow()
            } catch (failure: Throwable) {
                plan.abandon()
                throw failure
            }
            if (!restart && attachRunningAgyHubLocked(context, runtime, host)) {
                plan.abandon()
                return@withContext
            }
            val bindStart = android.os.SystemClock.elapsedRealtime()
            val hostWaitMs = bindStart - hostWaitStart
            RustAgyHubRuntime.bind(host, plan, restart = restart) {
                if (warmupHost != null) projectStarting()
                instance.pending = PendingHubBind(host, plan)
            }.also { binding ->
                // Native admission already reaped the replaced process. The old
                // receipt can be consumed independently of the new RPC connection.
                instance.boundElapsedMs = android.os.SystemClock.elapsedRealtime()
                instance.pending = null
                instance.port = binding.port
                val bindTotalMs = instance.boundElapsedMs - bindStart
                instance.startupMetrics = AgyHubStartupMetrics(
                    cliResolveMs = prepareMs,
                    imagePrepareMs = binding.bindMetrics.imagePrepareMs,
                    imageCacheHit = binding.bindMetrics.imageCacheHit,
                    coreHandshakeMs = binding.bindMetrics.coreHandshakeMs,
                    bindTotalMs = bindTotalMs,
                    hostWaitMs = hostWaitMs,
                )
                instance.binding = binding
                Log.d(
                    TAG,
                    "[AgyHubTiming] bound runtime=${plan.runtimeLabel} exec=${plan.executor} " +
                        "cli=${plan.cliPath} cliResolveMs=$prepareMs " +
                        "imagePrepMs=${binding.bindMetrics.imagePrepareMs}(cache=${binding.bindMetrics.imageCacheHit}) " +
                        "hostWaitMs=$hostWaitMs handshakeMs=${binding.bindMetrics.coreHandshakeMs} bindMs=$bindTotalMs"
                )
                observeAgyHubPreview(binding)
                managerScope.launch(Dispatchers.IO) {
                    runCatching { pruneIdleAgyHubImages(context, runtime.id) }
                }
                if (previousPlans.isNotEmpty()) managerScope.launch {
                    previousPlans.forEach { old ->
                        runCatching { old.finishFromRecord() }
                            .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                    }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // A lost bind response can leave a Rust-owned instance. Keep the
        // projection until its owner reports the result.
        Log.w(TAG, "Rust Hub startup failed", failure)
        publishAgyHubPreview(AgyHubPreviewPhase.FAILED, error = failure.message ?: failure.javaClass.simpleName, instance = instance)
        throw failure
    }
}

/** Subscribe to the Rust-owned AGY Hub watch WebSocket stream; explicit restart handles failures. */
internal fun LocalServerManager.observeAgyHubPreview(initial: RustAgyHubRuntime.Binding) {
    val instance = checkNotNull(hubInstances[initial.plan.runtime.id])
    instance.observer?.cancel()
    instance.observer = managerScope.launch {
        while (isActive && instance.binding === initial) {
            var closeReason: String? = null
            val terminated = try {
                initial.observations().firstOrNull { status ->
                    if (!isActive || instance.binding !== initial) return@firstOrNull true
                    val probeFailure = status.optString("probeError").takeIf { !status.isNull("probeError") && it.isNotBlank() }
                        ?: status.optString("error").takeIf { !status.isNull("error") && it.isNotBlank() }
                    val terminal = when (status.optString("phase")) {
                        "failed" -> AgyHubPreviewPhase.FAILED
                        "stopped", "exited" -> AgyHubPreviewPhase.EXITED
                        else -> null
                    }
                    var rpcFailure: String? = null
                    val rpc = if (terminal == null) try {
                        initial.verifyRpc(observation = status)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        rpcFailure = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                        null
                    } else null
                    val cliFailure = if (terminal != null) when (status.optString("diagnostic")) {
                        "Loader" -> "动态加载器或共享库不可用"
                        "ExecutableFormat" -> "可执行文件格式或 ABI 不兼容"
                        "PermissionDenied" -> "文件或进程访问被拒绝"
                        "PortOccupied" -> "监听端口已被占用"
                        "Dns" -> "DNS 域名解析失败"
                        "Tls" -> "TLS 证书验证失败"
                        "NetworkUnreachable" -> "网络不可达"
                        "MissingFile" -> "运行所需文件不存在"
                        "StorageFull" -> "存储空间不足"
                        "ReadOnly" -> "文件系统只读"
                        "Panic", "Fatal", "Signal" -> "CLI 发生致命错误"
                        else -> null
                    } else null
                    val observedError = (cliFailure ?: rpcFailure ?: probeFailure)?.let { reason ->
                        if (terminal == null) reason else {
                            val recent = status.optJSONArray("recentDiagnostics")
                            val codes = if (recent == null) emptyList() else
                                (0 until recent.length()).map { recent.optString(it) }.filter { it.isNotBlank() }
                            if (codes.isEmpty()) reason else
                                "$reason · CLI 诊断：${codes.joinToString(" → ")}（输出 ${status.optLong("outputLines")} 行）"
                        }
                    }
                    instance.operation.withLock {
                        if (instance.binding !== initial) return@firstOrNull true
                        if (terminal != null) {
                            // The UI must receive the native exit even when
                            // reading its durable cleanup receipt fails.
                            runCatching { initial.plan.finishFromRecord() }
                                .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                            publishAgyHubPreview(terminal, initial, error = observedError, instance = instance, observation = status)
                        } else if (rpc != null) {
                            if (instance.startupMetrics?.totalMs == null) {
                                val now = android.os.SystemClock.elapsedRealtime()
                                val totalMs = (now - instance.launchElapsedMs).coerceAtLeast(0L)
                                instance.startupMetrics = instance.startupMetrics?.let { m ->
                                    m.copy(readyMs = (now - instance.boundElapsedMs).coerceAtLeast(0L), totalMs = totalMs)
                                }?.also { m ->
                                    Log.d(TAG, "[AgyHubTiming] ready runtime=${initial.plan.runtimeLabel} totalMs=${m.totalMs} readyMs=${m.readyMs}")
                                }
                            }
                            publishAgyHubPreview(AgyHubPreviewPhase.READY, initial, rpc, instance = instance, observation = status)
                        } else if (status.optString("healthPhase") != "recovering" || instance.rpc == null) {
                            // The native owner determines startup and RPC recovery phases.
                            val phase = if (status.optString("healthPhase") == "starting")
                                AgyHubPreviewPhase.STARTING else AgyHubPreviewPhase.UNREACHABLE
                            publishAgyHubPreview(phase, initial, error = observedError, instance = instance, observation = status)
                        }
                    }
                    terminal != null
                } != null
            } catch (failure: java.io.IOException) {
                closeReason = failure.message
                false
            }
            if (terminated) break
            instance.operation.withLock {
                if (instance.binding !== initial) return@launch
                if (!initial.session.isAlive) {
                    // During explicit shutdown the supervisor may still be
                    // publishing its receipt. Host retirement consumes it.
                    if (initial.session.processExited) {
                        runCatching { initial.plan.finishFromRecord() }
                            .onFailure { Log.w(TAG, "Hub execution receipt unavailable", it) }
                    }
                    publishAgyHubPreview(AgyHubPreviewPhase.FAILED, initial,
                        error = closeReason, instance = instance)
                    return@launch
                }
                // Losing the observer is not proof of CLI exit. Keep the last
                // native binding for active tasks while reconnecting the watch.
                val phase = if (instance.status.phase == AgyHubPreviewPhase.STARTING)
                    AgyHubPreviewPhase.STARTING else AgyHubPreviewPhase.UNREACHABLE
                publishAgyHubPreview(phase, initial, instance.rpc,
                    error = closeReason ?: "AGY 状态连接已断开，正在重新连接", instance = instance)
            }
            delay(1_000L)
        }
    }
}

private fun LocalServerManager.pruneIdleAgyHubImages(context: Context, keepRuntimeId: String) {
    fun cleanDirIfIdle(imageDir: java.io.File, ownerDir: java.io.File) {
        if (!imageDir.isDirectory || java.nio.file.Files.isSymbolicLink(imageDir.toPath())) return
        if (java.io.File(imageDir, "hub-active.marker").exists() ||
            java.io.File(ownerDir, "hub-active.marker").exists()
        ) return
        listOf("agy-hub", "agy-hub.meta").forEach { name ->
            val file = java.io.File(imageDir, name)
            if (file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
                runCatching { file.delete() }
            }
        }
    }
    val filesBase = context.filesDir.canonicalFile
    for (distro in LinuxTerminalRuntime.entries) {
        val otherId = "app:linux:${distro.container}"
        if (otherId == keepRuntimeId || hubInstances[otherId]?.binding != null) continue
        if (!LinuxEnvironmentManager.installed(context, distro)) continue
        val root = LinuxEnvironmentManager.rootfs(context, distro).canonicalFile
        cleanDirIfIdle(
            java.io.File(root, "root/.agclio/agy-hub-preview"),
            java.io.File(filesBase, "agy-hub-preview-${distro.container}"),
        )
    }
    if (keepRuntimeId != "app:termux" && hubInstances["app:termux"]?.binding == null) {
        val termuxDir = java.io.File(filesBase, "agy-hub-preview")
        cleanDirIfIdle(termuxDir, termuxDir)
    }
}

/** Requires the previous generation to have completed Runtime cleanup.
 * Rust compares the source digest during image preparation when recovering
 * the same binary. */
internal fun LocalServerManager.recoverAgyHubPreviewLocked(
    context: Context,
    previous: RustAgyHubRuntime.Binding,
    unchangedBinary: Boolean,
    instance: HubInstance = foregroundHub,
): RustAgyHubRuntime.Binding {
    check(instance.port == previous.port &&
        previous.selectionMatches(context) && isCurrentRustHost(previous.session))
    val runtime = previous.plan.environment
    val plan = RustAgyHubRuntime.plan(context, runtime,
        RustAgyHubRuntime.cliName(context, runtime), previous.port)
    val expectedDigest = if (unchangedBinary) previous.bindMetrics.sourceSha256 else ""
    return RustAgyHubRuntime.bind(previous.session, plan, expectedDigest) {
        instance.pending = PendingHubBind(previous.session, plan)
    }.also {
        instance.pending = null
        instance.binding = it
        instance.port = it.port
        publishAgyHubPreview(AgyHubPreviewPhase.STARTING, it, instance = instance)
    }
}

internal suspend fun LocalServerManager.stopAgyHubPreviewLocked(instance: HubInstance = foregroundHub, releasePort: Boolean = false) {
    val binding = instance.binding
    val pending = instance.pending
    val host = pending?.session ?: binding?.session ?: rustHost
    val finalObservation = when {
        pending == null && binding != null && binding.session.isAlive -> binding.stop()
        host?.isAlive == true -> host.stopAgyHub(instance.runtimeId)
        else -> {
            // Retire the projection of a dead host, not a live CLI.
            // Runtime Core retains responsibility for its execution lease.
            check(host?.processExited != false) {
                "AGY Hub 所属 Rust Host 尚未退出"
            }
            null
        }
    }
    clearHubProjection(instance, releasePort = releasePort, observation = finalObservation)
}

internal fun LocalServerManager.clearHubProjection(
    instance: HubInstance,
    releasePort: Boolean,
    phase: AgyHubPreviewPhase = AgyHubPreviewPhase.STOPPED,
    error: String? = null,
    observation: JSONObject? = null,
) {
    instance.observer?.cancel()
    instance.observer = null
    listOfNotNull(instance.binding?.plan, instance.pending?.plan).distinct().forEach { plan ->
        runCatching { plan.finishFromRecord() }
            .onFailure { failure -> Log.w(TAG, "Hub execution receipt unavailable", failure) }
    }
    instance.pending = null
    instance.binding = null
    if (releasePort) instance.port = null
    publishAgyHubPreview(phase, instance = instance, error = error, observation = observation)
}

private suspend fun LocalServerManager.stopLocalAgyHubLocked(instance: HubInstance = foregroundHub) {
    try {
        stopAgyHubPreviewLocked(instance, releasePort = true)
    } catch (failure: Exception) {
        publishAgyHubPreview(
            AgyHubPreviewPhase.FAILED,
            instance.binding,
            error = failure.message ?: failure.javaClass.simpleName, instance = instance
        )
        throw failure
    }
}

internal suspend fun LocalServerManager.stopAllAgyHubs(shouldStop: () -> Boolean = { true }) = coroutineScope {
    if (!shouldStop()) return@coroutineScope
    // Drain admitted Android launch work, then stop the entire native owner
    // set, including a Hub for which Android never received a binding.
    val previous = hubInstances.values.toList().map { instance ->
        async {
            instance.operation.withLock {
                instance to Triple(instance.binding, instance.pending, instance.port)
            }
        }
    }.awaitAll()
    if (!shouldStop()) return@coroutineScope
    val host = rustHost
    if (host?.isAlive == true) {
        host.call("/api/local/agy/hub/stop-all", JSONObject(), timeoutSeconds = 90)
    } else {
        check(host?.processExited != false) { "AGY Hub 所属 Rust Host 尚未退出" }
    }
    previous.map { (instance, projection) ->
        async {
            instance.operation.withLock {
                if (Triple(instance.binding, instance.pending, instance.port) == projection) {
                    clearHubProjection(instance, releasePort = true)
                }
            }
        }
    }.awaitAll()
    Unit
}
