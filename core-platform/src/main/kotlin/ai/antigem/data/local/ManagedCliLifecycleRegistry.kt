package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Uniform Android-host lifecycle contract for a Rust-supervised local CLI runtime.
 *
 * Keeps [LocalServerRustHost], [LocalServerHostBridge], and [AndroidCliHost] decoupled from
 * per-CLI singleton lists: adding or retiring a CLI updates one descriptor here rather than
 * editing every host lifecycle hook.
 */
internal interface LocalManagedCliHost {
    val key: String
    val agentKind: AgentKind?
    val inventoryRecoveryKey: String? get() = null

    fun initialize(context: Context) {}

    fun onHostAttached(context: Context, session: RustLocalBridge.Session, scope: CoroutineScope) {}

    fun onRuntimeSelected(context: Context, runtimeId: String) {}

    fun projectedRecoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> = emptySet()

    suspend fun retireHostBindings(host: RustLocalBridge.Session?, cleanExit: Boolean) {}

    fun recordCleanHostShutdown(host: RustLocalBridge.Session) {}

    fun restartIfRunning(context: Context, runtimeId: String, scope: CoroutineScope) {}

    fun stopIfDisabledDuringStart(context: Context, scope: CoroutineScope) {}

    suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {}

    suspend fun stopForRuntime(runtimeId: String) {}

    suspend fun stopIfDisabled(context: Context, host: RustLocalBridge.Session, enabled: Set<AgentKind>) {}

    suspend fun prepareForHost(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String,
        ownerGeneration: String,
        conversationId: String?,
        intent: JSONObject,
        stillValid: () -> Boolean,
    ): JSONObject? = null
}

/** Single Android-host registry coordinating all local Rust-hosted CLI lifecycles. */
object ManagedCliLifecycleRegistry {
    private const val TAG = "ManagedCliLifecycle"

    internal val hosts: List<LocalManagedCliHost> = listOf(
        AgyManagedCliHost,
        CodexManagedCliHost,
        OpenCodeManagedCliHost,
        ClaudeManagedCliHost,
        DshManagedCliHost,
        PaseoManagedCliHost,
    )

    private val hostsByKey: Map<String, LocalManagedCliHost> = hosts.associateBy { it.key }

    internal fun initializeAll(context: Context) {
        hosts.forEach { it.initialize(context) }
    }

    internal fun onHostAttached(context: Context, session: RustLocalBridge.Session, scope: CoroutineScope) {
        hosts.forEach { it.onHostAttached(context, session, scope) }
    }

    internal fun onRuntimeSelected(context: Context, runtimeId: String) {
        hosts.forEach { it.onRuntimeSelected(context, runtimeId) }
    }

    internal fun projectedRecoveryTargets(host: RustLocalBridge.Session): LocalServerManager.RetiredLocalServices =
        LocalServerManager.RetiredLocalServices(
            hosts.mapNotNull { cli ->
                cli.inventoryRecoveryKey?.let { key -> key to cli.projectedRecoveryRuntimeIds(host) }
            }.toMap()
        )

    internal fun recoveryTargetsFromInventory(
        inventory: JSONObject?,
        fallback: () -> LocalServerManager.RetiredLocalServices,
    ): LocalServerManager.RetiredLocalServices {
        if (inventory == null) return fallback()
        val projected by lazy(LazyThreadSafetyMode.NONE) { fallback() }
        return LocalServerManager.RetiredLocalServices(
            hosts.mapNotNull { cli ->
                val key = cli.inventoryRecoveryKey ?: return@mapNotNull null
                val ids = NativeServiceInventoryReader.recoveryRuntimeIds(inventory, key)
                    ?: projected.runtimeIdsByProvider[key].orEmpty()
                key to ids
            }.toMap()
        )
    }

