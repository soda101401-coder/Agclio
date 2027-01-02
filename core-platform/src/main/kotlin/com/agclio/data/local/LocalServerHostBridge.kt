package com.agclio.data.local

import com.agclio.data.agent.AgentPreferences
import com.agclio.data.agent.BackgroundChatTurn
import com.agclio.data.automation.LocalAutomationScheduler
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

private const val HOST_BRIDGE_TAG = "LocalServerHostBridge"

// Only runtime-wide preparations may share a provider wake. A conversation
// or adapter-specific request owns its own native execution and release receipt.
internal fun isRuntimeWidePrepare(request: JSONObject): Boolean =
    request.optString("kind") == "prepare" &&
        request.optString("provider").isNotBlank() &&
        request.isNull("conversationId") &&
        request.optJSONObject("intent")?.isNull("providerId") != false

/**
 * Serves Rust's reverse host-capability requests (`prepare`, native CLI/storage/git helpers)
 * and publishes Android lifecycle/residency signals for the active Rust bridge session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun LocalServerManager.serveSessionHostRequests(
    context: Context,
    session: RustLocalBridge.Session,
) = supervisorScope {
    val runtimeBinding = AndroidRuntimeBinding(context, session.generation)
    if ("video-studio-v1" in session.capabilities) launch {
        RuntimeBridgeHooks.serveVideoExportJobs(context, session)
    }
    // Launch directly in the one Android runtime owner. Never wait for a
    // Rust reaper/prewarm loop, UI focus, or first chat submission.
    launch { startEnabledLocalClis(context, session, runtimeBinding) }
    if ("cli-stop-idle-v1" in session.capabilities) launch {
        runAndroidCliSleepScheduler(context, session)
    }
    if ("runtime-residency-v1" in session.capabilities) launch {
        publishResidencyActivityLoop(context, session, runtimeBinding)
    }
    val permits = Semaphore(4)
    while (session.isAlive && rustHost === session) {
        if (!isCurrentRustHost(session)) {
            delay(250)
            continue
        }
        permits.acquire()
        val item = try {
            session.nextSessionHostRequest()
        } catch (cancelled: CancellationException) {
            permits.release()
            throw cancelled
        } catch (_: Exception) {
            permits.release()
            delay(250)
            continue
        }
        if (item == null) {
            permits.release()
            continue
        }
        launch {
            try {
                dispatchSessionHostRequest(context, session, runtimeBinding, item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Malformed envelope: drop this private request, never run or retry it.
            } finally {
                permits.release()
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun LocalServerManager.publishResidencyActivityLoop(
    context: Context,
    session: RustLocalBridge.Session,
    runtimeBinding: AndroidRuntimeBinding,
) {
    val signal = LocalAgentLifecycleSignal
    val terminalChanges = LocalTerminalManager.sessions.flatMapLatest { list ->
        if (list.isEmpty()) flowOf(false) else combine(list.map { it.isExited }) { it.any { exited -> !exited } }
    }
    val heartbeat = flow {
        while (session.isAlive && rustHost === session) {
            emit(Unit)
            delay(60_000)
        }
    }
    val events = listOf<Flow<*>>(
        signal.window,
        signal.focus,
        ProviderFocusLeaseStore.activeLeases,
        signal.startupWindowUntilMs,
        signal.uiOperations,
        RuntimeBindingInventory.activeAgentWork,
        RuntimeBindingInventory.pendingApprovalsActive,
        LocalCliJobs.busy,
        ComponentTasks.busy,
        LinuxEnvironmentManager.states,
        LinuxEnvironmentManager.executorChanges,
        AuthPreferences.getInstance(context).observeEnvironmentType(),
        AgentPersistentStorage.observeActiveProfile(context),
        terminalChanges,
        LocalAutomationScheduler.runningTaskId,
        BackgroundChatTurn.receipt,
        RuntimeSharedBridgeScope.selected,
    )
    (events.map { f -> f.map { Unit } } + heartbeat).merge().conflate().collect {
        if (!session.isAlive || rustHost !== session || !isCurrentRustHost(session)) return@collect
        val profile = AgentPersistentStorage.configuredProfile(context)
        val headless = RuntimeSharedBridgeScope.selected.value
        val window = headless?.let {
            LocalAgentLifecycleSignal.Window(it.foreground, it.backgroundSince, it.pressure)
        } ?: signal.window.value
        val now = SystemClock.elapsedRealtime()
        val activeRuntimeId = RuntimeEnvironments.current(context).id
        val focus = if (headless != null) headless.protection.focusedProvider?.let { provider ->
            JSONObject().put("provider", provider).put("runtimeId", headless.protection.focusedRuntimeId).put("profile", headless.profile)
        } else signal.focus.value?.takeIf { it.profile == profile && !it.remote }?.let { f ->
            JSONObject()
                .put("provider", f.agent?.name?.lowercase(Locale.ROOT) ?: JSONObject.NULL)
                .put("runtimeId", f.runtimeId)
                .put("profile", f.profile)
        }
        val protectedProviders = headless?.protection?.providersForRuntime(activeRuntimeId)?.sorted()
            ?: ProviderFocusLeaseStore.protectedProviders(activeRuntimeId)
        val external = platformHostHasActiveWork()
        val body = JSONObject()
            .put("profile", profile)
            .put("foreground", window.foreground)
            .put("pressure", window.pressure)
            .put("backgroundAgeMs", window.backgroundSince?.let { (now - it).coerceAtLeast(0L) } ?: JSONObject.NULL)
            .put("startupRemainingMs", signal.startupWindowUntilMs.value?.let { (it - now).coerceAtLeast(0L) } ?: JSONObject.NULL)
            .put("focus", focus ?: JSONObject.NULL)
            .put("protectedProviders", JSONArray(protectedProviders))
            .put("externalWork", external)
        try {
            val binding = runtimeBinding.observe()
            if (binding.getString("profile") == profile && isCurrentRustHost(session) &&
                AgentPersistentStorage.configuredProfile(context) == profile
            ) {
                session.publishHostActivity(body.put("runtimeBinding", binding))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            /* Missing observation cannot authorize either launch or idle retirement. */
        }
    }
}

