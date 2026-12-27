package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** APP-side startup, not a Rust residency/idle scheduler. The private Android
 * owner starts enabled native CLIs in the selected installed environment
 * through the existing platform launch implementation. No preliminary guest
 * command gates Bridge startup or native launch. No synthetic session,
 * timer-based wake/park, duplicate daemon table, or account state is created.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun LocalServerManager.startEnabledLocalClis(
    context: Context, session: RustLocalBridge.Session, binding: AndroidRuntimeBinding,
) = supervisorScope {
    val preferences = AgentPreferences(context)
    val signal = LocalAgentLifecycleSignal
    var selectionRevision: Long? = null
    val attempted = mutableSetOf<AgentKind>()
    val failedAt = mutableMapOf<AgentKind, Long>()
    val starting = mutableMapOf<AgentKind, Job>()
    val events = listOf<Flow<*>>(RuntimeSharedBridgeScope.selected, preferences.enabled, preferences.hasChosen,
        signal.admission, LinuxEnvironmentManager.states, LinuxEnvironmentManager.executorChanges,
        ComponentTasks.busy, LocalCliJobs.busy, AgentPersistentStorage.observeActiveProfile(context))
    events.map { it.map { Unit } }.merge().conflate().collect {
        if (!isCurrentRustHost(session) || AuthPreferences.isRemoteEndpoint()) return@collect
        val stamp = try { binding.observe() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                Log.e("EnabledLocalCliStartup", "Cannot observe selected Linux environment", failure)
                return@collect
            }
        val profile = stamp.getString("profile")
        val runtime = RuntimeEnvironments.current(context)
        fun current() = isCurrentRustHost(session) && !AuthPreferences.isRemoteEndpoint() &&
            runCatching { binding.matches(stamp) && RuntimeEnvironments.current(context).identity == runtime.identity &&
                AgentPersistentStorage.configuredProfile(context) == profile }.getOrDefault(false)

        // The selected installation/profile is already fenced by the Android
        // binding. Only the real provider launch establishes native readiness.
        // No extra guest probe, readiness flag, or focus-dependent startup.
        val revision = stamp.getLong("revision")
        if (selectionRevision != revision) {
            selectionRevision = revision
            attempted.clear()
            failedAt.clear()
            signal.openStartupSelectionWindow()
        }
        if (!stamp.getBoolean("installed") || !current()) return@collect
        // The enabled selection itself authorizes a real launch. No second
        // CLI installation/probe/stop whitelist before native startup.
        val enabled = preferences.enabled.value
        attempted.retainAll(enabled)
        failedAt.keys.retainAll(enabled)
        val now = android.os.SystemClock.elapsedRealtime()
        val focusedAgent = signal.focus.value?.agent?.takeIf { it in enabled }
        val pending = (enabled - attempted).sortedBy { if (it == focusedAgent) 0 else 1 }
        var staggerIndex = 0
        for (agent in pending) {
            if (starting[agent]?.isActive == true) continue
            val lastFailure = failedAt[agent]
            if (lastFailure != null && now - lastFailure < 5_000L) continue
            val isPrimaryFocus = agent == focusedAgent
            val staggerSlot = if (isPrimaryFocus) 0 else if (focusedAgent != null) ++staggerIndex else staggerIndex++
            attempted.add(agent)
            var failed = false
            val task = launch(start = CoroutineStart.LAZY) {
                fun stillRequested() = current() && agent in preferences.enabled.value
                try {
                    if (!isPrimaryFocus) {
                        withTimeoutOrNull(1_500L) { signal.firstFrame.first { it } }
                        if (staggerSlot > 0) delay(staggerSlot * 350L)
                    }
                    check(stillRequested())
                    val provider = agent.name.lowercase(java.util.Locale.ROOT)
                    // Claude CLI is per native conversation. Only probe its
                    // native authentication; never create a blank conversation
                    // just to keep a process resident.
                    if (agent != AgentKind.CLAUDE) {
                        val receipt = LocalProviderWakeCoordinator.ensureReady(
                            context = context,
                            provider = provider,
                            profile = profile,
                            runtimeId = runtime.id,
                            stillValid = ::stillRequested,
                        )
                        check(stillRequested() && receipt.result.getString("runtimeId") == runtime.id &&
                            !receipt.result.isNull("generation")) { "Native CLI owner not confirmed" }
                    }
                    // Observe native auth and quota panels asynchronously without blocking startup.
                    if (stillRequested()) {
                        launch {
                            val scopeQuery = "profile=${Uri.encode(profile)}&runtimeId=${Uri.encode(runtime.id)}"
                            val auth = runCatching {
                                session.call("/api/v2/auth/status?$scopeQuery",
                                    JSONObject().put("provider", provider).put("probeOnly", true), timeoutSeconds = 30)
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                Log.w("EnabledLocalCliStartup", "Auth status observation failed for ${agent.name} (${runtime.id})", err)
                            }.getOrNull()
                            // Observe the catalog only after the real account has been resolved.
                            // This read uses the already launched owner and cannot wake another CLI.
                            if (auth?.optString("source") == "native" && stillRequested()) {
                                runCatching {
                                    session.call("/api/v2/providers/controls?$scopeQuery&provider=${Uri.encode(provider)}&wake=false&refresh=true",
                                        timeoutSeconds = 30)
                                }.onFailure { err ->
                                    if (err is CancellationException) throw err
                                    Log.w("EnabledLocalCliStartup", "Control catalog observation failed for ${agent.name} (${runtime.id})", err)
                                }
                            }
                            if (agent == AgentKind.AGY && stillRequested()) {
                                runCatching {
                                    session.call("/api/v2/agy/account?profile=${Uri.encode(profile)}&runtimeId=${Uri.encode(runtime.id)}",
                                        timeoutSeconds = 20)
                                }.onFailure { err ->
                                    if (err is CancellationException) throw err
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    failed = true
                    attempted.remove(agent)
                    failedAt[agent] = android.os.SystemClock.elapsedRealtime()
                    Log.e("EnabledLocalCliStartup", "Enabled ${agent.name} startup failed (${runtime.id})", failure)
                }
            }
            starting[agent] = task
            // A scope/enable transition may have occurred in-flight. Reconcile
            // after actual completion without tight-looping on failure.
            task.invokeOnCompletion { if (!failed) signal.requestAdmission() }
            task.start()
        }
    }
}