    internal suspend fun retireAllHostBindings(host: RustLocalBridge.Session?, cleanExit: Boolean) = coroutineScope {
        hosts.map { cli ->
            async { cli.retireHostBindings(host, cleanExit) }
        }.awaitAll()
        Unit
    }

    internal fun recordCleanHostShutdown(host: RustLocalBridge.Session) {
        hosts.forEach { cli ->
            runCatching { cli.recordCleanHostShutdown(host) }
                .onFailure { Log.w(TAG, "${cli.key} cleanup receipt unavailable", it) }
        }
    }

    internal fun restartRunningInRuntime(context: Context, runtimeId: String, scope: CoroutineScope) {
        hosts.forEach { it.restartIfRunning(context, runtimeId, scope) }
    }

    internal fun stopDisabledDuringStart(context: Context, scope: CoroutineScope) {
        hosts.forEach { it.stopIfDisabledDuringStart(context, scope) }
    }

    internal fun notifyLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity, scope: CoroutineScope) {
        hosts.forEach { cli ->
            scope.launch {
                runCatching { cli.onLeaveLocalRuntime(previousRuntime) }
                    .onFailure { Log.w(TAG, "${cli.key} cleanup for previous runtime failed", it) }
            }
        }
    }

    internal suspend fun releaseEnvironment(runtimeId: String) = supervisorScope {
        hosts.forEach { cli ->
            launch {
                try {
                    cli.stopForRuntime(runtimeId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Environment daemon release failed (${cli.key}, $runtimeId)", failure)
                }
            }
        }
    }

    internal suspend fun stopDisabledForSelection(
        context: Context,
        host: RustLocalBridge.Session,
        enabled: Set<AgentKind>,
    ) {
        for (cli in hosts) {
            cli.stopIfDisabled(context, host, enabled)
        }
    }

    /**
     * Executes Android-side `prepare` for any registered core-platform CLI host.
     * Returns `null` when [provider] is handled outside `core-platform` (for example ACP).
     */
    suspend fun prepare(
        context: Context,
        provider: String,
        runtime: RuntimeEnvironment,
        profile: String,
        ownerGeneration: String,
        conversationId: String?,
        intent: JSONObject,
        stillValid: () -> Boolean,
    ): JSONObject? {
        val cli = hostsByKey[provider] ?: return null
        return cli.prepareForHost(
            context = context,
            runtime = runtime,
            profile = profile,
            ownerGeneration = ownerGeneration,
            conversationId = conversationId,
            intent = intent,
            stillValid = stillValid,
        )
    }

    private object AgyManagedCliHost : LocalManagedCliHost {
        override val key: String = "agy"
        override val agentKind: AgentKind = AgentKind.AGY
        override val inventoryRecoveryKey: String = "agy"

        override fun onHostAttached(context: Context, session: RustLocalBridge.Session, scope: CoroutineScope) {
            if (!LocalServerManager.localAgyEnabled(context)) return
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val app = context.applicationContext
                val runtime = RuntimeEnvironments.current(app)
                if (LocalServerManager.supportsAgyHub(app, runtime)) {
                    val instance = LocalServerManager.hubInstance(runtime.id)
                    instance.operation.withLock {
                        if (instance.binding == null && LocalServerManager.isCurrentRustHost(session)) {
                            runCatching { LocalServerManager.attachRunningAgyHubLocked(app, runtime, session) }
                        }
                    }
                }
            }
        }

        override fun onRuntimeSelected(context: Context, runtimeId: String) {
            LocalServerManager.selectHub(context, runtimeId)
        }

        override fun projectedRecoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> =
            LocalServerManager.hubInstances.values.filter {
                it.pending?.session === host ||
                    (it.binding?.session === host && it.status.phase in setOf(
                        LocalServerManager.AgyHubPreviewPhase.STARTING,
                        LocalServerManager.AgyHubPreviewPhase.READY,
                        LocalServerManager.AgyHubPreviewPhase.UNREACHABLE,
                    ))
            }.mapTo(mutableSetOf()) { it.runtimeId }

        override suspend fun retireHostBindings(host: RustLocalBridge.Session?, cleanExit: Boolean) = coroutineScope {
            LocalServerManager.hubInstances.values.toList().map { instance ->
                async {
                    instance.operation.withLock {
                        val binding = instance.binding
                        if (binding != null && binding.session !== host && binding.session.isAlive) return@withLock
                        val wasBound = instance.port != null || binding != null || instance.pending != null
                        LocalServerManager.clearHubProjection(
                            instance,
                            releasePort = true,
                            phase = if (cleanExit || !wasBound) LocalServerManager.AgyHubPreviewPhase.STOPPED
                            else LocalServerManager.AgyHubPreviewPhase.FAILED,
                            error = if (!cleanExit && wasBound) "Rust Host 退出时未确认清理结果" else null,
                        )
                    }
                }
            }.awaitAll()
            Unit
        }

        override fun restartIfRunning(context: Context, runtimeId: String, scope: CoroutineScope) {
            if (LocalServerManager.currentAgyHubRpcBinding(runtimeId) != null) {
                LocalServerManager.launchAgyHubStart(context, runtimeId, true)
            }
        }

        override fun stopIfDisabledDuringStart(context: Context, scope: CoroutineScope) {
            if (!LocalServerManager.localAgyEnabled(context)) {
                scope.launch {
                    // A disabled Agent must not delay another Agent's startup.
                    LocalServerManager.stopAllAgyHubs { !LocalServerManager.localAgyEnabled(context) }
                }
            }
        }

        override suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {
            if (AuthPreferences.currentRemoteMode) {
                LocalServerManager.stopAllAgyHubs { AuthPreferences.currentRemoteMode }
            }
        }

        override suspend fun stopForRuntime(runtimeId: String) {
            LocalServerManager.stopSelectedAgyHub(runtimeId)
        }

        override suspend fun stopIfDisabled(
            context: Context,
            host: RustLocalBridge.Session,
            enabled: Set<AgentKind>,
        ) {
            if (AgentKind.AGY !in enabled) {
                LocalServerManager.stopAllAgyHubs { !LocalServerManager.localAgyEnabled(context) }
            }
        }

        override suspend fun prepareForHost(
            context: Context,
            runtime: RuntimeEnvironment,
            profile: String,
            ownerGeneration: String,
            conversationId: String?,
            intent: JSONObject,
            stillValid: () -> Boolean,
        ): JSONObject {
            check(LocalServerManager.prepareAgyChat(context, runtime.id) == runtime.id)
            val bound = checkNotNull(LocalServerManager.currentAgyHubRpcBinding(runtime.id))
            check(bound.hostGeneration == ownerGeneration && bound.runtimeId == runtime.id)
            return JSONObject().put("generation", bound.generation)
        }
    }

    private object CodexManagedCliHost : LocalManagedCliHost {
        override val key: String = "codex"
        override val agentKind: AgentKind = AgentKind.CODEX
        override val inventoryRecoveryKey: String = "codex"

        override fun projectedRecoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> =
            RustCodexRuntime.recoveryRuntimeIds(host)

        override suspend fun retireHostBindings(host: RustLocalBridge.Session?, cleanExit: Boolean) {
            RustCodexRuntime.retireHostBindings(host)
        }

        override fun restartIfRunning(context: Context, runtimeId: String, scope: CoroutineScope) {
            if (RustCodexRuntime.existingBinding(context, runtimeId) != null) {
                scope.launch { runCatching { RustCodexRuntime.bind(context, true, runtimeId) } }
            }
        }

        override suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {
            RustCodexRuntime.onRuntimeChanged(previousRuntime)
        }

        override suspend fun stopForRuntime(runtimeId: String) {
            RustCodexRuntime.stopForRuntime(runtimeId)
        }

        override suspend fun stopIfDisabled(
            context: Context,
            host: RustLocalBridge.Session,
            enabled: Set<AgentKind>,
        ) {
            RustCodexRuntime.stopIfDisabled(context)
        }

        override suspend fun prepareForHost(
            context: Context,
            runtime: RuntimeEnvironment,
            profile: String,
            ownerGeneration: String,
            conversationId: String?,
            intent: JSONObject,
            stillValid: () -> Boolean,
        ): JSONObject {
            val bound = checkNotNull(RustCodexRuntime.bindForRuntime(context, runtime.id))
            check(bound.profile == profile && bound.runtime.id == runtime.id && bound.session.generation == ownerGeneration)
            return JSONObject().put("generation", bound.generation)
        }
    }

    private object OpenCodeManagedCliHost : LocalManagedCliHost {
        override val key: String = "opencode"
        override val agentKind: AgentKind = AgentKind.OPENCODE
        override val inventoryRecoveryKey: String = "opencode"

        override fun projectedRecoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> =
            RustOpenCodeRuntime.recoveryRuntimeIds(host)

        override suspend fun retireHostBindings(host: RustLocalBridge.Session?, cleanExit: Boolean) {
            RustOpenCodeRuntime.retireHostBindings(host)
        }

        override fun restartIfRunning(context: Context, runtimeId: String, scope: CoroutineScope) {
            if (RustOpenCodeRuntime.activeConnections(context).any { it.runtimeId == runtimeId }) {
                scope.launch { runCatching { RustOpenCodeRuntime.bind(context, true, runtimeId) } }
            }
        }

        override suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {
            RustOpenCodeRuntime.onRuntimeChanged(previousRuntime)
        }

        override suspend fun stopForRuntime(runtimeId: String) {
            RustOpenCodeRuntime.stopForRuntime(runtimeId)
        }

        override suspend fun stopIfDisabled(
            context: Context,
            host: RustLocalBridge.Session,
            enabled: Set<AgentKind>,
        ) {
            RustOpenCodeRuntime.stopIfDisabled(context)
        }

        override suspend fun prepareForHost(
            context: Context,
            runtime: RuntimeEnvironment,
            profile: String,
            ownerGeneration: String,
            conversationId: String?,
            intent: JSONObject,
            stillValid: () -> Boolean,
        ): JSONObject {
            val bound = RustOpenCodeRuntime.bindForRuntime(context, runtime.id)
            check(bound.host.generation == ownerGeneration && bound.runtimeId == runtime.id)
            return JSONObject().put("generation", bound.generation)
        }
    }

    private object ClaudeManagedCliHost : LocalManagedCliHost {
        override val key: String = "claude"
        override val agentKind: AgentKind = AgentKind.CLAUDE

        override fun initialize(context: Context) {
            RustClaudeRuntime.initialize(context)
        }

        override fun recordCleanHostShutdown(host: RustLocalBridge.Session) {
            RustClaudeRuntime.recordHostRetirement(host)
        }

        override suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {
            RustClaudeRuntime.onRuntimeChanged(previousRuntime)
        }

        override suspend fun stopForRuntime(runtimeId: String) {
            RustClaudeRuntime.stopForRuntime(runtimeId)
        }

        override suspend fun stopIfDisabled(
            context: Context,
            host: RustLocalBridge.Session,
            enabled: Set<AgentKind>,
        ) {
            if (AgentKind.CLAUDE !in enabled) {
                RustClaudeRuntime.stopForRuntime(null) {
                    AgentKind.CLAUDE !in AgentPreferences.enabledSync(context)
                }
            }
        }

        override suspend fun prepareForHost(
            context: Context,
            runtime: RuntimeEnvironment,
            profile: String,
            ownerGeneration: String,
            conversationId: String?,
            intent: JSONObject,
            stillValid: () -> Boolean,
        ): JSONObject {
            val sessionId = checkNotNull(conversationId)
            RustClaudeRuntime.prepareSend(
                sessionId,
                intent.optJSONObject("options") ?: intent,
                intent.optBoolean("existing", false),
                expectedProfile = profile,
                expectedRuntimeId = runtime.id,
            )
            val bound = checkNotNull(RustClaudeRuntime.chatBinding(sessionId))
            check(bound.isCurrent())
            return JSONObject().put("generation", bound.generation)
        }
    }

    private object DshManagedCliHost : LocalManagedCliHost {
        override val key: String = "dsh"
        override val agentKind: AgentKind = AgentKind.DSH
        override val inventoryRecoveryKey: String = "dsh"

        override fun projectedRecoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> =
            DshLocalRuntime.recoveryRuntimeIds(host)

        override suspend fun retireHostBindings(host: RustLocalBridge.Session?, cleanExit: Boolean) {
            DshLocalRuntime.retireHostBindings(host)
        }

        override fun restartIfRunning(context: Context, runtimeId: String, scope: CoroutineScope) {
            if (DshLocalRuntime.selectedSession(context) != null && !DshLocalRuntime.wasExplicitlyStopped()) {
                scope.launch { runCatching { DshLocalRuntime.prewarmIfInstalled(context, restart = true) } }
            }
        }

        override suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {
            if (AuthPreferences.currentRemoteMode) {
                DshLocalRuntime.stop(previousRuntime.id, stillRequested = { AuthPreferences.currentRemoteMode })
            }
        }

        override suspend fun stopForRuntime(runtimeId: String) {
            DshLocalRuntime.stop(runtimeId)
        }

        override suspend fun stopIfDisabled(
            context: Context,
            host: RustLocalBridge.Session,
            enabled: Set<AgentKind>,
        ) {
            if (AgentKind.DSH in enabled) return
            fun current() = LocalServerManager.activeRustHost() === host &&
                AgentKind.DSH !in AgentPreferences.enabledSync(context)
            check(current()) { "DSH provider selection owner changed" }
            val targets = NativeServiceInventoryReader.dshStopTargets(host.serviceInventory())
            check(current()) { "DSH provider selection owner changed" }
            for ((runtimeId, executionId) in targets) {
                DshLocalRuntime.stop(
                    runtimeId,
                    expectedHost = host,
                    nativeExecutionId = executionId,
                    stillRequested = ::current,
                )
            }
            check(current()) { "DSH provider selection owner changed" }
        }

        override suspend fun prepareForHost(
            context: Context,
            runtime: RuntimeEnvironment,
            profile: String,
            ownerGeneration: String,
            conversationId: String?,
            intent: JSONObject,
            stillValid: () -> Boolean,
        ): JSONObject {
            val bound = DshLocalRuntime.ensureStarted(
                context,
                autoInstallIfMissing = false,
                userInitiated = true,
                runtimeId = runtime.id,
                stillRequested = stillValid,
            )
            check(bound.runtimeId == runtime.id && bound.profile == profile)
            return JSONObject().put("generation", bound.generation)
        }
    }

    private object PaseoManagedCliHost : LocalManagedCliHost {
        override val key: String = "paseo"
        override val agentKind: AgentKind? = null

        override suspend fun onLeaveLocalRuntime(previousRuntime: RuntimeEnvironmentIdentity) {
            if (AuthPreferences.currentRemoteMode) {
                RustPaseoRuntime.stopForRuntime(previousRuntime.id)
            }
        }

        override suspend fun stopForRuntime(runtimeId: String) {
            RustPaseoRuntime.stopForRuntime(runtimeId)
        }

        override suspend fun prepareForHost(
            context: Context,
            runtime: RuntimeEnvironment,
            profile: String,
            ownerGeneration: String,
            conversationId: String?,
            intent: JSONObject,
            stillValid: () -> Boolean,
        ): JSONObject {
            RustPaseoRuntime.ensureStarted(context, runtime)
            return JSONObject()
        }
    }
}
