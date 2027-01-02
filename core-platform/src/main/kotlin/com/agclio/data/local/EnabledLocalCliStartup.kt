package com.agclio.data.local

import com.agclio.data.agent.AgentPreferences
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class EnabledCliStartCompletion(
    val agent: AgentKind, val revision: Long, val failed: Boolean, val failedAt: Long?,
    val deferredCached: Boolean = false,
)

/** Read the actual native account once after the launch receipt. AGY's aggregate
 * endpoint already publishes its native auth/quota observation into AuthCatalog. */
internal fun readStartupAccountReceipt(
    agent: AgentKind, provider: String, profile: String, scopeQuery: String, agyGeneration: Long?,
    call: (path: String, body: JSONObject?, timeoutSeconds: Long, headers: Map<String, String>) -> JSONObject,
): Boolean = if (agent == AgentKind.AGY) {
    // This endpoint resolves profile from the header, not the query. Pin the
    // already launched generation so this background read cannot restart a Hub.
    val result = call("/api/v2/agy/account?$scopeQuery&generation=${checkNotNull(agyGeneration)}",
        null, 30, mapOf("X-Agclio-Persistence-Environment" to profile))
    check(result.optJSONObject("account")?.opt("isLoggedIn") is Boolean) {
        "AGY did not return a native authentication receipt"
    }
    true
} else {
    call("/api/v2/auth/status?$scopeQuery",
        JSONObject().put("provider", provider).put("probeOnly", true), 30, emptyMap())
        .optString("source") == "native"
}

/** Single-owner startup bookkeeping; only the event collector changes these tables. */
internal class EnabledCliStartupState {
    private var selectionRevision: Long? = null
    private val attempted = mutableSetOf<AgentKind>()
    private val deferredCached = mutableSetOf<AgentKind>()
    private val failedAt = mutableMapOf<AgentKind, Long>()
    private val starting = mutableMapOf<AgentKind, Long>()

    fun select(revision: Long): Boolean {
        if (selectionRevision == revision) return false
        selectionRevision = revision
        attempted.clear()
        deferredCached.clear()
        failedAt.clear()
        // Existing flights must settle before another wake can share the
        // same runtime-wide launcher after an executor revision.
        return true
    }

    fun retain(enabled: Set<AgentKind>) {
        attempted.retainAll(enabled)
        deferredCached.retainAll(enabled)
        failedAt.keys.retainAll(enabled)
    }

    fun pending(enabled: Set<AgentKind>, focus: AgentKind?, now: Long): List<AgentKind> {
        if (focus != null && focus in enabled && focus in deferredCached && focus !in starting) {
            deferredCached.remove(focus)
            attempted.remove(focus)
        }
        return (enabled - attempted).filter { agent ->
            agent !in starting && (failedAt[agent]?.let { now - it >= 5_000L } ?: true)
        }.sortedBy { if (it == focus) 0 else 1 }
    }

    fun begin(agent: AgentKind, revision: Long) {
        attempted.add(agent)
        starting[agent] = revision
    }

