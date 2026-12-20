package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.preferences.AppRuntimeStrategyPreferences as Prefs
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.AppRuntimeStrategy
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

/** One cancellable startup wave, admitted by the same foreground/model selection as the chat.
 * No session creation or login here. The normal demand path always retains provider ownership. */
object LocalAgentStartup {
    private const val STAGGER_MS = 350L
    private const val TAG = "LocalAgentStartup"
    private val completedInitialWarmups = Collections.synchronizedSet(HashSet<String>())

    suspend fun warm(
        context: Context,
        focus: LocalAgentLifecycleSignal.Focus,
        native: Set<AgentKind>,
        mode: AppRuntimeStrategy,
        window: LocalAgentLifecycleSignal.Window,
        revision: Long,
        executorRevision: Long,
        onWarmDsh: (suspend () -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val host = LocalServerManager.activeRustHost() ?: return@withContext
        val runtime = RuntimeEnvironments.current(app)
        if (focus.remote || !window.foreground || AuthPreferences.isRemoteEndpoint() || !runtime.isInstalled ||
            runtime.id != focus.runtimeId || !AgentPreferences.hasChosenSync(app)) return@withContext
        val eligible = native.filter { agent ->
            when (agent) {
                AgentKind.AGY -> LocalServerManager.supportsAgyHub(app, runtime)
                AgentKind.CODEX -> runtime.supportsStdio && RustCodexRuntime.managesLocal(app) &&
                    (focus.agent == agent || !RustCodexRuntime.sharedTuiRequested(app))
                AgentKind.OPENCODE -> runtime.supportsStdio && RustOpenCodeRuntime.managesLocal(app)
                AgentKind.DSH -> onWarmDsh != null &&
                    DshLocalRuntime.isAgentEnabled(app) &&
                    !DshLocalRuntime.usesRemoteEndpoint(app) &&
                    DshLocalRuntime.mayConnectOnDemand(app)
                AgentKind.CLAUDE -> false // on-demand stdio, not a daemon
            }
        }
        fun key(agent: AgentKind) = LocalAgentLifecycleSignal.key(focus.profile, runtime.id, agent)
        val keys = eligible.associateBy(::key)
        val stopped = Prefs.explicitlyStopped(app).mapNotNull(keys::get).toSet()
        val recent = Prefs.recent(app).mapNotNull(keys::get)
        val warmupKey = "${focus.profile}|${runtime.id}|$executorRevision"
        val isInitialWarmup = warmupKey !in completedInitialWarmups
        // An active local ACP/Paseo owner has no native enum; it still admits safe spares.
        val wave = mode.admission(
            current = focus.agent?.name ?: "session",
            eligible = eligible.map { it.name },
            recent = recent.map { it.name },
            stopped = stopped.mapTo(mutableSetOf()) { it.name },
            allowExtras = !window.pressure,
            initialWarmup = isInitialWarmup,
        )
        fun hasLiveBinding(agent: AgentKind): Boolean = when (agent) {
            AgentKind.AGY -> LocalServerManager.currentAgyHubRpcBinding(runtime.id) != null
            AgentKind.CODEX -> RustCodexRuntime.existingBinding(app, runtime.id) != null
            AgentKind.OPENCODE -> RustOpenCodeRuntime.activeConnections(app).any { it.runtimeId == runtime.id }
            AgentKind.DSH -> DshLocalRuntime.selectedSession(app)?.runtimeId == runtime.id
            AgentKind.CLAUDE -> false
        }

        suspend fun warmOne(agent: AgentKind, extra: Boolean) {
            // Revalidate at the provider's own admission gate, not just at enqueue time.
            val checkHost: suspend () -> RustLocalBridge.Session = {
                currentCoroutineContext().ensureActive()
                if (LocalAgentLifecycleSignal.focus.value != focus ||
                    LocalAgentLifecycleSignal.window.value != window ||
                    LocalAgentLifecycleSignal.admission.value != revision ||
                    LinuxEnvironmentManager.executorChanges.value != executorRevision ||
                    Prefs.strategy(app).value != mode || key(agent) in Prefs.explicitlyStopped(app) ||
                    AgentPersistentStorage.configuredProfile(app) != focus.profile ||
                    RuntimeEnvironments.current(app).id != runtime.id || AuthPreferences.isRemoteEndpoint() ||
                    agent !in AgentPreferences.enabledSync(app) || !LocalServerManager.isCurrentRustHost(host)) {
                    throw CancellationException("Runtime admission expired")
                }
                host
            }
            try {
                checkHost()
                if (hasLiveBinding(agent)) return
                // An already running spare needs no on-disk inspection. Only a new speculative
                // launch needs positive installed/compatible inventory.
                if (extra && (agent == AgentKind.CODEX || agent == AgentKind.OPENCODE) &&
                    LocalCliJobs.installedVersion(app, agent.name.lowercase(), runtime.id) == null) return
                checkHost()
                if (hasLiveBinding(agent)) return
                when (agent) {
                    AgentKind.AGY -> LocalServerManager.launchAgyHubStart(app, runtime.id, false, checkHost, runtime)?.join()
                    AgentKind.CODEX -> RustCodexRuntime.bind(app, false, runtime.id, checkHost, runtime)
                    AgentKind.OPENCODE -> RustOpenCodeRuntime.bind(app, false, runtime.id, checkHost, runtime)
                    AgentKind.DSH -> onWarmDsh?.invoke()
                    AgentKind.CLAUDE -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RustCodexRuntime.CliNotInstalled) {
                // Precisely the same normal "not installed" state as the existing readiness UI.
            } catch (failure: Exception) {
                Log.w(TAG, "Skipped ${agent.name} startup: ${failure.javaClass.simpleName}")
            }
        }

        val agents = wave.map(AgentKind::valueOf)
        val primary = agents.filter { it == focus.agent }
        val extras = agents.filterNot { it == focus.agent }

        for (agent in primary) {
            warmOne(agent, extra = false)
        }
        if (isInitialWarmup && !window.pressure) {
            LocalAgentLifecycleSignal.openStartupSelectionWindow()
        }
        if (extras.isNotEmpty()) {
            // Do not delay the focused bind while waiting for the first frame.
            LocalAgentLifecycleSignal.firstFrame.first { it }
            coroutineScope {
                extras.forEachIndexed { index, agent ->
                    launch {
                        if (index > 0) delay(STAGGER_MS * index)
                        warmOne(agent, extra = true)
                    }
                }
            }
        }
        if (isInitialWarmup && !window.pressure) {
            completedInitialWarmups.add(warmupKey)
        }
    }
}