private suspend fun LocalServerManager.dispatchSessionHostRequest(
    context: Context,
    session: RustLocalBridge.Session,
    runtimeBinding: AndroidRuntimeBinding,
    item: JSONObject,
) {
    val id = item.getLong("requestId")
    val request = item.getJSONObject("request")
    val profile = request.getString("profile")
    val remaining = item.optLong("remainingMs", 0L)
    val stamp = item.optJSONObject("runtimeBinding")
    fun current() = isCurrentRustHost(session) &&
        AgentPersistentStorage.configuredProfile(context) == profile &&
        !AuthPreferences.isRemoteEndpoint() &&
        runCatching {
            RuntimeSharedBridgeScope.selected.value?.confirm(context)
            stamp == null || runtimeBinding.matches(stamp)
        }.getOrDefault(false)
    fun originalHostAlive() = session.isAlive && rustHost === session

    var prepared: RuntimeBridgeHooks.SessionHostReceipt? = null
    var receiptAttempted = false
    suspend fun releaseKnown() {
        val value = prepared ?: return
        prepared = null
        withContext(NonCancellable) { runCatching { value.releaseIfUnclaimed() } }
    }
    try {
        check(current() && remaining > 0) { "Platform host request expired or changed scope" }
        val reqProvider = request.optString("provider")
        withTimeout(remaining) {
            prepared = if (isRuntimeWidePrepare(request)) {
                LocalProviderWakeCoordinator.ensureReady(
                    context = context,
                    provider = reqProvider,
                    profile = profile,
                    runtimeId = request.optString("runtimeId").ifBlank { RuntimeEnvironments.current(context).id },
                    cwd = request.optString("cwd").takeIf(String::isNotBlank),
                    intent = request.optJSONObject("intent") ?: JSONObject(),
                    stillValid = ::current,
                )
            } else {
                RuntimeBridgeHooks.executeSessionHostCapability(context, request)
            }
        }
        val receipt = checkNotNull(prepared)
        if (!current()) {
            releaseKnown()
            if (originalHostAlive()) {
                runCatching { session.completeSessionHostRequest(id, false, null, "Platform host scope changed") }
            }
            return
        }
        receiptAttempted = true
        val accepted = try {
            session.completeSessionHostRequest(id, true, receipt.result, null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (accepted == false) releaseKnown()
    } catch (timeout: TimeoutCancellationException) {
        if (!receiptAttempted && originalHostAlive()) {
            runCatching { session.completeSessionHostRequest(id, false, null, "Platform host request timed out") }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(
            HOST_BRIDGE_TAG,
            "Session host capability failed (id=$id, kind=${request.optString("kind")}, provider=${request.optString("provider")}): ${failure.message}",
            failure,
        )
        val detail = failure.message?.trim()?.takeIf { it.isNotEmpty() }?.take(300)
            ?: "Platform host could not prepare the requested capability"
        if (!receiptAttempted && originalHostAlive()) {
            runCatching { session.completeSessionHostRequest(id, false, null, detail) }
        }
    } finally {
        if (!receiptAttempted) releaseKnown()
    }
}

/** Restore saved enablement when available, independently of native Bridge readiness. */
internal fun loadStartupProviderSelection(context: Context, session: RustLocalBridge.Session) {
    try {
        val selected = session.call("/api/v2/providers/selection", timeoutSeconds = 3)
            .getJSONObject("selection")
            .getJSONArray("enabled")
        if (selected.length() > 0) applyProviderSelectionProjection(context, selected)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Keep the last Android-confirmed selection. A failed read never rewrites it.
        Log.w(HOST_BRIDGE_TAG, "Saved provider selection could not be restored", failure)
    }
}

internal fun applyProviderSelectionProjection(context: Context, enabled: JSONArray): Set<AgentKind> {
    val values = (0 until enabled.length()).map { enabled.getString(it) }.toSet()
    val agents = AgentKind.entries.filter { it.name.lowercase(Locale.ROOT) in values }.toSet()
    AgentPreferences.publishRustSelection(context, agents)
    return agents
}

internal suspend fun LocalServerManager.applyProviderSelectionReceipt(context: Context, enabled: JSONArray) {
    val previous = if (AgentPreferences.hasChosenSync(context)) AgentPreferences.enabledSync(context) else emptySet()
    val agents = applyProviderSelectionProjection(context, enabled)
    val host = checkNotNull(activeRustHost())
    val runtime = RuntimeEnvironments.current(context)
    for (agent in agents - previous) {
        LocalAgentLifecycleSignal.reenable(context, agent, runtime.id)
    }
    ManagedCliLifecycleRegistry.stopDisabledForSelection(context, host, agents)
    LocalAgentLifecycleSignal.changed()
    LocalAgentLifecycleSignal.requestAdmission()
}