    fun complete(completion: EnabledCliStartCompletion) {
        if (starting[completion.agent] != completion.revision) return
        starting.remove(completion.agent)
        if (selectionRevision != completion.revision) return
        if (completion.deferredCached && !completion.failed) {
            deferredCached.add(completion.agent)
            return
        }
        if (!completion.failed) return
        attempted.remove(completion.agent)
        completion.failedAt?.let { failedAt[completion.agent] = it }
    }
}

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
    val state = EnabledCliStartupState()
    val completions = Channel<EnabledCliStartCompletion>(Channel.UNLIMITED)
    val events = listOf<Flow<*>>(RuntimeSharedBridgeScope.selected, signal.window, preferences.enabled, preferences.hasChosen,
        signal.focus, signal.admission, LinuxEnvironmentManager.states, LinuxEnvironmentManager.executorChanges,
        ComponentTasks.busy, LocalCliJobs.busy, AgentPersistentStorage.observeActiveProfile(context))
    val observations: Flow<EnabledCliStartCompletion?> = events.map { it.map { null } }.merge().conflate()
    try {
        merge(observations, completions.receiveAsFlow()).collect { completed ->
            if (!isCurrentRustHost(session) || AuthPreferences.isRemoteEndpoint()) {
                completed?.let(state::complete)
                return@collect
            }
            val stamp = try { binding.observe() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    Log.e("EnabledLocalCliStartup", "Cannot observe selected Linux environment", failure)
                    completed?.let(state::complete)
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
            if (state.select(revision)) signal.openStartupSelectionWindow()
            completed?.let(state::complete)
            if (!stamp.getBoolean("installed") || !current()) return@collect
            // Headless background wakes (e.g. LocalAutomationWorker) execute their own
            // scheduled turn directly; never pre-launch enabled interactive CLIs while
            // the UI is not in the foreground.
            val isUiForeground = RuntimeSharedBridgeScope.selected.value?.foreground ?: signal.window.value.foreground
            if (!isUiForeground) return@collect
            // The enabled selection itself authorizes a real launch. No second
            // CLI installation/probe/stop whitelist before native startup.
            val enabled = preferences.enabled.value
            state.retain(enabled)
            val now = android.os.SystemClock.elapsedRealtime()
            val focusedAgent = signal.focus.value?.agent?.takeIf { it in enabled }
            val pending = state.pending(enabled, focusedAgent, now)
            var staggerIndex = 0
            for (agent in pending) {
                val isPrimaryFocus = agent == focusedAgent
                val staggerSlot = if (isPrimaryFocus) 0 else if (focusedAgent != null) ++staggerIndex else staggerIndex++
                state.begin(agent, revision)
                var failed = false
                var failedAt: Long? = null
                var deferredCached = false
                val task = launch(start = CoroutineStart.LAZY) {
                    fun stillRequested() = current() && agent in preferences.enabled.value
                    try {
                        if (!isPrimaryFocus) {
                            withTimeoutOrNull(1_500L) { signal.firstFrame.first { it } }
                            if (staggerSlot > 0) delay(staggerSlot * 350L)
                        }
                        check(stillRequested())
                        val provider = agent.name.lowercase(java.util.Locale.ROOT)
                        val scopeQuery = "profile=${Uri.encode(profile)}&runtimeId=${Uri.encode(runtime.id)}"
                        // Plan A: Non-focused enabled CLIs with an existing persisted at-rest
                        // control catalog stay asleep until focused or messaged, avoiding cold-start
                        // CPU/RAM spikes while keeping UI model/config pickers instant from SQLite.
                        if (!isPrimaryFocus && signal.focus.value?.agent != agent) {
                            val cachedSource = runCatching {
                                session.call(
                                    "/api/v2/providers/controls?$scopeQuery&provider=${Uri.encode(provider)}&cacheOnly=true",
                                    timeoutSeconds = 10,
                                ).optString("source")
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                            }.getOrNull()
                            if (cachedSource == "atRestCached" || cachedSource == "sessionCached") {
                                deferredCached = true
                                return@launch
                            }
                        }
                        // Claude CLI is per native conversation. Only probe its
                        // native authentication; never create a blank conversation
                        // just to keep a process resident.
                        var agyGeneration: Long? = null
                        var launchedGeneration: String? = null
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
                            launchedGeneration = receipt.result.opt("generation")?.toString()
                                ?.takeIf { it.isNotBlank() && it != "null" }
                            if (agent == AgentKind.AGY) agyGeneration = receipt.result.getLong("generation")
                        }
                        // Observe native auth and quota panels asynchronously without blocking startup.
                        if (stillRequested()) {
                            launch {
                                val authObserved = runCatching {
                                    readStartupAccountReceipt(agent, provider, profile, scopeQuery, agyGeneration) { path, body, seconds, headers ->
                                        session.call(path, body, timeoutSeconds = seconds, headers = headers)
                                    }
                                }.onFailure { err ->
                                    if (err is CancellationException) throw err
                                    Log.w("EnabledLocalCliStartup", "Auth status observation failed for ${agent.name} (${runtime.id})", err)
                                }.getOrNull()
                                // Observe the catalog only after the real account has been resolved.
                                // This read uses the already launched owner and cannot wake another CLI.
                                if (authObserved == true && stillRequested()) {
                                    runCatching {
                                        session.call("/api/v2/providers/controls?$scopeQuery&provider=${Uri.encode(provider)}&wake=false&refresh=true",
                                            timeoutSeconds = 30)
                                    }.onFailure { err ->
                                        if (err is CancellationException) throw err
                                        Log.w("EnabledLocalCliStartup", "Control catalog observation failed for ${agent.name} (${runtime.id})", err)
                                    }
                                }
                                // One-shot cold catalog probe: if this non-focused CLI was woken solely
                                // to populate an empty at-rest catalog and the user still isn't focused
                                // on or leasing it, retire it immediately instead of leaving it resident
                                // under the user-session retention tiers.
                                val gen = launchedGeneration
                                if (!isPrimaryFocus && gen != null && stillRequested() && "cli-stop-idle-v1" in session.capabilities) {
                                    val protection = RuntimeSharedBridgeScope.selected.value?.protection
                                        ?: captureCliSleepProtection(profile)
                                    val owner = CliSleepOwner(
                                        provider = provider,
                                        runtimeId = runtime.id,
                                        generation = gen,
                                        profile = profile,
                                    )
                                    if (signal.focus.value?.agent != agent && !protection.protects(owner)) {
                                        val stopped = runCatching {
                                            session.stopIdleCli(
                                                provider = provider,
                                                runtimeId = runtime.id,
                                                generation = gen,
                                                profile = profile,
                                                idleAfterMs = 0L,
                                            ).stopped > 0
                                        }.onFailure { err ->
                                            if (err is CancellationException) throw err
                                            Log.w("EnabledLocalCliStartup", "Post-probe retire failed for ${agent.name} (${runtime.id})", err)
                                        }.getOrDefault(false)
                                        if (stopped) {
                                            deferredCached = true
                                            signal.changed()
                                        }
                                    }
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        failed = true
                        if (stillRequested()) {
                            failedAt = android.os.SystemClock.elapsedRealtime()
                            Log.e("EnabledLocalCliStartup", "Enabled ${agent.name} startup failed (${runtime.id})", failure)
                        }
                    }
                }
                // Completion is a non-conflated event: a stale flight cannot
                // mark the newly selected environment as failed or suppress its wake.
                task.invokeOnCompletion { cause ->
                    completions.trySend(EnabledCliStartCompletion(agent, revision,
                        failed || cause != null, failedAt ?: cause?.let { android.os.SystemClock.elapsedRealtime() },
                        deferredCached = deferredCached && !failed && cause == null))
                    // Idle scheduling also needs to observe a newly bound owner,
                    // including an old scope whose native launch settled late.
                    signal.changed()
                }
                task.start()
            }
        }
    } finally { completions.close() }
}
