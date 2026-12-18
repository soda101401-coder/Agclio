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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** One cancellable startup wave, admitted by the same foreground/model selection as the chat.
 * No session creation or login here. The normal demand path always retains provider ownership. */
object LocalAgentStartup {
    private const val STEP_MS = 1_500L
    private const val TAG = "LocalAgentStartup"

    suspend fun warm(
        context: Context,
        focus: LocalAgentLifecycleSignal.Focus,
        native: Set<AgentKind>,
        mode: AppRuntimeStrategy,
        window: LocalAgentLifecycleSignal.Window,
        revision: Long,
        executorRevision: Long,
    ) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val host = LocalServerManager.activeRustHost() ?: return@withContext
        val runtime = RuntimeEnvironments.current(app)
        if (focus.remote || !window.foreground || AuthPreferences.isRemoteEndpoint() || !runtime.isInstalled ||
            runtime.id != focus.runtimeId || !AgentPreferences.hasChosenSync(app)) return@withContext
        val eligible = native.filter { agent ->
            when (agent) {
                // Shared services are demand-only. A UI snapshot cannot attest to every external holder.
                AgentKind.AGY -> focus.agent == agent && LocalServerManager.supportsAgyHub(app, runtime)
                AgentKind.CODEX -> runtime.supportsStdio && RustCodexRuntime.managesLocal(app) &&
                    (focus.agent == agent || !RustCodexRuntime.sharedTuiRequested(app))
                AgentKind.OPENCODE -> runtime.supportsStdio && RustOpenCodeRuntime.managesLocal(app)
                AgentKind.DSH -> false // demand belongs to the session-aware DSH adapter
                AgentKind.CLAUDE -> false // on-demand stdio, not a daemon
            }
        }
        fun key(agent: AgentKind) = LocalAgentLifecycleSignal.key(focus.profile, runtime.id, agent)
        val keys = eligible.associateBy(::key)
        val stopped = Prefs.explicitlyStopped(app).mapNotNull(keys::get).toSet()
        val recent = Prefs.recent(app).mapNotNull(keys::get)
        // An active local ACP/Paseo owner has no native enum; it still admits safe spares.
        val wave = mode.admission(focus.agent?.name ?: "session", eligible.map { it.name },
            recent.map { it.name }, stopped.mapTo(mutableSetOf()) { it.name }, !window.pressure)
        fun hasLiveBinding(agent: AgentKind): Boolean = when (agent) {
            AgentKind.AGY -> LocalServerManager.currentAgyHubRpcBinding(runtime.id) != null
            AgentKind.CODEX -> RustCodexRuntime.existingBinding(app, runtime.id) != null
            AgentKind.OPENCODE -> RustOpenCodeRuntime.activeConnections(app).any { it.runtimeId == runtime.id }
            AgentKind.DSH, AgentKind.CLAUDE -> false
        }
        for (name in wave) {
            val agent = AgentKind.valueOf(name)
            val extra = agent != focus.agent
            if (extra) {
                // Do not cancel the focused bind merely because the first frame arrived.
                LocalAgentLifecycleSignal.firstFrame.first { it }
                delay(STEP_MS)
            }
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
                // An already running spare needs no on-disk inspection. Only a new speculative
                // launch needs positive installed/compatible inventory.
                if (extra && (hasLiveBinding(agent) ||
                        LocalCliJobs.installedVersion(app, agent.name.lowercase(), runtime.id) == null)) continue
                checkHost()
                if (hasLiveBinding(agent)) continue
                when (agent) {
                    AgentKind.AGY -> LocalServerManager.launchAgyHubStart(app, runtime.id, false, checkHost, runtime)?.join()
                    AgentKind.CODEX -> RustCodexRuntime.bind(app, false, runtime.id, checkHost, runtime)
                    AgentKind.OPENCODE -> RustOpenCodeRuntime.bind(app, false, runtime.id, checkHost, runtime)
                    AgentKind.DSH, AgentKind.CLAUDE -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RustCodexRuntime.CliNotInstalled) {
                // Precisely the same normal "not installed" state as the existing readiness UI.
            } catch (failure: Exception) {
                Log.w(TAG, "Skipped ${agent.name} startup: ${failure.javaClass.simpleName}")
            }
        }
    }
}
