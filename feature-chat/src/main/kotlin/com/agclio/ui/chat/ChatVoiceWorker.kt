package com.agclio.ui.chat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import com.agclio.core.voice.VoiceCallThinkingTier
import com.agclio.core.voice.VoiceSettings
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.automation.AutomationControl
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.data.local.LocalVoiceWorkerHost
import com.agclio.data.local.RuntimeBridgeHooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * UI binding only: one prepared native worker per call purpose; no local transcript,
 * model state or separate execution implementation. Rust owns all send receipts.
 */
internal class ChatVoiceWorker(private val context: Context, private val scope: CoroutineScope,
    private val cleanupScope: CoroutineScope) {

    data class Request(
        val profile: String,
        val runtimeId: String,
        val model: String,
        val effort: String,
        val cwd: String?,
        val sourceRuntime: String?,
        val source: LocalVoiceWorkerHost.Source?,
        val phone: Boolean,
    )

    private data class Selection(val request: Request, val purpose: LocalVoiceWorkerHost.Purpose)
    private data class Prepared(val host: LocalVoiceWorkerHost, val worker: LocalVoiceWorkerHost.Worker)
    private data class Turn(val id: String, val prepared: Prepared, val job: Job?)

    private var selection: Selection? = null
    private var preparing: Deferred<Result<Prepared>>? = null
    private var preparationFailed = false
    private var cancelling: Pair<RuntimeBridgeHooks.PhoneFocusScope, Deferred<Result<Unit>>>? = null
    private val known = linkedMapOf<Selection, LocalVoiceWorkerHost.Worker>()
    @Volatile private var nativeTalk: Prepared? = null
    private var activeTurn: Turn? = null
    private var dispatch: Job? = null
    private var focus: ((RuntimeBridgeHooks.PhoneFocusScope) -> Boolean)? = null
    @Volatile private var dispatchIdentity: Any? = null

    fun prewarm(request: Request, purpose: LocalVoiceWorkerHost.Purpose) {
        prepare(request, purpose, explicitRetry = false)
    }

    private fun prepare(request: Request, purpose: LocalVoiceWorkerHost.Purpose, explicitRetry: Boolean = true): Deferred<Result<Prepared>> {
        val next = Selection(if (purpose == LocalVoiceWorkerHost.Purpose.VOICE_TALK) request.copy(phone = false) else request, purpose)
        preparing?.takeIf { selection == next && !it.isCancelled && (!preparationFailed || !explicitRetry) }?.let { return it }
        stopTurn()
        preparing?.cancel()
        selection = next
        preparationFailed = false
        nativeTalk = null
        val prior = known[next]
        return scope.async {
            runCatching {
                val host = LocalVoiceWorkerHost.open(context, request.cwd, request.sourceRuntime, request.profile, request.runtimeId)
                val worker = host.prepare(purpose, request.model, request.effort, request.source,
                    prior?.takeIf { host.canReuse(it) }?.id, next.request.phone)
                Prepared(host, worker).also {
                    if (selection == next) {
                        known.remove(next)
                        known[next] = worker
                        while (known.size > 8) known.remove(known.keys.first())
                    }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                if (selection == next) preparationFailed = true
            }
        }.also { preparing = it }
    }

    suspend fun nativeTalk(request: Request): LocalVoiceWorkerHost.Worker =
        prepare(request, LocalVoiceWorkerHost.Purpose.VOICE_TALK).await().getOrThrow().let {
            check(it.host.isCurrent())
            nativeTalk = it
            it.worker
        }

    fun ownsNativeTalk(worker: LocalVoiceWorkerHost.Worker): Boolean =
        nativeTalk?.let { it.worker.focus == worker.focus && it.host.isCurrent() } == true

    fun dispatch(request: Request, purpose: LocalVoiceWorkerHost.Purpose, input: String, directive: String?,
        current: () -> Boolean, onText: (String, Boolean) -> Unit, onFailed: (String?) -> Unit,
        onTier: (VoiceCallThinkingTier?) -> Unit, onActiveTool: (String?) -> Unit = {}): Boolean {
        if (input.isBlank() || !current()) return false
        if (dispatchIdentity != null || dispatch?.isActive == true || activeTurn != null) return false
        val identity = Any()
        val ready = prepare(request, purpose)
        dispatchIdentity = identity
        dispatch = scope.launch {
            try {
                val result = send(ready, purpose, request, input, identity, current, onText, onTier, directive, onActiveTool)
                if (dispatchIdentity === identity && current() && result.isBlank()) onFailed(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (dispatchIdentity === identity && current()) onFailed(failure.message)
            } finally {
                if (dispatchIdentity === identity) {
                    dispatchIdentity = null
                    dispatch = null
                }
            }
        }
        return true
    }

    suspend fun execute(
        request: Request,
        input: String,
        current: () -> Boolean,
        onActiveTool: (String?) -> Unit = {},
    ): String {
        if (input.isBlank() || !current() || dispatchIdentity != null || dispatch?.isActive == true || activeTurn != null) return "The operation session is not ready."
        val identity = Any()
        val ready = prepare(request, LocalVoiceWorkerHost.Purpose.OPERATION)
        dispatchIdentity = identity
        return try {
            val text = send(ready, LocalVoiceWorkerHost.Purpose.OPERATION, request, input, identity, current, { _, _ -> }, {}, null, onActiveTool)
            text.ifBlank { "No confirmed operation result." }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.message?.take(256) ?: "The operation could not be confirmed."
        } finally {
            if (dispatchIdentity === identity) dispatchIdentity = null
        }
    }

    private suspend fun send(ready: Deferred<Result<Prepared>>, purpose: LocalVoiceWorkerHost.Purpose,
        request: Request, input: String, identity: Any, current: () -> Boolean,
        onText: (String, Boolean) -> Unit, onTier: (VoiceCallThinkingTier?) -> Unit, directive: String? = null,
        onActiveTool: (String?) -> Unit = {}): String {
        val prepared = ready.await().getOrThrow()
        check(dispatchIdentity === identity && current() && prepared.host.isCurrent())
        cancelling?.takeIf { it.first == prepared.worker.focus }?.let { previous ->
            val result = previous.second.await()
            if (cancelling === previous) cancelling = null
            result.getOrThrow()
        }
        check(dispatchIdentity === identity && current() && prepared.host.isCurrent())
        val id = UUID.randomUUID().toString()
        val turn = Turn(id, prepared, kotlinx.coroutines.currentCoroutineContext()[Job])
        activeTurn = turn
        if (purpose == LocalVoiceWorkerHost.Purpose.OPERATION && prepared.worker.phone) {
            // The device still enforces real system permission and its pause/stop state.
            val owner = prepared.worker.focus
            val binding: (RuntimeBridgeHooks.PhoneFocusScope) -> Boolean = { it == owner && dispatchIdentity === identity && current() && prepared.host.isCurrent() }
            focus = binding
            RuntimeBridgeHooks.phoneWorkerFocus = binding
        }
        onTier(if (!prepared.worker.effortConfirmed) null else when (prepared.worker.effort.lowercase()) {
            "none", "off" -> VoiceCallThinkingTier.OFF
            "minimal", "low" -> VoiceCallThinkingTier.LOW
            "medium" -> VoiceCallThinkingTier.MEDIUM
            else -> null
        })
        var completed = false
        var activeTool: String? = null
        try {
            prepared.host.send(prepared.worker, id, input, request.source, directive)
            var revision: Long? = null
            var text = ""
            while (dispatchIdentity === identity && current()) {
                val receipt = prepared.host.read(id, revision)
                check(dispatchIdentity === identity && current())
                check(receipt.conversationId == prepared.worker.id) { "Voice worker owner changed" }
                revision = receipt.revision
                if (receipt.terminal) {
                    completed = true
                    if (activeTool != null) {
                        activeTool = null
                        onActiveTool(null)
                    }
                    if (receipt.phase != "completed") error(receipt.error ?: "Voice worker ended: ${receipt.phase}")
                    if (receipt.text.isNotBlank()) onText(receipt.text, false)
                    return receipt.text
                }
                if (receipt.activeTool != activeTool) {
                    activeTool = receipt.activeTool
                    onActiveTool(activeTool)
                }
                if (receipt.text.isNotBlank() && text != receipt.text) {
                    text = receipt.text
                    onText(text, true)
                }
            }
            return ""
        } finally {
            if (activeTool != null) onActiveTool(null)
            if (activeTurn === turn) {
                activeTurn = null
                revokeFocus()
                if (completed) cleanupScope.launch { runCatching { prepared.host.finish(id, cancel = false) } }
                else cancel(turn)
            }
        }
    }

    private fun revokeFocus() {
        val owner = focus
        focus = null
        if (owner != null && RuntimeBridgeHooks.phoneWorkerFocus === owner) RuntimeBridgeHooks.phoneWorkerFocus = null
    }

    fun revokeAdmission() { dispatchIdentity = null }

    fun stopTurn() {
        revokeAdmission()
        revokeFocus()
        val turn = activeTurn
        activeTurn = null
        dispatch?.cancel()
        dispatch = null
        turn?.job?.cancel()
        if (turn != null) cancel(turn)
    }

    // Wait for the previous native turn only after an actual interrupt, never on warm ordinary sends.
    private fun cancel(turn: Turn) {
        cancelling = turn.prepared.worker.focus to cleanupScope.async {
            runCatching {
                val host = turn.prepared.host
                host.finish(turn.id, cancel = true)
                if (host.isCurrent()) check(withTimeoutOrNull(15_000L) {
                    var revision: Long? = null
                    while (true) {
                        val status = host.read(turn.id, revision)
                        if (status.terminal) break
                        revision = status.revision
                    }
                    true
                } == true) { "Previous worker cancellation was not confirmed." }
                Unit
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    fun invalidate() { close(); known.clear() }

    fun close() {
        stopTurn()
        preparing?.cancel()
        preparing = null
        preparationFailed = false
        selection = null
        nativeTalk = null
    }
}

internal fun ChatViewModel.isLocalCodexVoiceSource(): Boolean {
    val origin = currentSendOrigin()
    return !AuthPreferences.isRemoteEndpoint() && !origin.cloud && origin.acpProvider == null &&
        (origin.agent ?: newChatAgent.value) == AgentKind.CODEX
}

internal fun ChatViewModel.captureVoiceWorker(context: Context, settings: VoiceSettings): ChatVoiceWorker.Request? {
    if (!isLocalCodexVoiceSource()) return null
    val origin = currentSendOrigin()
    val model = selectedModelId.value.takeIf { it.isNotBlank() } ?: return null
    val profile = AgentPersistentStorage.activeProfileOrNull(context) ?: return null
    val runtime = RuntimeEnvironments.current(context).id
    val effort = workerVoiceEffort(model, settings)
    val source = origin.conversationId?.takeIf { !origin.pendingIsDraft && it.isNotBlank() }
        ?.let { LocalVoiceWorkerHost.Source("codex", it, origin.localRuntimeId?.takeIf(String::isNotBlank)) }
    return ChatVoiceWorker.Request(profile, runtime, model, effort, origin.workingDirectory, origin.localRuntimeId, source,
        AutomationControl.accessibilityRunning.value && AutomationControl.status.value.state == AutomationControl.State.READY)
}

internal fun ChatViewModel.workerVoiceEffort(model: String, settings: VoiceSettings): String {
    val conversation = currentConversation.value
    val controls = conversation?.let { backendRegistry.rustBackendFor(it)?.controls(it.id) }
        ?: unifiedComposerControls.value?.takeIf { it.conversationId == conversation?.id }
    val option = controls?.takeIf { it.modelId == model }?.options
        ?.firstOrNull { it.semantic == AgentControlCategory.REASONING }
    return workerReasoningEffort(option, settings)
}

@Composable
internal fun ObserveVoiceWorkerOwner(viewModel: ChatViewModel, context: Context, request: ChatVoiceWorker.Request?,
    isOrigin: () -> Boolean, onPermission: (Boolean) -> Unit, onLost: () -> Unit) {
    val latest = rememberUpdatedState(request)
    val permission = rememberUpdatedState(onPermission)
    val lost = rememberUpdatedState(onLost)
    val origin = rememberUpdatedState(isOrigin)
    LaunchedEffect(request != null) {
        if (request == null) return@LaunchedEffect
        combine(AutomationControl.accessibilityRunning, AutomationControl.status) { running, status ->
            running && status.state == AutomationControl.State.READY
        }.distinctUntilChanged().collect { permission.value(it) }
    }
    LaunchedEffect(request?.profile, request?.runtimeId, request?.source, request?.model) {
        val baseline = request ?: return@LaunchedEffect
        var account = viewModel.codexAccount.value
        combine(viewModel.runtimeSelection, AgentPersistentStorage.observeActiveProfile(context),
            viewModel.codexAccount) { runtime, profile, next -> Triple(runtime.id, profile, next) }.collect { (runtime, profile, next) ->
            if (latest.value == null) return@collect
            if (runtime != baseline.runtimeId || profile != baseline.profile || !origin.value() ||
                (account != null && (next == null || account?.type != next.type || account?.email != next.email))) lost.value()
            else if (account == null && next != null) account = next
        }
    }
}
