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

/** A real successful guest execution receipt, valid only for its selected installation. */
internal data class PreparedLocalEnvironment(
    val profile: String, val runtimeId: String, val installIdentity: String?, val executorRevision: Long,
) {
    constructor(selection: RuntimeSharedBridgeScope.Selection) :
        this(selection.profile, selection.runtimeId, selection.installIdentity, selection.executorRevision)
    fun matches(selection: RuntimeSharedBridgeScope.Selection): Boolean =
        selection.installed && this == PreparedLocalEnvironment(selection)
    fun matches(stamp: JSONObject): Boolean = stamp.getBoolean("installed") &&
        profile == stamp.getString("profile") && runtimeId == stamp.getString("runtimeId") &&
        installIdentity == stamp.optString("installIdentity").takeUnless { stamp.isNull("installIdentity") } &&
        executorRevision == stamp.getLong("executorRevision")
}

internal suspend fun prepareLocalEnvironment(
    runtime: RuntimeEnvironment, profile: String, current: () -> Boolean,
) {
    check(runtime.isInstalled && runtime.supportsStdio && current()) { "Selected Linux environment is unavailable" }
    // The environment is a supervised userspace executor, not a VM. Enter the
    // actual guest and wait for its native exit receipt, with no dummy daemon.
    val executable = runtime.resolveExecutable("true", runtime.homePath)
    val receipt = runtime.executeArgv(listOf(executable), timeoutSeconds = 20,
        workingDir = runtime.homePath, storageProfile = profile, maxOutputBytes = 4096)
    check(receipt.exitCode == 0 && current()) {
        receipt.output.takeIf { it.isNotBlank() } ?: "Selected Linux environment did not confirm readiness (exit ${receipt.exitCode})"
    }
}

/** APP-side startup, not a Rust residency/idle scheduler. The private Android
 * owner opens the selected Linux environment and starts enabled native CLIs
 * through the existing platform launch implementation. No synthetic session,
 * timer-based wake/park, duplicate daemon table, or account state is created.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun LocalServerManager.startEnabledLocalClis(
    context: Context, session: RustLocalBridge.Session, binding: AndroidRuntimeBinding,
    initialEnvironment: PreparedLocalEnvironment? = null,
) = supervisorScope {
    val preferences = AgentPreferences(context)
    val signal = LocalAgentLifecycleSignal
    var environment: JSONObject? = null
    var environmentAttempted = false
    var environmentConfirmed = false
    var foreground = false
    val attempted = mutableSetOf<AgentKind>()
    val starting = mutableMapOf<AgentKind, Job>()
    val events = listOf<Flow<*>>(RuntimeSharedBridgeScope.selected, preferences.enabled, preferences.hasChosen,
        signal.window, signal.admission, LinuxEnvironmentManager.states, LinuxEnvironmentManager.executorChanges,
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
        val visible = RuntimeSharedBridgeScope.selected.value?.foreground ?: signal.window.value.foreground
        fun current() = isCurrentRustHost(session) && !AuthPreferences.isRemoteEndpoint() &&
            runCatching { binding.matches(stamp) && RuntimeEnvironments.current(context).identity == runtime.identity &&
                AgentPersistentStorage.configuredProfile(context) == profile }.getOrDefault(false)

        // New environment/installation/profile, or returning to the app,
        // authorizes one fresh environment readiness check. Ordinary UI
        // focus changes and background memory pressure do not stop anything.
        if (environment?.optLong("revision") != stamp.getLong("revision") || (visible && !foreground)) {
            val alreadyPrepared = environment == null && initialEnvironment?.matches(stamp) == true
            environment = stamp
            environmentAttempted = alreadyPrepared
            environmentConfirmed = alreadyPrepared
            attempted.clear()
        }
        foreground = visible
        if (!stamp.getBoolean("installed") || !runtime.isInstalled || !runtime.supportsStdio || !current()) return@collect
        if (!environmentAttempted) {
            environmentAttempted = true
            try {
                prepareLocalEnvironment(runtime, profile, ::current)
                environmentConfirmed = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                Log.e("EnabledLocalCliStartup", "Linux environment startup failed (${runtime.id})", failure)
                return@collect
            }
        }
        if (!environmentConfirmed || !current() || !preferences.hasChosen.value) return@collect
        val enabled = preferences.enabled.value.filterTo(mutableSetOf()) { agent ->
            !signal.isStopped(context, agent, runtime.id) && RuntimeEnvironments.isAgentCliInstalledSync(runtime, agent)
        }
        attempted.retainAll(enabled)
        for (agent in enabled - attempted) {
            if (starting[agent]?.isActive == true) continue
            attempted.add(agent)
            val task = launch(start = CoroutineStart.LAZY) {
                fun stillRequested() = current() && preferences.hasChosen.value && agent in preferences.enabled.value &&
                    !signal.isStopped(context, agent, runtime.id)
                try {
                    check(stillRequested())
                    val provider = agent.name.lowercase(java.util.Locale.ROOT)
                    // Claude CLI is per native conversation. Only probe its
                    // native authentication; never create a blank conversation
                    // just to keep a process resident.
                    if (agent != AgentKind.CLAUDE) {
                        val receipt = RuntimeBridgeHooks.executeSessionHostCapability(context,
                            JSONObject().put("kind", "prepare").put("provider", provider).put("profile", profile)
                                .put("intent", JSONObject().put("resident", true)))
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
