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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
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
        }
        if (!stamp.getBoolean("installed") || !current() || !preferences.hasChosen.value) return@collect
        // The enabled selection itself authorizes a real launch. No second
        // CLI installation/probe/stop whitelist before native startup.
        val enabled = preferences.enabled.value
        attempted.retainAll(enabled)
        for (agent in enabled - attempted) {
            if (starting[agent]?.isActive == true) continue
            attempted.add(agent)
            val task = launch(start = CoroutineStart.LAZY) {
                fun stillRequested() = current() && preferences.hasChosen.value && agent in preferences.enabled.value
                try {
                    check(stillRequested())
                    val provider = agent.name.lowercase(java.util.Locale.ROOT)
                    // Claude CLI is per native conversation. Only probe its
                    // native authentication; never create a blank conversation
                    // just to keep a process resident.
                    if (agent != AgentKind.CLAUDE) {
                        val receipt = RuntimeBridgeHooks.executeSessionHostCapability(context,
                            JSONObject().put("kind", "prepare").put("provider", provider).put("profile", profile)
                                .put("intent", JSONObject()))
                        check(stillRequested() && receipt.result.getString("runtimeId") == runtime.id &&
                            !receipt.result.isNull("generation")) { "Native CLI owner not confirmed" }
                    }
                    // The APP's actual launch came first. Rust now reads the
                    // provider's real protocol/auth state for login and chat.
                    check(stillRequested())
                    val reply = session.call("/api/v2/auth/status?profile=${Uri.encode(profile)}&runtimeId=${Uri.encode(runtime.id)}",
                        JSONObject().put("provider", provider).put("probeOnly", true), timeoutSeconds = 120)
                    check(stillRequested() && reply.optString("profile") == profile &&
                        reply.optString("source") == "native") {
                        reply.optString("probeError").ifBlank { "Native authentication observation not confirmed" }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.e("EnabledLocalCliStartup", "Enabled ${agent.name} startup/auth failed (${runtime.id})", failure)
                }
            }
            starting[agent] = task
            // A scope/enable transition may have occurred in-flight. Reconcile
            // after actual completion without retrying an unchanged failure.
            task.invokeOnCompletion { signal.requestAdmission() }
            task.start()
        }
    }
}
